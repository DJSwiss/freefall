package io.github.djswiss.freefall

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The phone's hands and eyes: an accessibility service the user turns on in
 * Settings > Accessibility. It takes screenshots, posts taps and swipes,
 * presses the system buttons and types into the focused field.
 *
 * It acts only while a session in Ausführen (drive) mode asks it to; in a
 * dry run it only shows where it would tap. Two presses of volume down
 * within a second stop everything (the phone's "Esc twice").
 */
class TouchService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TouchService? = null
            private set

        /** Called on volume down twice: stop everything. */
        @Volatile
        var onStop: (() -> Unit)? = null

        const val MAX_EDGE = 1280
        const val JPEG_QUALITY = 70
    }

    class Frame(val jpeg: ByteArray, val width: Int, val height: Int, val screenW: Int, val screenH: Int, val captured: Long)

    private val main = Handler(Looper.getMainLooper())
    private val shots = Executors.newSingleThreadExecutor()
    private var lastVolumeDown = 0L
    private var lastShot = 0L
    lateinit var overlay: Overlay
        private set

    // A stroke that `hold mouse` began: the finger stays down until release.
    private var strokeAt: Pair<Float, Float>? = null
    private var stroke: GestureDescription.StrokeDescription? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = Overlay(this, getSystemService(WINDOW_SERVICE) as WindowManager)
        instance = this
    }

    override fun onDestroy() {
        instance = null
        if (::overlay.isInitialized) overlay.removeAll()
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN) {
            val now = SystemClock.uptimeMillis()
            if (now - lastVolumeDown < 1000) {
                lastVolumeDown = 0
                onStop?.invoke()
                return true
            }
            lastVolumeDown = now
        }
        return false
    }

    fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val b = wm.currentWindowMetrics.bounds
        return b.width() to b.height()
    }

    fun density(): Float = resources.displayMetrics.density

    /** One screenshot, scaled down to at most MAX_EDGE px, as JPEG. Blocks up to 3 s. */
    fun capture(): Frame? {
        // Android refuses screenshots taken less than ~333 ms apart.
        val wait = 350 - (SystemClock.uptimeMillis() - lastShot)
        if (wait > 0) Thread.sleep(wait)
        val result = AtomicReference<Frame?>()
        val done = CountDownLatch(1)
        val captured = SystemClock.elapsedRealtime()
        main.post {
            // Freefall's own bar and markers stay out of the picture: hide
            // them and give the screen a frame or two to redraw first.
            val hidden = overlay.hideForShot()
            main.postDelayed({ shoot(result, done, captured) }, if (hidden) 80L else 0L)
        }
        done.await(3, TimeUnit.SECONDS)
        lastShot = SystemClock.uptimeMillis()
        return result.get()
    }

    private fun shoot(result: AtomicReference<Frame?>, done: CountDownLatch, captured: Long) {
            takeScreenshot(Display.DEFAULT_DISPLAY, shots, object : TakeScreenshotCallback {
                override fun onSuccess(shot: ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                        shot.hardwareBuffer.close()
                        if (hw != null) {
                            val bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                            hw.recycle()
                            val sw = bmp.width
                            val sh = bmp.height
                            val factor = maxOf(1, Math.ceil(maxOf(sw, sh).toDouble() / MAX_EDGE).toInt())
                            val scaled = if (factor > 1) Bitmap.createScaledBitmap(bmp, sw / factor, sh / factor, true) else bmp
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                            result.set(Frame(out.toByteArray(), scaled.width, scaled.height, sw, sh, captured))
                            if (scaled !== bmp) scaled.recycle()
                            bmp.recycle()
                        }
                    } finally {
                        main.post { overlay.showAfterShot() }
                        done.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    main.post { overlay.showAfterShot() }
                    done.countDown()
                }
            })
    }

    // ---- gestures ----

    private fun dispatch(gesture: GestureDescription): Boolean {
        val ok = AtomicReference(false)
        val done = CountDownLatch(1)
        main.post {
            val sent = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { ok.set(true); done.countDown() }
                override fun onCancelled(g: GestureDescription?) { done.countDown() }
            }, null)
            if (!sent) done.countDown()
        }
        done.await(5, TimeUnit.SECONDS)
        return ok.get()
    }

    private fun clamp(x: Float, y: Float): Pair<Float, Float> {
        val (w, h) = screenSize()
        return x.coerceIn(0f, (w - 1).toFloat()) to y.coerceIn(0f, (h - 1).toFloat())
    }

    fun tap(x: Float, y: Float, durationMs: Long = 50): Boolean {
        val (cx, cy) = clamp(x, y)
        val p = Path().apply { moveTo(cx, cy) }
        return dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, durationMs)).build())
    }

    fun longPress(x: Float, y: Float) = tap(x, y, 700)

    fun doubleTap(x: Float, y: Float): Boolean {
        val (cx, cy) = clamp(x, y)
        val p = Path().apply { moveTo(cx, cy) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 40))
            .addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(cx, cy) }, 140, 40))
            .build()
        return dispatch(g)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 400): Boolean {
        val (a, b) = clamp(x1, y1)
        val (c, d) = clamp(x2, y2)
        val p = Path().apply { moveTo(a, b); lineTo(c, d) }
        return dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, durationMs)).build())
    }

    /** `hold mouse`: the finger goes down at (x, y) and stays down. */
    fun fingerDown(x: Float, y: Float): Boolean {
        val (cx, cy) = clamp(x, y)
        val p = Path().apply { moveTo(cx, cy) }
        val s = GestureDescription.StrokeDescription(p, 0, 30, true)
        stroke = s; strokeAt = cx to cy
        return dispatch(GestureDescription.Builder().addStroke(s).build())
    }

    /** A move while the finger is down drags it; otherwise there is nothing to move. */
    fun fingerMove(x: Float, y: Float): Boolean {
        val s = stroke ?: return true
        val (fx, fy) = strokeAt ?: return true
        val (cx, cy) = clamp(x, y)
        val p = Path().apply { moveTo(fx, fy); lineTo(cx, cy) }
        val next = s.continueStroke(p, 0, 60, true)
        stroke = next; strokeAt = cx to cy
        return dispatch(GestureDescription.Builder().addStroke(next).build())
    }

    fun fingerUp(): Boolean {
        val s = stroke ?: return true
        val (fx, fy) = strokeAt ?: return true
        val p = Path().apply { moveTo(fx, fy) }
        stroke = null; strokeAt = null
        return dispatch(GestureDescription.Builder().addStroke(s.continueStroke(p, 0, 30, false)).build())
    }

    val fingerHeld: Boolean get() = stroke != null

    // ---- buttons and keys ----

    /** The phone's buttons by the names the planner uses; null when unknown. */
    fun pressKey(keys: List<String>): String? {
        if (keys.size != 1) return "bad_command: no shortcuts on a phone (${keys.joinToString("+")})"
        val action = when (keys[0]) {
            "back", "escape", "esc", "browser_back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "app_switch", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "return", "enter" -> return if (imeEnter()) null else "bad_command: no field to submit"
            "backspace", "delete" -> return if (backspace()) null else "bad_command: no text field focused"
            "tab" -> return if (focusNext()) null else "bad_command: nothing to move to"
            "space" -> return typeText(" ")
            else -> return "bad_command: no key ${keys[0]} on a phone"
        }
        var ok = false
        val done = CountDownLatch(1)
        main.post { ok = performGlobalAction(action); done.countDown() }
        done.await(2, TimeUnit.SECONDS)
        return if (ok) null else "bad_command: the phone refused ${keys[0]}"
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun imeEnter(): Boolean {
        val f = focusedField() ?: return false
        return f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    private fun focusNext(): Boolean {
        val f = focusedField() ?: return false
        val next = f.focusSearch(android.view.View.FOCUS_FORWARD) ?: return false
        return next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private fun currentText(f: AccessibilityNodeInfo): String {
        // A field showing only its hint has no text of its own.
        if (f.isShowingHintText) return ""
        return f.text?.toString().orEmpty()
    }

    private fun setText(f: AccessibilityNodeInfo, text: String, cursor: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        }
        f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        return true
    }

    private fun backspace(): Boolean {
        val f = focusedField() ?: return false
        if (f.isPassword) return false
        val text = currentText(f)
        val end = f.textSelectionEnd.takeIf { it in 0..text.length } ?: text.length
        val start = f.textSelectionStart.takeIf { it in 0..end } ?: end
        if (start != end) return setText(f, text.removeRange(start, end), start)
        if (end == 0) return true
        val from = text.offsetByCodePoints(end, -1)
        return setText(f, text.removeRange(from, end), from)
    }

    /**
     * Types at the cursor of the focused field. A new line submits the field
     * (the IME's enter action) when the field is single-line. Password fields
     * are never typed into: the user does that.
     */
    fun typeText(text: String): String? {
        val parts = text.split('\n')
        for ((i, part) in parts.withIndex()) {
            if (part.isNotEmpty()) {
                val f = focusedField() ?: return "bad_command: tap a text field first"
                if (f.isPassword) return "draw_secure_field: password fields are left to the user"
                if (!f.isEditable) return "bad_command: the focused element takes no text"
                val cur = currentText(f)
                val end = f.textSelectionEnd.takeIf { it in 0..cur.length } ?: cur.length
                val start = f.textSelectionStart.takeIf { it in 0..end } ?: end
                val next = cur.substring(0, start) + part + cur.substring(end)
                if (!setText(f, next, start + part.length)) return "bad_command: the field refused the text"
            }
            if (i < parts.size - 1) {
                val f = focusedField() ?: return "bad_command: tap a text field first"
                if (f.isMultiLine) {
                    val cur = currentText(f)
                    val end = f.textSelectionEnd.takeIf { it in 0..cur.length } ?: cur.length
                    if (!setText(f, cur.substring(0, end) + "\n" + cur.substring(end), end + 1)) return "bad_command: the field refused the text"
                } else if (!imeEnter()) {
                    return "bad_command: the field cannot be submitted"
                }
            }
        }
        return null
    }

    // ---- apps ----

    /** The app in front, by its label (client.state frontmost_app). */
    fun frontApp(): String? {
        val pkg = rootInActiveWindow?.packageName?.toString() ?: return null
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
    }

    /**
     * `open "Name"`: a launcher app by its label (exact, then prefix, then
     * contains), or an http(s), mailto, tel or geo link in its app. A link
     * never sends anything by itself: mailto opens a draft.
     */
    fun open(target: String): String? {
        val t = target.trim()
        val scheme = Uri.parse(t).scheme?.lowercase()
        if (scheme in setOf("http", "https", "mailto", "tel", "geo", "sms", "smsto", "market")) {
            val view = if (scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_VIEW
            return start(Intent(view, Uri.parse(t)))
        }
        if (scheme != null && t.contains("://")) return "bad_command: links of type $scheme are not opened"
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launch, 0)
        val wanted = t.lowercase()
        val labelled = apps.map { it to it.loadLabel(packageManager).toString() }
        val hit = labelled.firstOrNull { it.second.equals(t, ignoreCase = true) }
            ?: labelled.firstOrNull { it.second.lowercase().startsWith(wanted) }
            ?: labelled.firstOrNull { it.second.lowercase().contains(wanted) }
            ?: labelled.firstOrNull { it.first.activityInfo.packageName.equals(t, ignoreCase = true) }
            ?: return "bad_command: no app named \"$t\" on this phone"
        val a = hit.first.activityInfo
        return start(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(a.packageName, a.name))
    }

    private fun start(intent: Intent): String? = try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        null
    } catch (e: ActivityNotFoundException) {
        "bad_command: nothing on this phone opens that"
    } catch (e: SecurityException) {
        "bad_command: Android refused to open it"
    }

    /** The overlay window type an accessibility service may add without extra permission. */
    fun overlayParams(): WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )
}
