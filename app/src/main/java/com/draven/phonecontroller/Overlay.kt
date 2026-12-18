package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup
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
    private var motion: Motion? = null
    private var scaleSpring: OverlayPhysics.Spring? = null
    private var scaleFrame: Choreographer.FrameCallback? = null
    private var statusView: TextView? = null
    private var askBox: LinearLayout? = null
    private var askText: TextView? = null
    private var stopView: StopView? = null
    private var confirmBtn: AnswerView? = null
    private var cancelBtn: AnswerView? = null
    private var ink: Ink? = null
    private var palette: OverlayTheme.Palette = OverlayTheme.forNightMode(svc.resources.configuration.uiMode)
    @Volatile private var pending: ((Boolean) -> Unit)? = null
    var onStop: (() -> Unit)? = null
    /** Current screen counter, so a highlight drawn for an older screen is hidden. */
    var screenSeq: () -> Long = { 0L }
    /** True while a Confirm / Cancel question is on screen (reported to remote agents as waiting_for_user_confirm). */
    @Volatile var asking = false
        private set

    private fun dp(v: Int) = (v * svc.resources.displayMetrics.density).toInt()

    /** Confirm / Cancel: a calm pill with a drawn rounded stroke (check green, cross red), no text glyphs. */
    private fun answerPill(confirm: Boolean, onClick: () -> Unit) = AnswerView(svc, confirm, onClick).apply {
        applyPalette(palette, dp(1).coerceAtLeast(1), dp(999).toFloat())
    }

    private fun applyPaletteToViews(p: OverlayTheme.Palette) {
        val strokePx = dp(1).coerceAtLeast(1)
        root?.background = GradientDrawable().apply {
            setColor(p.pillBg)
            cornerRadius = dp(24).toFloat()
            setStroke(strokePx, p.pillStroke)
        }
        iconView?.apply { tint = p.accent; invalidate() }
        statusView?.setTextColor(p.textPrimary)
        askText?.setTextColor(p.textPrimary)
        stopView?.applyPalette(p)
        confirmBtn?.applyPalette(p, strokePx, dp(999).toFloat())
        cancelBtn?.applyPalette(p, strokePx, dp(999).toFloat())
        ink?.applyPalette(p)
    }

    /** Re-evaluates system light/dark mode and updates all live overlay colors in place. */
    fun refreshTheme() {
        main.post {
            val next = OverlayTheme.forNightMode(svc.resources.configuration.uiMode)
            if (next != palette) {
                palette = next
                applyPaletteToViews(next)
            }
        }
    }

    private fun ensure() {
        val currentPalette = OverlayTheme.forNightMode(svc.resources.configuration.uiMode)
        val themeChanged = currentPalette != palette
        palette = currentPalette
        ensureInk()
        if (root != null) {
            if (themeChanged) applyPaletteToViews(currentPalette)
            return
        }
        val strokePx = dp(1).coerceAtLeast(1)
        val r = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(palette.pillBg)
                cornerRadius = dp(24).toFloat()
                setStroke(strokePx, palette.pillStroke)
            }
            elevation = dp(8).toFloat()
        }
        val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // A fixed-size drawn glyph instead of an emoji: same size for every state, so the pill never jumps in width.
        val ic = GlyphView(svc).apply { glyph = "●"; tint = palette.accent }
        row.addView(ic, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        val st = TextView(svc).apply {
            setTextColor(palette.textPrimary); textSize = 13f; maxLines = 1; maxWidth = dp(150)
            ellipsize = android.text.TextUtils.TruncateAt.END
            try { typeface = svc.resources.getFont(R.font.inter_500) } catch (_: Exception) { }
        }
        row.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        val sv = StopView(svc) { onStop?.invoke() }.apply { applyPalette(palette) }
        row.addView(sv, LinearLayout.LayoutParams(dp(48), dp(40)))
        r.addView(row)
        val box = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val at = TextView(svc).apply {
            setTextColor(palette.textPrimary); textSize = 15f; setPadding(0, dp(10), dp(6), dp(8)); maxWidth = dp(280)
            try { typeface = svc.resources.getFont(R.font.inter_600) } catch (_: Exception) { }
        }
        box.addView(at)
        val btns = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL }
        val cBtn = answerPill(false) { answer(false) }
        val okBtn = answerPill(true) { answer(true) }
        btns.addView(cBtn, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        btns.addView(okBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        box.addView(btns)
        r.addView(box)
        stopView = sv
        cancelBtn = cBtn
        confirmBtn = okBtn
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
        // Drag the pill out of the way; a plain tap is handed to the child under it (see tapChildAt).
        // On release the pill springs to the edge in the flick's direction (OverlayPhysics).
        val slop = ViewConfiguration.get(svc).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startLeft = 0; var startTop = 0; var moved = false
        var tracker: VelocityTracker? = null
        r.setOnTouchListener { _, ev ->
            val screenW = svc.resources.displayMetrics.widthPixels
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    motion?.stop(); motion = null
                    pressScale(r, OverlayPhysics.PRESSED_SCALE)
                    tracker?.recycle(); tracker = VelocityTracker.obtain(); tracker?.addMovement(ev)
                    downX = ev.rawX; downY = ev.rawY
                    startLeft = OverlayPhysics.endXToLeft(p.x, screenW, r.width); startTop = p.y
                    moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(ev)
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (Math.abs(dx) + Math.abs(dy) > slop) moved = true
                    if (moved) {
                        val (l, t) = OverlayPhysics.clampDrag(
                            startLeft + dx, startTop + dy, screenW, svc.resources.displayMetrics.heightPixels,
                            r.width, r.height, dp(4)
                        )
                        p.x = OverlayPhysics.leftToEndX(l.toInt(), screenW, r.width); p.y = t.toInt()
                        try { wm.updateViewLayout(r, p) } catch (_: Exception) { }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(ev)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle(); tracker = null
                    pressScale(r, 1f)
                    if (moved) springToEdge(r, p, if (ev.actionMasked == MotionEvent.ACTION_UP) vx else 0f, if (ev.actionMasked == MotionEvent.ACTION_UP) vy else 0f)
                    else if (ev.actionMasked == MotionEvent.ACTION_UP) tapChildAt(r, ev.x, ev.y)
                    moved = false
                    true
                }
                else -> true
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
            val compact = OverlayTheme.formatCompactStatus(words, maxChars = 18)
            statusView?.text = compact
            statusView?.visibility = if (compact.isEmpty()) View.GONE else View.VISIBLE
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
            motion?.stop(); motion = null
            stopScaleSpring(root)
            root = null; params = null; iconView = null; statusView = null; askBox = null; askText = null; stopView = null; confirmBtn = null; cancelBtn = null; ink = null
        }
    }

    /**
     * After a drag, the pill glides to an edge on a lightly damped spring that keeps the finger's momentum,
     * so a flick carries it across and it settles softly instead of stopping dead. Its place is remembered,
     * so it stays out of the way and comes back there next time.
     */
    private fun springToEdge(r: View, p: WindowManager.LayoutParams, vx: Float, vy: Float) {
        val dm = svc.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val w = if (r.width > 0) r.width else dp(120)
        val margin = dp(12)
        val left = OverlayPhysics.endXToLeft(p.x, screenW, w).toFloat()
        val targetLeft = OverlayPhysics.snapTargetLeft(left, vx, screenW, w, margin, flingMin = dp(220).toFloat())
        val targetTop = OverlayPhysics.snapTargetTop(p.y.toFloat(), vy, screenH, r.height, margin)
        svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_X, OverlayPhysics.leftToEndX(targetLeft, screenW, w)).putInt(KEY_Y, targetTop).apply()
        motion?.stop()
        val sx = OverlayPhysics.Spring(
            left, OverlayPhysics.snapStartVelocity(left, targetLeft.toFloat(), vx), targetLeft.toFloat(), omega = 15f, zeta = 0.82f
        )
        val sy = OverlayPhysics.Spring(
            p.y.toFloat(), OverlayPhysics.snapStartVelocity(p.y.toFloat(), targetTop.toFloat(), vy, maxSpeed = 3000f),
            targetTop.toFloat(), omega = 15f, zeta = 0.9f
        )
        motion = Motion(r, p, sx, sy, screenW, w).also { it.start() }
    }

    /** Frame-by-frame spring driver for the pill's window position. */
    private inner class Motion(
        private val r: View, private val p: WindowManager.LayoutParams,
        private val sx: OverlayPhysics.Spring, private val sy: OverlayPhysics.Spring,
        private val screenW: Int, private val w: Int,
    ) : Choreographer.FrameCallback {
        private var last = 0L
        private var running = false
        fun start() { running = true; last = 0L; Choreographer.getInstance().postFrameCallback(this) }
        fun stop() { running = false; Choreographer.getInstance().removeFrameCallback(this) }
        override fun doFrame(frameTimeNanos: Long) {
            if (!running || root !== r) return
            val dt = if (last == 0L) 1f / 60f else ((frameTimeNanos - last) / 1e9f).coerceIn(0.001f, 0.05f)
            last = frameTimeNanos
            sx.step(dt); sy.step(dt)
            val done = sx.settled() && sy.settled(velEps = 6f)
            val left = if (done) sx.target else sx.value
            val top = if (done) sy.target else sy.value
            p.x = OverlayPhysics.leftToEndX(Math.round(left), screenW, w); p.y = Math.round(top)
            try { wm.updateViewLayout(r, p) } catch (_: Exception) { }
            if (done) running = false else Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Subtle press: shrink to 0.96 while held, spring back to 1.0 on release. */
    private fun pressScale(r: View, to: Float) {
        scaleFrame?.let { Choreographer.getInstance().removeFrameCallback(it) }
        val spring = OverlayPhysics.Spring(
            r.scaleX, scaleSpring?.velocity ?: 0f, to,
            omega = if (to < 1f) 40f else 22f, zeta = if (to < 1f) 1f else 0.6f
        )
        scaleSpring = spring
        var last = 0L
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(t: Long) {
                if (root !== r) return
                val dt = if (last == 0L) 1f / 60f else ((t - last) / 1e9f).coerceIn(0.001f, 0.05f)
                last = t
                spring.step(dt)
                if (spring.settled(posEps = 0.002f, velEps = 0.05f)) { r.scaleX = to; r.scaleY = to; return }
                r.scaleX = spring.value; r.scaleY = spring.value
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        scaleFrame = cb
        Choreographer.getInstance().postFrameCallback(cb)
    }

    private fun stopScaleSpring(r: View?) {
        scaleFrame?.let { Choreographer.getInstance().removeFrameCallback(it) }
        scaleFrame = null; scaleSpring = null
        r?.let { it.scaleX = 1f; it.scaleY = 1f }
    }

    /** The root owns the touch stream while dragging, so a plain tap is handed to the clickable child under it. */
    private fun tapChildAt(v: View, x: Float, y: Float): Boolean {
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i)
                if (c.visibility != View.VISIBLE) continue
                val cx = x - c.left; val cy = y - c.top
                if (cx >= 0 && cy >= 0 && cx < c.width && cy < c.height && tapChildAt(c, cx, cy)) return true
            }
        }
        return v.isClickable && v.performClick()
    }

    private fun answer(ok: Boolean) {
        val p = pending
        pending = null
        asking = false
        askBox?.visibility = View.GONE
        p?.invoke(ok)
    }

    /** Blocks the calling (worker) thread until the user taps Confirm or Cancel. Times out as Cancel. */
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

    private val passThroughFailsafe = Runnable {
        try {
            val r = root
            val p = params
            if (r != null && p != null && (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) {
                p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                r.alpha = 1f
                wm.updateViewLayout(r, p)
            }
        } catch (_: Exception) { }
    }

    /** Lets injected gestures reach the app under the pill. Runs synchronously on the main thread, with a 2s failsafe. */
    fun passThrough(on: Boolean) {
        val latch = CountDownLatch(1)
        main.post {
            main.removeCallbacks(passThroughFailsafe)
            try {
                val r = root
                val p = params
                if (r != null && p != null) {
                    p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    r.alpha = if (on) 0.35f else 1f
                    wm.updateViewLayout(r, p)
                    if (on) main.postDelayed(passThroughFailsafe, 2_000L)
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
        private var accentColor = palette.accent
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = accentColor }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat(); color = accentColor }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val loc = IntArray(2)

        fun applyPalette(p: OverlayTheme.Palette) {
            accentColor = p.accent
            glow.color = accentColor
            edge.color = accentColor
            invalidate()
        }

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
                    ring.color = accentColor; ring.alpha = ((1f - HumanTouch.easeOut(k)) * (if (i == 0) 170 else 110)).toInt()
                    ring.strokeWidth = dp(if (i == 0) 2 else 1).toFloat() * 1.2f
                    canvas.drawCircle(r.x - ox, r.y - oy, dp(10) + e * dp(if (i == 0) 30 else 44), ring)
                }
                val k0 = (age / RIPPLE_MS.toFloat()).coerceIn(0f, 1f)
                fill.color = accentColor; fill.alpha = ((1f - HumanTouch.easeOut(k0)) * 70).toInt()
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
                    fill.color = accentColor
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
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayTheme.DARK.stopBg }
    private val sq = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayTheme.DARK.stopGlyph }
    init { isClickable = true; contentDescription = "Stop"; setOnClickListener { onClick() } }
    fun applyPalette(p: OverlayTheme.Palette) { bg.color = p.stopBg; sq.color = p.stopGlyph; invalidate() }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val h = height.toFloat()
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), h), h / 2f, h / 2f, bg)
        val a = 5f * d
        canvas.drawRoundRect(RectF(width / 2f - a, h / 2f - a, width / 2f + a, h / 2f + a), 2f * d, 2f * d, sq)
    }
}

