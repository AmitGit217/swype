package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.animation.DecelerateInterpolator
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
private class Trail(val sw: HumanTouch.Swipe, val at: Long)

/**
 * Two layers over any app, in the Freefall style (0.3.8), both accessibility overlays (no extra permission):
 *  - a small draggable pill: one icon for what it is doing, at most a couple of words, and ■ to stop;
 *    the Confirm / Cancel gate opens under it when a risky step needs your OK,
 *  - a click-through ink layer: a soft glow around the element it is about to use (only while that screen is
 *    still the one showing), a ripple where a tap was really sent, and a fading fingertip trail along swipes.
 *
 * 0.3.11 (human, not robotic): no green ✓ / red ✗ badges after each action and no hard orange frame. The glow
 * springs in, breathes once and melts away; the ripple is two soft concentric rings; verification still happens
 * underneath, it just isn't shown as a checklist.
 */
class Overlay(private val svc: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var iconView: GlyphView? = null
    private var snapAnim: ValueAnimator? = null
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
        // A fixed-size drawn glyph instead of an emoji: same size for every state, so the pill never jumps in width.
        val ic = GlyphView(svc).apply { glyph = "●" }
        row.addView(ic, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        val st = TextView(svc).apply {
            setTextColor(0xFFF7F4EE.toInt()); textSize = 13f; maxLines = 1; maxWidth = dp(150)
            ellipsize = android.text.TextUtils.TruncateAt.END
            try { typeface = svc.resources.getFont(R.font.inter_500) } catch (_: Exception) { }
        }
        row.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        row.addView(StopView(svc) { onStop?.invoke() }, LinearLayout.LayoutParams(dp(44), dp(32)))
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
        ).apply {
            gravity = Gravity.TOP or Gravity.END; x = dp(12); y = dp(48)
            // Back where it was left last time.
            val saved = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (saved.contains(KEY_X)) { x = saved.getInt(KEY_X, x); y = saved.getInt(KEY_Y, y) }
        }
        // Drag the pill out of the way; a tap still reaches ■.
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        r.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { snapAnim?.cancel(); downX = ev.rawX; downY = ev.rawY; startX = p.x; startY = p.y; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (Math.abs(dx) + Math.abs(dy) > dp(6)) moved = true
                    if (moved) { p.x = (startX - dx).toInt(); p.y = (startY + dy).toInt().coerceAtLeast(0); try { wm.updateViewLayout(r, p) } catch (_: Exception) { } }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { if (moved) snapToEdge(r, p); moved }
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
            iconView?.glyph = icon
            statusView?.text = words.replace('\n', ' ').take(22)
            statusView?.visibility = if (words.isBlank()) View.GONE else View.VISIBLE
        }
    }

    /** Box around the element it is about to use, valid only while the screen is still [seq]. */
    fun target(r: Rect, seq: Long) { main.post { ensureInk(); ink?.setTarget(Rect(r), seq) } }
    fun clearTarget() { main.post { ink?.setTarget(null, 0) } }
    /** Called only after a tap was really sent. */
    fun ripple(x: Float, y: Float) { main.post { ensureInk(); Haptics.tap(ink); ink?.addRipple(x, y) } }
    /** A fingertip trail along a swipe (the same curve the gesture follows). */
    fun swipe(sw: HumanTouch.Swipe) { main.post { ensureInk(); ink?.addTrail(sw) } }

    fun hide() {
        main.post {
            answer(false)
            root?.let { try { wm.removeView(it) } catch (_: Exception) { } }
            ink?.let { try { wm.removeView(it) } catch (_: Exception) { } }
            snapAnim?.cancel(); snapAnim = null
            root = null; params = null; iconView = null; statusView = null; askBox = null; askText = null; ink = null
        }
    }

    /**
     * After a drag, the pill glides to the nearer side edge (decelerate) and its place is remembered,
     * so it stays out of the way and comes back there next time.
     */
    private fun snapToEdge(r: View, p: WindowManager.LayoutParams) {
        val screenW = svc.resources.displayMetrics.widthPixels
        val screenH = svc.resources.displayMetrics.heightPixels
        val w = if (r.width > 0) r.width else dp(120)
        val margin = dp(12)
        // x is measured from the right edge (gravity END).
        val onRight = p.x + w / 2 <= screenW / 2
        val targetX = if (onRight) margin else (screenW - w - margin).coerceAtLeast(margin)
        val targetY = p.y.coerceIn(margin, (screenH - r.height - margin * 4).coerceAtLeast(margin))
        svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_X, targetX).putInt(KEY_Y, targetY).apply()
        val fromX = p.x; val fromY = p.y
        snapAnim?.cancel()
        snapAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260; interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val t = it.animatedValue as Float
                p.x = (fromX + (targetX - fromX) * t).toInt(); p.y = (fromY + (targetY - fromY) * t).toInt()
                try { wm.updateViewLayout(r, p) } catch (_: Exception) { }
            }
            start()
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
            iconView?.glyph = "⚠"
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

    companion object {
        private const val PREFS = "overlay"
        private const val KEY_X = "pill_x"
        private const val KEY_Y = "pill_y"
    }

    /** The click-through drawing layer. Screen coordinates are mapped to this view's own position. */
    private inner class Ink(c: Context) : View(c) {
        private var tgt: Rect? = null
        private var tgtSeq = 0L
        private var tgtAt = 0L
        private var fade: Rect? = null          // the last box, while it fades out
        private var fadeAt = 0L
        private var shownAt = 0L                // when the current box started fading in
        private val ripples = ArrayList<Ripple>()
        private val trails = ArrayList<Trail>()
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = ACCENT }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat(); color = ACCENT }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val loc = IntArray(2)

        fun setTarget(r: Rect?, seq: Long) {
            val now = SystemClock.uptimeMillis()
            if (r == null) { if (tgt != null) { fade = tgt; fadeAt = now } }
            else if (tgt == null || tgt != r) shownAt = now
            tgt = r; tgtSeq = seq; tgtAt = now; invalidate()
        }
        fun addRipple(x: Float, y: Float) { ripples.add(Ripple(x, y, SystemClock.uptimeMillis())); postInvalidateOnAnimation() }
        fun addTrail(sw: HumanTouch.Swipe) { trails.add(Trail(sw, SystemClock.uptimeMillis())); postInvalidateOnAnimation() }

        /**
         * A soft glow instead of a frame: three feathered layers (wide faint halo -> tight warm core) and a
         * barely-there hairline. [a] fades it, [scale] springs it in from slightly larger, like a focus pull.
         */
        private fun drawGlow(canvas: Canvas, t: Rect, ox: Float, oy: Float, a: Float, scale: Float) {
            val cx = t.exactCenterX() - ox; val cy = t.exactCenterY() - oy
            val hw = t.width() / 2f * scale + dp(4); val hh = t.height() / 2f * scale + dp(4)
            val r = minOf(dp(16).toFloat(), minOf(hw, hh))
            for ((grow, alpha) in GLOW_LAYERS) {
                val g = dp(grow).toFloat()
                glow.alpha = (alpha * a).toInt()
                canvas.drawRoundRect(RectF(cx - hw - g, cy - hh - g, cx + hw + g, cy + hh + g), r + g, r + g, glow)
            }
            edge.alpha = (70 * a).toInt()
            canvas.drawRoundRect(RectF(cx - hw, cy - hh, cx + hw, cy + hh), r, r, edge)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            getLocationOnScreen(loc)
            val ox = loc[0].toFloat(); val oy = loc[1].toFloat()
            val now = SystemClock.uptimeMillis()
            var again = false
            val t = tgt
            // A highlight belongs to one screen: when the screen moved on (or after 3 s) it fades out.
            if (t != null && (screenSeq() != tgtSeq || now - tgtAt >= 3000)) { fade = t; fadeAt = now; tgt = null }
            val cur = tgt
            if (cur != null) {
                val k = ((now - shownAt) / FADE_IN_MS).coerceIn(0f, 1f)
                val s = HumanTouch.spring(k)
                // Springs in from 8% larger, then breathes very gently while it waits.
                val breathe = if (k >= 1f) 0.015f * kotlin.math.sin((now - shownAt) / 260.0).toFloat() else 0f
                drawGlow(canvas, cur, ox, oy, HumanTouch.easeOut(k), 1.08f - 0.08f * s + breathe)
                again = true
            }
            val f = fade
            if (f != null) {
                val k = (now - fadeAt) / FADE_OUT_MS
                if (k >= 1f) fade = null else { drawGlow(canvas, f, ox, oy, 1f - HumanTouch.easeInOut(k), 1f + 0.04f * k); again = true }
            }
            val rit = ripples.iterator()
            while (rit.hasNext()) {
                val r = rit.next()
                val age = now - r.at
                if (age >= RIPPLE_MS + RING_GAP_MS) { rit.remove(); continue }
                // Two soft concentric rings, the second a beat later, spring-eased: a touch, not a stamp.
                for (i in 0..1) {
                    val k = ((age - i * RING_GAP_MS) / RIPPLE_MS.toFloat()).coerceIn(0f, 1f)
                    if (age < i * RING_GAP_MS) continue
                    val e = HumanTouch.spring(k, damping = 5f, freq = 0.6f).coerceAtMost(1f)
                    ring.color = ACCENT; ring.alpha = ((1f - HumanTouch.easeOut(k)) * (if (i == 0) 170 else 110)).toInt()
                    ring.strokeWidth = dp(if (i == 0) 2 else 1).toFloat() * 1.2f
                    canvas.drawCircle(r.x - ox, r.y - oy, dp(10) + e * dp(if (i == 0) 30 else 44), ring)
                }
                val k0 = (age / RIPPLE_MS.toFloat()).coerceIn(0f, 1f)
                fill.color = ACCENT; fill.alpha = ((1f - HumanTouch.easeOut(k0)) * 70).toInt()
                canvas.drawCircle(r.x - ox, r.y - oy, dp(14) * (1f - 0.35f * HumanTouch.easeOut(k0)), fill)
                again = true
            }
            val tit = trails.iterator()
            while (tit.hasNext()) {
                val tr = tit.next()
                val age = now - tr.at
                if (age >= TRAIL_MS) { tit.remove(); continue }
                // A fingertip gliding along the swipe's curve (ease-in-out), with a short comet tail behind it.
                val head = HumanTouch.easeInOut((age / (TRAIL_MS * 0.75f)).coerceIn(0f, 1f))
                val fadeK = ((age - TRAIL_MS * 0.6f) / (TRAIL_MS * 0.4f)).coerceIn(0f, 1f)
                for (j in 0 until 8) {
                    val t = (head - j * 0.035f).coerceAtLeast(0f)
                    val (x, y) = tr.sw.at(t)
                    fill.color = ACCENT
                    fill.alpha = ((1f - fadeK) * (1f - j / 8f) * 120).toInt()
                    canvas.drawCircle(x - ox, y - oy, dp(12) * (1f - j * 0.08f), fill)
                }
                again = true
            }
            if (again) postInvalidateOnAnimation()
        }
    }
}


