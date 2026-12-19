package io.github.djswiss.freefall

import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One client session with the brain (protocol/freefall-protocol.v1.json):
 * send screenshots, run the brain's command lines through the mode gate as
 * taps, swipes and the phone's buttons, answer confirmations.
 *
 * Defaults are the safe ones, as in every Freefall client: a dry run plans
 * and posts nothing, Guide never acts, a confirmation nobody answers is a
 * denial, and Stop (or volume down twice) drops every queued command.
 */
class Session(
    private val url: String,
    private val mode: String,
    private val ownerToken: String,
    private val ui: Listener,
) {
    interface Listener {
        fun onConnected(provider: String?)
        fun onClosed(why: String)
        fun onLabel(label: String)
        fun onSay(text: String)
        fun onTask(id: String, state: String, title: String, notes: String)
        fun onError(code: String, message: String)
    }

    companion object {
        const val CLIENT = "freefall-android/0.3"
        private const val TAG = "FreefallSession"
        private val RESTING = setOf("Listening", "Paused", "Idle", "Waiting for you")
        private const val KEEP_FRAMES = 16

        fun hmacHex(key: String, msg: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
            return mac.doFinal(msg.toByteArray()).joinToString("") { "%02x".format(it) }
        }

        fun randomAlnum(n: Int): String {
            val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val r = SecureRandom()
            return (1..n).map { abc[r.nextInt(abc.length)] }.joinToString("")
        }
    }

    private class Mapping(val frameW: Int, val frameH: Int, val screenW: Int, val screenH: Int)

    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadExecutor()
    private val ticker = Executors.newSingleThreadScheduledExecutor()
    private val started = SystemClock.elapsedRealtime()
    private var ws: WebSocket? = null
    private var session: String? = null
    private var ids = 0L
    private var seq = 0
    private val frames = LinkedHashMap<Int, Mapping>()
    private val queue = ArrayDeque<JSONObject>()
    private var nonce = ""
    private var verified = false
    @Volatile private var busy = false
    // Set by Stop at once, from any thread: a running wait and the queue end now.
    @Volatile private var cancel = false
    @Volatile private var closed = false
    private var pointer = 0f to 0f
    private var lastCmd: String? = null

    private fun now(): Double = (SystemClock.elapsedRealtime() - started) / 1000.0

    // ---- sending ----

    @Synchronized
    private fun send(type: String, data: JSONObject) {
        ids += 1
        val env = JSONObject()
            .put("type", type)
            .put("id", "a_$ids")
            .put("session", session ?: JSONObject.NULL)
            .put("ts", now())
            .put("data", data)
        ws?.send(env.toString())
    }

    fun start() {
        val req = Request.Builder().url(url).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                worker.execute { create() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                worker.execute { handle(text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Agent voice (kind 3) is not played yet: say lines are spoken by the phone.
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish(if (reason.isNotEmpty()) reason else "brain closed the session")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(t.message ?: t.javaClass.simpleName)
            }
        })
    }

    private fun finish(why: String) {
        if (closed) return
        closed = true
        busy = false
        ticker.shutdownNow()
        TouchService.instance?.let { it.overlay.hideBar(); it.overlay.clearMarks() }
        ui.onClosed(why)
    }

    fun close() {
        ws?.close(1000, "app closed")
        finish("closed")
        worker.shutdown()
    }

    private fun create() {
        val touch = TouchService.instance
        val (w, h) = touch?.screenSize() ?: (1080 to 2400)
        val density = touch?.density() ?: 1f
        nonce = randomAlnum(48)
        val data = JSONObject()
            .put("client", CLIENT)
            .put("platform", "android")
            .put("displays", JSONArray().put(
                JSONObject().put("id", 1).put("width_pt", w / density).put("height_pt", h / density)
                    .put("scale", density.toDouble()).put("origin", JSONArray().put(0).put(0)),
            ))
            .put("modes", JSONArray(listOf("dry-run", "drive", "guide").let { if (mode in it) it else it + mode }))
            .put("mode", mode)
            .put("input_backend", if (mode == "drive") "accessibility" else "dry-run")
            .put("capture", "screen")
            .put("capabilities", JSONArray())
            .put("owner_nonce", nonce)
            .put("owner_proof", hmacHex(ownerToken, "freefall owner app\n$nonce"))
        if (mode == "drive") data.put("drive_consent", true)
        send("session.create", data)
    }

    // ---- receiving ----

    private fun handle(text: String) {
        val env = try { JSONObject(text) } catch (e: Exception) { return }
        val type = env.optString("type")
        val data = env.optJSONObject("data") ?: JSONObject()
        if (!verified) {
            // Until the brain proves it holds our token, nothing it sends is acted on.
            if (type != "session.created") return
            val expected = hmacHex(ownerToken, "freefall owner brain\n$nonce")
            if (data.optString("owner_proof") != expected) {
                ws?.close(1000, "not our brain")
                finish("the program at the brain's address is not this app's brain")
                return
            }
            verified = true
            session = data.optString("session")
            TouchService.instance?.overlay?.showBar { stop() }
            ui.onConnected(data.optString("provider").ifEmpty { null })
            return
        }
        when (type) {
            "computer.label.updated" -> {
                val label = data.optString("label")
                TouchService.instance?.overlay?.setLabel(label)
                ui.onLabel(label)
                if (label in RESTING) {
                    // The task ended: what is left never runs and nothing stays held.
                    queue.clear()
                    TouchService.instance?.fingerUp()
                    busy = false
                } else {
                    beBusy()
                }
            }
            "say" -> ui.onSay(data.optString("text"))
            "error" -> ui.onError(data.optString("code"), data.optString("message"))
            "task.updated" -> {
                val notes = data.opt("notes").let { n ->
                    when (n) {
                        is JSONArray -> (0 until n.length()).joinToString("\n") { n.optString(it) }
                        is String -> n
                        else -> ""
                    }
                }
                ui.onTask(data.opt("task_id").toString(), data.optString("state"), data.optString("title"), notes)
            }
            "computer.commands" -> {
                val cmds = data.optJSONArray("cmds") ?: JSONArray()
                for (i in 0 until cmds.length()) queue.addLast(cmds.getJSONObject(i))
                runQueue()
            }
            "confirm.request" -> {
                val id = data.optString("confirm_id")
                val touch = TouchService.instance
                if (touch == null) {
                    send("confirm.reply", JSONObject().put("confirm_id", id).put("approved", false))
                } else {
                    touch.overlay.ask(data.optString("summary"), data.optDouble("countdown_s", 60.0)) { ok ->
                        worker.execute { send("confirm.reply", JSONObject().put("confirm_id", id).put("approved", ok)) }
                    }
                }
            }
            "ink.draw" -> ink(data)
            "ax.query" -> send(
                "ax.result",
                JSONObject().put("query_id", data.optString("query_id")).put("app", JSONObject.NULL).put("elements", JSONArray()),
            )
            else -> {}
        }
    }

    // ---- frames ----

    private fun beBusy() {
        if (busy || closed) return
        busy = true
        tick()
    }

    /** While a task runs: a fresh screenshot about every 0.8 s. */
    private fun tick() {
        if (!busy || closed) return
        worker.execute { capture() }
        try {
            ticker.schedule({ tick() }, 800, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            // shut down
        }
    }

    private fun capture(): Boolean {
        val touch = TouchService.instance ?: return false
        val shot = touch.capture() ?: return false
        seq += 1
        val s = seq
        val header = ByteBuffer.allocate(13).put(1).putDouble(now()).putInt(s).array()
        ws?.send((header + shot.jpeg).toByteString())
        val density = touch.density()
        send(
            "media.frame.meta",
            JSONObject().put("seq", s).put("width", shot.width).put("height", shot.height).put("display", 1)
                .put("scale", shot.width / (shot.screenW / density).toDouble())
                .put("captured", (shot.captured - started) / 1000.0),
        )
        frames[s] = Mapping(shot.width, shot.height, shot.screenW, shot.screenH)
        while (frames.size > KEEP_FRAMES) frames.remove(frames.keys.first())
        return true
    }

    // ---- input from the user ----

    /** Typed or spoken text: a new task, or an answer to the brain's question. */
    fun sendText(text: String) = worker.execute {
        if (!verified) return@execute
        // A frame first, so the brain sees the screen the user is talking about.
        capture()
        send("input.text.append", JSONObject().put("text", text))
        beBusy()
    }

    /** Stop button or volume down twice: everything queued is dropped and the brain stops. */
    fun stop() {
        cancel = true
        worker.execute { stopNow() }
    }

    private fun stopNow() {
        cancel = false
        val ids = JSONArray()
        while (queue.isNotEmpty()) ids.put(queue.removeFirst().optString("cmd_id"))
        val released = JSONArray()
        val touch = TouchService.instance
        if (touch?.fingerHeld == true) {
            touch.fingerUp()
            released.put("mouse_left")
        }
        if (verified) send("computer.input.nack", JSONObject().put("scope", "escape").put("cmd_ids", ids).put("released", released))
        touch?.overlay?.clearMarks()
    }

    // ---- commands ----

    private fun runQueue() {
        val results = JSONArray()
        while (queue.isNotEmpty() && !closed && !cancel) {
            val c = queue.removeFirst()
            results.put(execute(c))
        }
        if (results.length() > 0) {
            send("computer.command.results", JSONObject().put("results", results))
            sendState()
            // The brain waits for a frame that shows what the commands did.
            capture()
        }
    }

    private fun sendState() {
        val touch = TouchService.instance
        val state = JSONObject()
            .put("held", JSONArray().apply { if (touch?.fingerHeld == true) put("mouse_left") })
            .put("pointer", JSONObject().put("x", pointer.first.toDouble()).put("y", pointer.second.toDouble()))
            .put("frontmost_app", touch?.frontApp() ?: JSONObject.NULL)
        send("client.state", state)
    }

    private fun execute(c: JSONObject): JSONObject {
        val id = c.optString("cmd_id")
        val out = JSONObject().put("cmd_id", id)
        try {
            val observed = run(c)
            out.put("ok", true).put("at", now()).put("observed", observed)
        } catch (e: Refused) {
            out.put("ok", false).put("at", now()).put("error", e.message)
        } catch (e: Exception) {
            Log.w(TAG, "command failed", e)
            out.put("ok", false).put("at", now()).put("error", "bad_command: ${e.message}")
        }
        lastCmd = id
        return out
    }

    private class Refused(msg: String) : Exception(msg)

    private fun planned(vararg steps: String) = JSONObject().put("via", "dry-run").put("planned", JSONArray(steps.toList()))

    private fun run(c: JSONObject): JSONObject {
        val raw = c.optString("line")
        val line = try { Line.parse(raw) } catch (e: Line.Companion.ParseError) { throw Refused("bad_command: ${e.message}") }
        val touch = TouchService.instance
        if (line is Line.Wait) {
            var left = line.ms
            while (left > 0 && !closed && !cancel) {
                Thread.sleep(minOf(left, 100))
                left -= 100
            }
            return JSONObject().put("via", "noop")
        }
        if (!line.postsInput) {
            if (line is Line.NoInput && line.verb == "point") point(c, raw)
            return JSONObject().put("via", "noop")
        }
        // The mode gate: the line must be for this session's mode, Guide never acts.
        val cmdMode = c.optString("mode", mode)
        if (cmdMode != mode) throw Refused("bad_command: line for $cmdMode in a $mode session")
        if (mode == "guide") throw Refused("bad_command: Guide never acts")
        if (line.isElement) throw Refused("stale_target: this client lists no elements")
        if (touch == null) {
            if (mode == "dry-run") return planned(raw)
            throw Refused("bad_command: Freefall's accessibility service is off")
        }
        if (line is Line.Open) {
            if (mode == "dry-run") return planned("open ${line.target}")
            touch.open(line.target)?.let { throw Refused(it) }
            val t = line.target.trim()
            val kind = when {
                t.startsWith("mailto:", ignoreCase = true) -> "draft"
                Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(t) -> "url"
                else -> "app"
            }
            return JSONObject().put("via", "pid-events").put("open", kind)
        }
        if (line is Line.Type) {
            if (mode == "dry-run") return planned("type ${line.text.length} characters")
            touch.typeText(line.text)?.let { throw Refused(it) }
            return JSONObject().put("via", "ax-insert")
        }
        if (line is Line.Press) {
            if (mode == "dry-run") return planned("press ${line.keys.joinToString("+")}")
            touch.pressKey(line.keys)?.let { throw Refused(it) }
            return JSONObject().put("via", "hid-events")
        }
        if (line is Line.Hold || line is Line.Release) {
            val key = (line as? Line.Hold)?.key ?: (line as Line.Release).key
            if (!key.startsWith("mouse_") && key != "all") throw Refused("bad_command: no keys to hold on a phone")
            if (mode == "dry-run") return planned(raw)
            if (line is Line.Hold) {
                if (!touch.fingerDown(pointer.first, pointer.second)) throw Refused("bad_command: the gesture was cancelled")
            } else {
                touch.fingerUp()
            }
            return JSONObject().put("via", "hid-events")
        }
        val m = frames[c.optInt("frame_seq", c.optInt("seq", -1))] ?: frames.values.lastOrNull()
            ?: throw Refused("no_frame_mapping")
        val sx = m.screenW.toFloat() / m.frameW
        val sy = m.screenH.toFloat() / m.frameH
        fun px(x: Long) = x * sx
        fun py(y: Long) = y * sy
        fun inFrame(x: Long, y: Long) {
            if (x < 0 || y < 0 || x >= m.frameW || y >= m.frameH) throw Refused("bad_command: point outside the screenshot")
        }
        val dry = mode == "dry-run"
        val ov = touch.overlay
        val ok: Boolean = when (line) {
            is Line.Move -> {
                inFrame(line.x, line.y)
                pointer = px(line.x) to py(line.y)
                if (touch.fingerHeld && !dry) touch.fingerMove(pointer.first, pointer.second) else true
            }
            is Line.Click -> {
                inFrame(line.x, line.y)
                val (x, y) = px(line.x) to py(line.y)
                pointer = x to y
                val long = line.button != "left"
                ov.mark(x, y, if (dry) (if (long) "would long-press" else "would tap") else null)
                if (dry) return planned("${if (long) "long-press" else "tap"} ${x.toInt()} ${y.toInt()}" + if (line.count > 1) " x${line.count}" else "")
                when {
                    long -> touch.longPress(x, y)
                    line.count == 2 -> touch.doubleTap(x, y)
                    else -> (1..line.count).all { touch.tap(x, y) }
                }
            }
            is Line.Double -> {
                inFrame(line.x, line.y)
                val (x, y) = px(line.x) to py(line.y)
                pointer = x to y
                ov.mark(x, y, if (dry) "would double-tap" else null)
                if (dry) return planned("double-tap ${x.toInt()} ${y.toInt()}")
                touch.doubleTap(x, y)
            }
            is Line.Drag -> {
                inFrame(line.x1, line.y1); inFrame(line.x2, line.y2)
                val a = px(line.x1); val b = py(line.y1); val cc = px(line.x2); val d = py(line.y2)
                pointer = cc to d
                ov.ink(Overlay.Mark.Segment(a, b, cc, d, true, 0xFFFF8A00.toInt(), SystemClock.uptimeMillis() + 1500))
                if (dry) return planned("swipe ${a.toInt()} ${b.toInt()} to ${cc.toInt()} ${d.toInt()}")
                touch.swipe(a, b, cc, d)
            }
            is Line.Scroll -> {
                inFrame(line.x, line.y)
                // Scrolling down (DY > 0) moves the finger up: the content follows it.
                val x = px(line.x); val y = py(line.y)
                val dx = (line.dx * sx).coerceIn(-m.screenW * 0.6f, m.screenW * 0.6f)
                val dy = (line.dy * sy).coerceIn(-m.screenH * 0.6f, m.screenH * 0.6f)
                val ex = x - dx; val ey = y - dy
                pointer = x to y
                ov.ink(Overlay.Mark.Segment(x, y, ex, ey, true, 0xFFFF8A00.toInt(), SystemClock.uptimeMillis() + 1500))
                if (dry) return planned("swipe ${x.toInt()} ${y.toInt()} to ${ex.toInt()} ${ey.toInt()}")
                touch.swipe(x, y, ex, ey, 300)
            }
            else -> throw Refused("bad_command: $raw")
        }
        if (!ok) throw Refused("bad_command: Android cancelled the gesture")
        return JSONObject().put("via", "hid-events")
    }

    /** `point X Y "label"` (Guide): a marker at that spot. */
    private fun point(c: JSONObject, raw: String) {
        val touch = TouchService.instance ?: return
        val m = frames[c.optInt("frame_seq", c.optInt("seq", -1))] ?: frames.values.lastOrNull() ?: return
        val match = Regex("""^\s*point\s+(-?\d+(?:\.\d+)?)[\s,]+(-?\d+(?:\.\d+)?)\s*(.*)$""", RegexOption.IGNORE_CASE).find(raw) ?: return
        val x = match.groupValues[1].toFloat() * m.screenW / m.frameW
        val y = match.groupValues[2].toFloat() * m.screenH / m.frameH
        val label = match.groupValues[3].trim().trim('"', '\'').ifEmpty { null }
        touch.overlay.mark(x, y, label, 0xFF4285FF.toInt(), 5000)
    }

    /** v1 ink (Guide without the draw capability), in frame pixels. */
    private fun ink(d: JSONObject) {
        val touch = TouchService.instance ?: return
        val m = frames.values.lastOrNull() ?: return
        val sx = m.screenW.toFloat() / m.frameW
        val sy = m.screenH.toFloat() / m.frameH
        val p = d.optJSONObject("params") ?: JSONObject()
        val color = try { android.graphics.Color.parseColor(d.optString("color", "#4285ff")) } catch (e: Exception) { 0xFF4285FF.toInt() }
        val until = SystemClock.uptimeMillis() + d.optLong("ttl_ms", 4000).coerceIn(500, 30_000)
        val ov = touch.overlay
        fun f(k: String) = p.optDouble(k, 0.0).toFloat()
        when (d.optString("shape")) {
            "clear" -> ov.clearMarks()
            "circle" -> ov.ink(Overlay.Mark.Ring(f("x") * sx, f("y") * sy, maxOf(f("r"), 12f) * sx, color, until))
            "rect" -> ov.ink(Overlay.Mark.Box(android.graphics.RectF(f("x") * sx, f("y") * sy, (f("x") + f("w")) * sx, (f("y") + f("h")) * sy), p.optString("label").ifEmpty { null }, color, until))
            "arrow", "line" -> ov.ink(Overlay.Mark.Segment(f("x1") * sx, f("y1") * sy, f("x2") * sx, f("y2") * sy, d.optString("shape") == "arrow", color, until))
            "text" -> ov.ink(Overlay.Mark.Text(f("x") * sx, f("y") * sy, p.optString("text"), color, until))
        }
    }
}