/** Confirm (drawn green check) or Cancel (drawn red cross) for the overlay question, with rounded vector strokes. */
internal class AnswerView(c: Context, private val confirm: Boolean, onClick: () -> Unit) : View(c) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = if (confirm) 0xFF16A34A.toInt() else 0xFFDC2626.toInt()
    }
    private val path = Path()
    init {
        isClickable = true
        contentDescription = if (confirm) "Confirm" else "Cancel"
        setOnClickListener { onClick() }
    }
    fun applyPalette(p: OverlayTheme.Palette, strokePx: Int, radiusPx: Float) {
        stroke.color = if (confirm) p.confirmGlyph else p.cancelGlyph
        background = GradientDrawable().apply {
            setColor(if (confirm) p.confirmBg else p.cancelBg)
            cornerRadius = radiusPx
            setStroke(strokePx, if (confirm) p.confirmStroke else p.cancelStroke)
        }
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f
        val u = 9f * d // half-size of the 18dp glyph
        stroke.strokeWidth = 2.4f * d
        path.reset()
        if (confirm) {
            path.moveTo(cx - u * 0.85f, cy + u * 0.05f)
            path.lineTo(cx - u * 0.25f, cy + u * 0.62f)
            path.lineTo(cx + u * 0.9f, cy - u * 0.6f)
        } else {
            val a = u * 0.62f
            path.moveTo(cx - a, cy - a); path.lineTo(cx + a, cy + a)
            path.moveTo(cx + a, cy - a); path.lineTo(cx - a, cy + a)
        }
        canvas.drawPath(path, stroke)
    }
}
