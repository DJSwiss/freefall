package io.github.djswiss.freefall

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The app's one brain and one session. The brain (Python, freefall_android.py)
 * runs in this process on a loopback port; the session is the phone's client.
 * UI screens subscribe with [listen] and get every event on the main thread.
 */
object Engine {

    enum class State { OFF, STARTING, READY, FAILED }

    interface Events {
        fun onState(state: State, detail: String) {}
        fun onLog(kind: String, text: String) {}
        fun onLabel(label: String) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val subscribers = mutableListOf<Events>()
    private var session: Session? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private lateinit var app: Context

    @Volatile var state = State.OFF
        private set
    var detail = ""
        private set
    var speak = true

    fun init(ctx: Context) {
        app = ctx.applicationContext
        TouchService.onStop = { stop() }
    }

    fun listen(e: Events) {
        subscribers.add(e)
        e.onState(state, detail)
    }

    fun unlisten(e: Events) {
        subscribers.remove(e)
    }

    private fun emit(f: (Events) -> Unit) {
        main.post { subscribers.toList().forEach(f) }
    }

    private fun setState(s: State, d: String = "") {
        state = s; detail = d
        emit { it.onState(s, d) }
    }

    fun log(kind: String, text: String) = emit { it.onLog(kind, text) }

    /** (Re)starts the brain with the current settings and opens a session. */
    fun connect() {
        val s = Settings(app)
        disconnect()
        setState(State.STARTING, s.provider)
        app.startForegroundService(Intent(app, KeepAliveService::class.java))
        bg.execute {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(app))
                val py = Python.getInstance().getModule("freefall_android")
                val env = PyObject.fromJava(HashMap(s.brainEnv()))
                val port = py.callAttr("start", app.filesDir.absolutePath, s.ownerToken, env).toInt()
                if (!py.callAttr("running").toBoolean()) {
                    throw IllegalStateException(py.callAttr("error").toString().ifEmpty { "the brain did not start" })
                }
                val sess = Session("ws://127.0.0.1:$port/v1/session", s.mode, s.ownerToken, listener)
                session = sess
                sess.start()
            } catch (e: Throwable) {
                setState(State.FAILED, e.message ?: e.javaClass.simpleName)
                app.stopService(Intent(app, KeepAliveService::class.java))
            }
        }
    }

    fun disconnect() {
        session?.close()
        session = null
        if (state != State.OFF) setState(State.OFF)
        app.stopService(Intent(app, KeepAliveService::class.java))
    }

    /** Typed or spoken: goes to the brain as the user's words. */
    fun send(text: String): Boolean {
        val s = session ?: return false
        if (state != State.READY || text.isBlank()) return false
        log("user", text)
        s.sendText(text.trim())
        return true
    }

    fun stop() {
        session?.stop()
        log("info", app.getString(R.string.stopped))
    }

    /** Push to talk from the overlay: the phone's own speech recognizer. */
    fun voice() = main.post {
        if (!SpeechRecognizer.isRecognitionAvailable(app)) {
            log("error", app.getString(R.string.no_speech))
            return@post
        }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(app)
        recognizer = r
        TouchService.instance?.overlay?.setLabel(app.getString(R.string.listening))
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!text.isNullOrBlank()) send(text) else TouchService.instance?.overlay?.setLabel("")
                r.destroy(); if (recognizer === r) recognizer = null
            }

            override fun onError(error: Int) {
                TouchService.instance?.overlay?.setLabel(app.getString(R.string.not_understood))
                r.destroy(); if (recognizer === r) recognizer = null
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag()),
        )
    }

    private fun say(text: String) {
        if (!speak) return
        main.post {
            val t = tts
            if (t == null) {
                var created: TextToSpeech? = null
                created = TextToSpeech(app) { status ->
                    if (status == TextToSpeech.SUCCESS) created?.speak(text, TextToSpeech.QUEUE_ADD, null, "say")
                }
                tts = created
            } else {
                t.speak(text, TextToSpeech.QUEUE_ADD, null, "say")
            }
        }
    }

    private val listener = object : Session.Listener {
        override fun onConnected(provider: String?) {
            setState(State.READY, provider ?: "")
            TouchService.instance?.overlay?.let { ov -> main.post { ov.onVoice = { voice() } } }
        }

        override fun onClosed(why: String) {
            if (state != State.OFF) setState(State.FAILED, why)
            app.stopService(Intent(app, KeepAliveService::class.java))
        }

        override fun onLabel(label: String) = emit { it.onLabel(label) }

        override fun onSay(text: String) {
            log("say", text)
            say(text)
        }

        override fun onTask(id: String, state: String, title: String, notes: String) {
            if (state == "done" || state == "stopped") log("task", "$title: $state")
        }

        override fun onError(code: String, message: String) = log("error", message)
    }
}