private const val ACCENT = 0xFFFF8A4C.toInt()
/** Glow layers: (how far out in dp, alpha). Wide and faint outside, warm and close inside. */
private val GLOW_LAYERS = listOf(14 to 14, 8 to 22, 3 to 34)
private const val FADE_IN_MS = 220f
private const val FADE_OUT_MS = 340f
private const val RIPPLE_MS = 520L
private const val RING_GAP_MS = 90L
private const val TRAIL_MS = 560L

/**
 * One small line icon for the pill, drawn on a 24 x 24 grid. The callers (LiveLoop, Runner, the call screen)
 * still pass their emoji / symbol strings; here each one is mapped to a glyph at render time, so those files
 * stay untouched and every state gets the same crisp, uniform icon. Unknown symbols fall back to a dot.
 */
internal class GlyphView(c: Context) : View(c) {
    var glyph: String = "●"
        set(v) { field = v; invalidate() }
    var tint: Int = 0xFFFF8A4C.toInt()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height) / 24f
        canvas.save()
        canvas.translate((width - 24 * s) / 2f, (height - 24 * s) / 2f)
        canvas.scale(s, s)
        p.strokeWidth = 2f; p.color = tint; f.color = tint
        draw(canvas, kind(glyph))
        canvas.restore()
    }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x1, y1, x2, y2, p)
    private fun poly(c: Canvas, vararg xy: Float) {
        path.reset(); path.moveTo(xy[0], xy[1])
        var i = 2
        while (i < xy.size) { path.lineTo(xy[i], xy[i + 1]); i += 2 }
        c.drawPath(path, p)
    }

    private fun draw(c: Canvas, k: String) {
        when (k) {
            "tap" -> { c.drawCircle(12f, 6.5f, 3f, p); poly(c, 9f, 9f, 9f, 19f, 11f, 17.5f, 13f, 20.5f, 15f, 19.5f, 13.5f, 16.5f, 16.5f, 16f, 15f, 10f, 12f, 9.2f) }
            "keyboard" -> { c.drawRoundRect(RectF(3f, 6f, 21f, 18f), 2.5f, 2.5f, p); for (x in listOf(7f, 12f, 17f)) c.drawPoint(x, 10.5f, p); line(c, 8f, 14.5f, 16f, 14.5f) }
            "down" -> { line(c, 12f, 4f, 12f, 19f); poly(c, 6f, 13f, 12f, 19f, 18f, 13f) }
            "up" -> { line(c, 12f, 20f, 12f, 5f); poly(c, 6f, 11f, 12f, 5f, 18f, 11f) }
            "back" -> { poly(c, 9f, 6f, 4f, 11f, 9f, 16f); path.reset(); path.moveTo(4f, 11f); path.lineTo(14f, 11f); path.cubicTo(20f, 11f, 20f, 19f, 14f, 19f); c.drawPath(path, p) }
            "home" -> { poly(c, 4f, 11f, 12f, 4f, 20f, 11f); poly(c, 6.5f, 9.5f, 6.5f, 20f, 17.5f, 20f, 17.5f, 9.5f) }
            "open" -> { poly(c, 13f, 5f, 19f, 5f, 19f, 11f); line(c, 19f, 5f, 10f, 14f); poly(c, 17f, 14f, 17f, 19f, 5f, 19f, 5f, 7f, 10f, 7f) }
            "search" -> { c.drawCircle(10.5f, 10.5f, 6f, p); line(c, 15f, 15f, 20f, 20f) }
            "wait" -> { line(c, 6f, 4f, 18f, 4f); line(c, 6f, 20f, 18f, 20f); poly(c, 7.5f, 4f, 7.5f, 8f, 12f, 12f, 16.5f, 8f, 16.5f, 4f); poly(c, 7.5f, 20f, 7.5f, 16f, 12f, 12f, 16.5f, 16f, 16.5f, 20f) }
            "eye" -> { path.reset(); path.moveTo(3f, 12f); path.quadTo(12f, 3.5f, 21f, 12f); path.quadTo(12f, 20.5f, 3f, 12f); c.drawPath(path, p); c.drawCircle(12f, 12f, 2.8f, p) }
            "think" -> { c.drawRoundRect(RectF(5f, 5f, 19f, 19f), 3f, 3f, p); c.drawRoundRect(RectF(9.5f, 9.5f, 14.5f, 14.5f), 1f, 1f, p); for (v in listOf(9f, 15f)) { line(c, v, 2.5f, v, 5f); line(c, v, 19f, v, 21.5f); line(c, 2.5f, v, 5f, v); line(c, 19f, v, 21.5f, v) } }
            "listen" -> { c.drawRoundRect(RectF(9f, 3f, 15f, 13f), 3f, 3f, p); path.reset(); path.moveTo(6f, 11f); path.cubicTo(6f, 18f, 18f, 18f, 18f, 11f); c.drawPath(path, p); line(c, 12f, 17.5f, 12f, 21f) }
            "play" -> { path.reset(); path.moveTo(8f, 5f); path.lineTo(19f, 12f); path.lineTo(8f, 19f); path.close(); c.drawPath(path, f) }
            "next" -> { line(c, 4f, 12f, 19f, 12f); poly(c, 13f, 6f, 19f, 12f, 13f, 18f) }
            "warn" -> { poly(c, 12f, 4f, 21f, 19.5f, 3f, 19.5f, 12f, 4f); line(c, 12f, 10f, 12f, 14f); c.drawPoint(12f, 17f, p) }
            // 0.3.11: no green check / red cross in the pill either; finished is a calm dot, a problem a soft warning.
            "ok" -> c.drawCircle(12f, 12f, 4f, f)
            "fail" -> { poly(c, 12f, 4f, 21f, 19.5f, 3f, 19.5f, 12f, 4f); line(c, 12f, 10f, 12f, 14f); c.drawPoint(12f, 17f, p) }
            else -> c.drawCircle(12f, 12f, 4f, f)
        }
    }

    companion object {
        /** Maps the leading symbol of a status to a glyph name. */
        fun kind(symbol: String): String {
            val t = symbol.trim()
            if (t.isEmpty()) return "dot"
            val cp = t.codePointAt(0)
            return when (cp) {
                0x1F446 -> "tap"                       // 👆
                0x2328 -> "keyboard"                   // ⌨
                0x2B07 -> "down"                       // ⬇
                0x2B06 -> "up"                         // ⬆
                0x21A9 -> "back"               // ↩
                0x2302 -> "home"                       // ⌂
                0x1F680 -> "open"                      // 🚀
                0x1F50D -> "search"                    // 🔍
                0x23F3, 0x231B -> "wait"               // ⏳
                0x1F441 -> "eye"                       // 👁
                0x1F9E0, 0x1F916 -> "think"            // 🧠 🤖
                0x1F442, 0x1F399, 0x1F3A4 -> "listen"  // 👂 🎙
                0x25B6 -> "play"                       // ▶
                0x21AA, 0x2192 -> "next"               // ↪ →
                0x26A0 -> "warn"                       // ⚠
                0x2713, 0x2714, 0x2705 -> "ok"         // ✓ ✔ ✅
                0x2717, 0x2718, 0x2716, 0x2715 -> "fail" // ✗ ✘ ✖ ✕
                else -> "dot"
            }
        }
    }
}

/** The pill's stop button: a soft round-ended chip with a small rounded square drawn in the theme red. */
internal class StopView(c: Context, onClick: () -> Unit) : View(c) {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
    private val sq = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF9B9B.toInt() }
    init { isClickable = true; contentDescription = "Stop"; setOnClickListener { onClick() } }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val h = height.toFloat()
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), h), h / 2f, h / 2f, bg)
        val a = 5f * d
        canvas.drawRoundRect(RectF(width / 2f - a, h / 2f - a, width / 2f + a, h / 2f + a), 2f * d, 2f * d, sq)
    }
}
