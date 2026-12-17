package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class Ripple(val x: Float, val y: Float, val at: Long)
private class Mark(val r: Rect, val ok: Boolean, val at: Long)

/**
 * Two layers over any app, in the Freefall style (0.3.8), both accessibility overlays (no extra permission):
 *  - a small draggable pill: one icon for what it is doing, at most a couple of words, and ■ to stop;
 *    the Confirm / Cancel gate opens under it when a risky step needs your OK,
 *  - a click-through ink layer: a box around the element it is about to use (only while that screen is
 *    still the one showing), a ripple where a tap was really sent, and ✓ only once the new screen shows it worked.
 */
class Overlay(private val svc: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var iconView: TextView? = null
    private var statusView: TextView? = null
    private var askBox: LinearLayout? = null
    private var askText: TextView? = null
    private var ink: Ink? = null
    @Volatile private var pending: ((Boolean) -> Unit)? = null
    var onStop: (() -> Unit)? = null
    /** Current screen counter, so a highlight drawn for an older screen is hidden. */
    var screenSeq: () -> Long = { 0L }
    /** True while a Confirm / Cancel question is on screen (reported to remote agents as waiting_for_user_confirm). */
    @Volatile var asking = false
        private set

    private fun dp(v: Int) = (v * svc.resources.displayMetrics.density).toInt()

    private fun pill(label: String, bg: Int, fg: Int, onClick: () -> Unit) = TextView(svc).apply {
        text = label
        textSize = 14f
        setTextColor(fg)
        gravity = Gravity.CENTER
        try { typeface = svc.resources.getFont(R.font.inter_600) } catch (_: Exception) { }
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(999).toFloat() }
        setOnClickListener { onClick() }
    }

    private fun ensure() {
        ensureInk()
        if (root != null) return
        val r = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply { setColor(0xF20E1116.toInt()); cornerRadius = dp(24).toFloat() }
            elevation = dp(8).toFloat()
        }
        val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val ic = TextView(svc).apply { textSize = 18f; text = "●"; setTextColor(0xFFFF8A4C.toInt()) }
        row.addView(ic, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        val st = TextView(svc).apply {
            setTextColor(0xFFF7F4EE.toInt()); textSize = 13f; maxLines = 1; maxWidth = dp(150)
            ellipsize = android.text.TextUtils.TruncateAt.END
            try { typeface = svc.resources.getFont(R.font.inter_500) } catch (_: Exception) { }
        }
        row.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        row.addView(pill("■", 0x26FFFFFF, 0xFFFF9B9B.toInt()) { onStop?.invoke() })
        r.addView(row)
        val box = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val at = TextView(svc).apply {
            setTextColor(0xFFF7F4EE.toInt()); textSize = 15f; setPadding(0, dp(10), dp(6), dp(8)); maxWidth = dp(280)
            try { typeface = svc.resources.getFont(R.font.inter_600) } catch (_: Exception) { }
        }
        box.addView(at)
        val btns = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(pill("✕", 0x26FFFFFF, 0xFFF7F4EE.toInt()) { answer(false) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        btns.addView(pill("✓", 0xFFFF8A4C.toInt(), 0xFF0E1116.toInt()) { answer(true) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(btns)
        r.addView(box)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = dp(12); y = dp(48) }
        // Drag the pill out of the way; a tap still reaches ■.
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        r.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = p.x; startY = p.y; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (Math.abs(dx) + Math.abs(dy) > dp(6)) moved = true
                    if (moved) { p.x = (startX - dx).toInt(); p.y = (startY + dy).toInt().coerceAtLeast(0); try { wm.updateViewLayout(r, p) } catch (_: Exception) { } }
                    true
                }
                else -> moved
            }
        }
        try { wm.addView(r, p) } catch (e: Exception) { StepLog.add("✗ Overlay failed: " + e.message); return }
        root = r; params = p; iconView = ic; statusView = st; askBox = box; askText = at
    }

    private fun ensureInk() {
        if (ink != null) return
        val v = Ink(svc)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try { wm.addView(v, p); ink = v } catch (_: Exception) { }
    }

    fun show() { main.post { ensure() } }

    /** Icon + a few words. Long text from older callers is cut to its first words. */
    fun status(s: String) {
        val t = s.trim()
        val firstCp = if (t.isEmpty()) "" else String(Character.toChars(t.codePointAt(0)))
        val iconLike = firstCp.isNotEmpty() && !Character.isLetterOrDigit(t.codePointAt(0))
        act(if (iconLike) firstCp else "●", if (iconLike) t.substring(firstCp.length).trim() else t)
    }

    fun act(icon: String, words: String) {
        main.post {
            ensure()
            iconView?.text = icon
            statusView?.text = words.replace('\n', ' ').take(22)
            statusView?.visibility = if (words.isBlank()) View.GONE else View.VISIBLE
        }
    }

    /** Box around the element it is about to use, valid only while the screen is still [seq]. */
    fun target(r: Rect, seq: Long) { main.post { ensureInk(); ink?.setTarget(Rect(r), seq) } }
    fun clearTarget() { main.post { ink?.setTarget(null, 0) } }
    /** Called only after a tap was really sent. */
    fun ripple(x: Float, y: Float) { main.post { ensureInk(); ink?.addRipple(x, y) } }
    /** Called only after a newer screen showed the action worked (or failed). */
    fun mark(r: Rect?, ok: Boolean) { main.post { if (r != null) { ensureInk(); ink?.addMark(Rect(r), ok) } } }

    fun hide() {
        main.post {
            answer(false)
            root?.let { try { wm.removeView(it) } catch (_: Exception) { } }
            ink?.let { try { wm.removeView(it) } catch (_: Exception) { } }
            root = null; params = null; iconView = null; statusView = null; askBox = null; askText = null; ink = null
        }
    }

    private fun answer(ok: Boolean) {
        val p = pending
        pending = null
        asking = false
        askBox?.visibility = View.GONE
        p?.invoke(ok)
    }

    /** Blocks the calling (worker) thread until the user taps ✓ or ✕. Times out as Cancel. */
    fun ask(question: String, timeoutSec: Long = 120): Boolean {
        val latch = CountDownLatch(1)
        var result = false
        asking = true
        main.post {
            ensure()
            iconView?.text = "⚠"
            askText?.text = question
            askBox?.visibility = View.VISIBLE
            pending = { ok -> result = ok; latch.countDown() }
        }
        val answered = latch.await(timeoutSec, TimeUnit.SECONDS)
        if (!answered) main.post { answer(false) }
        return answered && result
    }

    fun cancelPending() { main.post { answer(false) } }

    /** Lets injected gestures reach the app under the pill. Runs synchronously on the main thread. */
    fun passThrough(on: Boolean) {
        val latch = CountDownLatch(1)
        main.post {
            try {
                val r = root
                val p = params
                if (r != null && p != null) {
                    p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    r.alpha = if (on) 0.35f else 1f
                    wm.updateViewLayout(r, p)
                }
            } catch (_: Exception) { }
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        if (on) Thread.sleep(60)
    }

    /** The click-through drawing layer. Screen coordinates are mapped to this view's own position. */
    private inner class Ink(c: Context) : View(c) {
        private var tgt: Rect? = null
        private var tgtSeq = 0L
        private var tgtAt = 0L
        private val ripples = ArrayList<Ripple>()
        private val marks = ArrayList<Mark>()
        private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat(); color = 0xFFFF8A4C.toInt() }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dp(18).toFloat(); textAlign = Paint.Align.CENTER; color = 0xFFFFFFFF.toInt() }
        private val loc = IntArray(2)

        fun setTarget(r: Rect?, seq: Long) { tgt = r; tgtSeq = seq; tgtAt = SystemClock.uptimeMillis(); invalidate() }
        fun addRipple(x: Float, y: Float) { ripples.add(Ripple(x, y, SystemClock.uptimeMillis())); postInvalidateOnAnimation() }
        fun addMark(r: Rect, ok: Boolean) { marks.add(Mark(r, ok, SystemClock.uptimeMillis())); postInvalidateOnAnimation() }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            getLocationOnScreen(loc)
            val ox = loc[0].toFloat(); val oy = loc[1].toFloat()
            val now = SystemClock.uptimeMillis()
            var again = false
            val t = tgt
            // A highlight belongs to one screen: when the screen moved on (or after 3 s) it is not drawn.
            if (t != null && screenSeq() == tgtSeq && now - tgtAt < 3000) {
                canvas.drawRoundRect(RectF(t.left - ox - dp(4), t.top - oy - dp(4), t.right - ox + dp(4), t.bottom - oy + dp(4)), dp(12).toFloat(), dp(12).toFloat(), box)
                again = true
            } else if (t != null) tgt = null
            val rit = ripples.iterator()
            while (rit.hasNext()) {
                val r = rit.next()
                val k = (now - r.at) / 450f
                if (k >= 1f) { rit.remove(); continue }
                ring.color = 0xFFFF8A4C.toInt(); ring.alpha = ((1f - k) * 255).toInt()
                canvas.drawCircle(r.x - ox, r.y - oy, dp(14) + k * dp(36), ring)
                fill.color = 0xFFFF8A4C.toInt(); fill.alpha = ((1f - k) * 120).toInt()
                canvas.drawCircle(r.x - ox, r.y - oy, dp(10).toFloat(), fill)
                again = true
            }
            val mit = marks.iterator()
            while (mit.hasNext()) {
                val m = mit.next()
                val k = (now - m.at) / 900f
                if (k >= 1f) { mit.remove(); continue }
                val cx = m.r.exactCenterX() - ox; val cy = m.r.exactCenterY() - oy
                fill.color = if (m.ok) 0xFF2FB36B.toInt() else 0xFFE0524B.toInt(); fill.alpha = ((1f - k) * 230).toInt()
                canvas.drawCircle(cx, cy, dp(14).toFloat(), fill)
                txt.alpha = ((1f - k) * 255).toInt()
                canvas.drawText(if (m.ok) "✓" else "✗", cx, cy + dp(6), txt)
                again = true
            }
            if (again) postInvalidateOnAnimation()
        }
    }
}
