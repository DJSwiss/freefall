package io.github.djswiss.freefall

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * The app's one screen: what is set up, the model and its key, the mode, and
 * a box to type or say what to do. Everything else happens on top of the
 * other apps (Overlay).
 */
class MainActivity : Activity(), Engine.Events {

    private lateinit var settings: Settings
    private lateinit var access: TextView
    private lateinit var accessButton: Button
    private lateinit var status: TextView
    private lateinit var connect: Button
    private lateinit var provider: AutoCompleteTextView
    private lateinit var key: EditText
    private lateinit var keyLabel: TextView
    private lateinit var decider: EditText
    private lateinit var modes: RadioGroup
    private lateinit var input: EditText
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        settings = Settings(this)
        setContentView(build())
        Engine.listen(this)
    }

    override fun onDestroy() {
        Engine.unlisten(this)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshAccess()
    }

    // ---- layout ----

    private fun heading(text: Int) = TextView(this).apply {
        setText(text)
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(16), 0, dp(4))
    }

    private fun build(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }
        col.addView(TextView(this).apply {
            setText(R.string.app_name)
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(this).apply { setText(R.string.tagline) })

        // 1. Accessibility
        col.addView(heading(R.string.h_access))
        access = TextView(this)
        col.addView(access)
        accessButton = Button(this).apply {
            setText(R.string.open_access)
            isAllCaps = false
            setOnClickListener { askAccess() }
        }
        col.addView(accessButton)

        // 2. Model
        col.addView(heading(R.string.h_model))
        provider = AutoCompleteTextView(this).apply {
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, Settings.PROVIDERS))
            threshold = 0
            setText(settings.provider)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnClickListener { showDropDown() }
            setOnItemClickListener { _, _, _, _ -> showKey() }
            setOnFocusChangeListener { _, has -> if (!has) showKey() }
        }
        col.addView(provider)
        keyLabel = TextView(this)
        col.addView(keyLabel)
        key = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setHint(R.string.key_hint)
        }
        col.addView(key)
        col.addView(TextView(this).apply { setText(R.string.decider_label); setPadding(0, dp(8), 0, 0) })
        decider = EditText(this).apply {
            setText(settings.decider)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        col.addView(decider)
        col.addView(TextView(this).apply { setText(R.string.privacy_note); textSize = 12f })
        showKey()

        // 3. Mode
        col.addView(heading(R.string.h_mode))
        modes = RadioGroup(this)
        for ((id, mode, label) in listOf(
            Triple(1, "dry-run", R.string.mode_dry),
            Triple(2, "drive", R.string.mode_drive),
            Triple(3, "guide", R.string.mode_guide),
        )) {
            modes.addView(RadioButton(this).apply {
                this.id = id
                setText(label)
                tag = mode
                isChecked = settings.mode == mode
            })
        }
        modes.setOnCheckedChangeListener { g, id ->
            val mode = g.findViewById<RadioButton>(id).tag as String
            if (mode == "drive" && settings.mode != "drive") confirmDrive() else settings.mode = mode
        }
        col.addView(modes)

        // 4. Connect
        status = TextView(this).apply { setPadding(0, dp(12), 0, dp(4)) }
        col.addView(status)
        connect = Button(this).apply {
            isAllCaps = false
            setOnClickListener {
                if (Engine.state == Engine.State.READY || Engine.state == Engine.State.STARTING) Engine.disconnect()
                else start()
            }
        }
        col.addView(connect)
        col.addView(CheckBox(this).apply {
            setText(R.string.speak_answers)
            isChecked = Engine.speak
            setOnCheckedChangeListener { _, c -> Engine.speak = c }
        })

        // 5. Ask
        col.addView(heading(R.string.h_ask))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply {
            setHint(R.string.ask_hint)
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { submit(); true } else false }
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply { setText(R.string.talk); isAllCaps = false; setOnClickListener { dictate() } })
        row.addView(Button(this).apply { setText(R.string.send); isAllCaps = false; setOnClickListener { submit() } })
        col.addView(row)
        col.addView(TextView(this).apply { setText(R.string.ask_note); textSize = 12f })

        logView = TextView(this).apply { setTextIsSelectable(true); setPadding(0, dp(12), 0, 0) }
        col.addView(logView)

        scroll = ScrollView(this).apply { addView(col) }
        return scroll
    }

    // ---- actions ----

    private fun showKey() {
        val vendor = settings.vendor(provider.text.toString())
        if (vendor in Settings.KEY_ENVS) {
            keyLabel.text = getString(R.string.key_label, vendor, if (settings.hasKey(vendor)) getString(R.string.key_saved) else "")
            key.visibility = View.VISIBLE
            keyLabel.visibility = View.VISIBLE
        } else {
            key.visibility = View.GONE
            keyLabel.visibility = View.GONE
        }
    }

    private fun save() {
        settings.provider = provider.text.toString().ifBlank { Settings.PROVIDERS[0] }
        settings.decider = decider.text.toString()
        val vendor = settings.vendor()
        if (key.text.isNotBlank() && vendor in Settings.KEY_ENVS) {
            settings.setKey(vendor, key.text.toString())
            key.setText("")
        }
        showKey()
    }

    private fun start() {
        save()
        val vendor = settings.vendor()
        if (vendor in Settings.KEY_ENVS && !settings.hasKey(vendor)) {
            status.text = getString(R.string.need_key, vendor)
            return
        }
        if (TouchService.instance == null) {
            askAccess()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        Engine.connect()
    }

    private fun submit() {
        val text = input.text.toString()
        if (text.isBlank()) return
        if (Engine.state != Engine.State.READY) {
            status.setText(R.string.connect_first)
            return
        }
        input.setText("")
        // The task is about the phone, not this screen: step aside first, so
        // the screenshot that goes with the words shows the app behind.
        moveTaskToBack(true)
        window.decorView.postDelayed({ Engine.send(text) }, 700)
    }

    private fun dictate() {
        try {
            startActivityForResult(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag()),
                1,
            )
        } catch (e: Exception) {
            status.setText(R.string.no_speech)
        }
    }

    @Deprecated("Activity result API without androidx")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let {
                input.setText(it)
                submit()
            }
        }
    }

    private fun confirmDrive() {
        AlertDialog.Builder(this)
            .setTitle(R.string.drive_title)
            .setMessage(R.string.drive_message)
            .setPositiveButton(R.string.drive_yes) { _, _ -> settings.mode = "drive" }
            .setNegativeButton(R.string.cancel) { _, _ -> modes.check(1); settings.mode = "dry-run" }
            .setOnCancelListener { modes.check(1); settings.mode = "dry-run" }
            .show()
    }

    private fun askAccess() {
        AlertDialog.Builder(this)
            .setTitle(R.string.access_title)
            .setMessage(R.string.access_message)
            .setPositiveButton(R.string.open_access) { _, _ ->
                startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun refreshAccess() {
        val on = TouchService.instance != null || run {
            val enabled = AndroidSettings.Secure.getString(contentResolver, AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            enabled.split(':').any { ComponentName.unflattenFromString(it)?.packageName == packageName }
        }
        access.setText(if (on) R.string.access_on else R.string.access_off)
        accessButton.visibility = if (on) View.GONE else View.VISIBLE
    }

    // ---- engine events ----

    override fun onState(state: Engine.State, detail: String) {
        status.text = when (state) {
            Engine.State.OFF -> getString(R.string.state_off)
            Engine.State.STARTING -> getString(R.string.state_starting, detail)
            Engine.State.READY -> getString(R.string.state_ready, detail)
            Engine.State.FAILED -> getString(R.string.state_failed, detail)
        }
        connect.setText(if (state == Engine.State.READY || state == Engine.State.STARTING) R.string.disconnect else R.string.connect)
    }

    override fun onLog(kind: String, text: String) {
        val prefix = when (kind) {
            "user" -> "› "
            "say" -> "Freefall: "
            "error" -> "⚠ "
            else -> "· "
        }
        logView.append(prefix + text + "\n")
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
