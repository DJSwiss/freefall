package io.github.djswiss.freefall

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * What Freefall shows on top of every app, through the accessibility service
 * (no "draw over other apps" permission needed):
 *
 * - a small bar with the brain's label and a Stop button, while a session runs;
 * - markers where it taps or would tap (dry run), and Guide's pointers and ink;
 * - the confirmation panel for a risky step (Allow / Deny, a timeout denies).
 *
 * Everything is hidden for the moment a screenshot is taken, so the model
 * never reads Freefall's own drawings as part of the app.
 */
class Overlay(private val ctx: Context, private val wm: WindowManager) {

    private val main = Handler(Looper.getMainLooper())
    private var bar: LinearLayout? = null
    private var label: TextView? = null
    private var marks: MarkView? = null
    private var confirm: LinearLayout? = null
    private var onStopClick: (() -> Unit)? = null

    /** The bar's microphone: push to talk from any app. */
    var onVoice: (() -> Unit)? = null

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun params(touchable: Boolean, w: Int, h: Int): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        return WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, android.graphics.PixelFormat.TRANSLUCENT,
        )
    }

    @SuppressLint("SetTextI18n")
    fun showBar(onStop: () -> Unit) = main.post {
        onStopClick = onStop
        if (bar != null) return@post
        val l = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = ctx.getString(R.string.label_idle)
            setPadding(dp(12), 0, dp(8), 0)
        }
        val stop = Button(ctx).apply {
            text = ctx.getString(R.string.stop)
            isAllCaps = false
            setOnClickListener { onStopClick?.invoke() }
        }
        val mic = Button(ctx).apply {
            text = ctx.getString(R.string.talk)
            isAllCaps = false
            contentDescription = ctx.getString(R.string.talk_description)
            setOnClickListener { onVoice?.invoke() }
        }
        val b = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { setColor(0xE0202020.toInt()); cornerRadius = dp(20).toFloat() }
            setPadding(dp(4), dp(2), dp(4), dp(2))
            addView(l)
            addView(mic)
            addView(stop)
        }
        val p = params(true, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(36)
        }
        wm.addView(b, p)
        bar = b; label = l
    }

    fun setLabel(text: String) = main.post { label?.text = text }

    fun hideBar() = main.post {
        bar?.let { wm.removeView(it) }
        bar = null; label = null
    }

    private fun ensureMarks(): MarkView {
        marks?.let { return it }
        val v = MarkView(ctx)
        wm.addView(v, params(false, WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT))
        marks = v
        return v
    }

    /** A marker at a screen point: where Freefall taps, would tap, or points. */
    fun mark(x: Float, y: Float, text: String?, color: Int = 0xFFFF8A00.toInt(), ttlMs: Long = 1500) = main.post {
        ensureMarks().add(Mark.Dot(x, y, text, color, SystemClock.uptimeMillis() + ttlMs))
    }

    fun ink(m: Mark) = main.post { ensureMarks().add(m) }

    fun clearMarks() = main.post { marks?.clear() }

    /** The confirmation panel. `answer` gets true (Allow) or false (Deny, timeout). */
    fun ask(summary: String, countdownS: Double, answer: (Boolean) -> Unit) = main.post {
        dismissConfirm()
        var answered = false
        fun reply(ok: Boolean) {
            if (answered) return
            answered = true
            dismissConfirm()
            answer(ok)
        }
        val t = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            text = ctx.getString(R.string.confirm_title, summary)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(Button(ctx).apply { text = ctx.getString(R.string.deny); isAllCaps = false; setOnClickListener { reply(false) } })
            addView(Button(ctx).apply { text = ctx.getString(R.string.allow); isAllCaps = false; setOnClickListener { reply(true) } })
        }
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(0xF0202020.toInt()); cornerRadius = dp(16).toFloat() }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(t)
            addView(row)
        }
        val p = params(true, WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
            y = dp(48)
            horizontalMargin = 0.04f
        }
        wm.addView(panel, p)
        confirm = panel
        main.postDelayed({ reply(false) }, (countdownS.coerceIn(1.0, 600.0) * 1000).toLong())
    }

    private fun dismissConfirm() {
        confirm?.let { wm.removeView(it) }
        confirm = null
    }

    /** Hides every overlay window; true when one was showing. */
    fun hideForShot(): Boolean {
        val showing = listOfNotNull(bar, marks, confirm).any { it.visibility == View.VISIBLE }
        bar?.visibility = View.INVISIBLE
        marks?.visibility = View.INVISIBLE
        confirm?.visibility = View.INVISIBLE
        return showing
    }

    fun showAfterShot() {
        bar?.visibility = View.VISIBLE
        marks?.visibility = View.VISIBLE
        confirm?.visibility = View.VISIBLE
    }

    fun removeAll() = main.post {
        dismissConfirm()
        marks?.let { wm.removeView(it) }
        marks = null
        bar?.let { wm.removeView(it) }
        bar = null; label = null
    }

    sealed class Mark(val until: Long, val color: Int) {
        class Dot(val x: Float, val y: Float, val text: String?, color: Int, until: Long) : Mark(until, color)
        class Box(val r: RectF, val text: String?, color: Int, until: Long) : Mark(until, color)
        class Ring(val x: Float, val y: Float, val radius: Float, color: Int, until: Long) : Mark(until, color)
        class Segment(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val arrow: Boolean, color: Int, until: Long) : Mark(until, color)
        class Text(val x: Float, val y: Float, val text: String, color: Int, until: Long) : Mark(until, color)
    }

    private class MarkView(ctx: Context) : View(ctx) {
        private val items = mutableListOf<Mark>()
        private val d = ctx.resources.displayMetrics.density
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14 * d; typeface = Typeface.DEFAULT_BOLD }
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD0202020.toInt() }

        fun add(m: Mark) {
            items.add(m)
            invalidate()
            postDelayed({ invalidate() }, (m.until - SystemClock.uptimeMillis()).coerceAtLeast(0) + 20)
        }

        fun clear() {
            items.clear()
            invalidate()
        }

        private fun caption(c: Canvas, x: Float, y: Float, s: String) {
            val w = text.measureText(s)
            val pad = 6 * d
            c.drawRoundRect(x - pad, y - text.textSize - pad / 2, x + w + pad, y + pad, 8 * d, 8 * d, bg)
            text.color = Color.WHITE
            c.drawText(s, x, y, text)
        }

        override fun onDraw(c: Canvas) {
            val now = SystemClock.uptimeMillis()
            items.removeAll { it.until < now }
            for (m in items) {
                stroke.color = m.color
                fill.color = (m.color and 0x00FFFFFF) or 0x60000000
                when (m) {
                    is Mark.Dot -> {
                        c.drawCircle(m.x, m.y, 18 * d, fill)
                        c.drawCircle(m.x, m.y, 18 * d, stroke)
                        m.text?.let { caption(c, m.x + 24 * d, m.y + 5 * d, it) }
                    }
                    is Mark.Box -> {
                        c.drawRoundRect(m.r, 6 * d, 6 * d, stroke)
                        m.text?.let { caption(c, m.r.left, m.r.top - 8 * d, it) }
                    }
                    is Mark.Ring -> c.drawCircle(m.x, m.y, m.radius, stroke)
                    is Mark.Segment -> {
                        c.drawLine(m.x1, m.y1, m.x2, m.y2, stroke)
                        if (m.arrow) {
                            val a = Math.atan2((m.y2 - m.y1).toDouble(), (m.x2 - m.x1).toDouble())
                            val l = 14 * d
                            for (s in listOf(-0.5, 0.5)) {
                                c.drawLine(m.x2, m.y2, (m.x2 - l * Math.cos(a + s)).toFloat(), (m.y2 - l * Math.sin(a + s)).toFloat(), stroke)
                            }
                        }
                    }
                    is Mark.Text -> caption(c, m.x, m.y, m.text)
                }
            }
        }
    }
}
