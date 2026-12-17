package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Floating bar over any app: current step, Stop, and the Confirm / Cancel gate. No extra permission needed. */
class Overlay(private val svc: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var statusView: TextView? = null
    private var askBox: LinearLayout? = null
    private var askText: TextView? = null
    @Volatile private var pending: ((Boolean) -> Unit)? = null
    var onStop: (() -> Unit)? = null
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
        setPadding(dp(16), dp(9), dp(16), dp(9))
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(999).toFloat() }
        setOnClickListener { onClick() }
    }

    /** A calm dark bar in the Freefall style: what it is doing, Stop, and the Confirm / Cancel gate. */
    private fun ensure() {
        if (root != null) return
        val r = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply { setColor(0xF20E1116.toInt()); cornerRadius = dp(22).toFloat() }
            elevation = dp(8).toFloat()
        }
        val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(View(svc).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFFF8A4C.toInt()) } },
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) })
        val st = TextView(svc).apply {
            setTextColor(0xFFF7F4EE.toInt()); textSize = 14f; maxLines = 2; text = "Working"
            try { typeface = svc.resources.getFont(R.font.inter_500) } catch (_: Exception) { }
        }
        row.addView(st, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(pill("Stop", 0x26FFFFFF, 0xFFFF9B9B.toInt()) { onStop?.invoke() })
        r.addView(row)
        val box = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val at = TextView(svc).apply {
            setTextColor(0xFFF7F4EE.toInt()); textSize = 15f; setPadding(0, dp(12), dp(6), dp(10))
            try { typeface = svc.resources.getFont(R.font.inter_600) } catch (_: Exception) { }
        }
        box.addView(at)
        val btns = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(pill("Cancel", 0x26FFFFFF, 0xFFF7F4EE.toInt()) { answer(false) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        btns.addView(pill("Confirm", 0xFFFF8A4C.toInt(), 0xFF0E1116.toInt()) { answer(true) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(btns)
        r.addView(box)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP; y = dp(40); horizontalMargin = 0.03f }
        try { wm.addView(r, p) } catch (e: Exception) { StepLog.add("✗ Overlay failed: " + e.message); return }
        root = r; params = p; statusView = st; askBox = box; askText = at
    }

    fun show() { main.post { ensure() } }

    fun status(s: String) { main.post { ensure(); statusView?.text = s } }

    fun hide() {
        main.post {
            answer(false)
            root?.let { try { wm.removeView(it) } catch (_: Exception) { } }
            root = null; params = null; statusView = null; askBox = null; askText = null
        }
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
            askText?.text = question
            askBox?.visibility = View.VISIBLE
            pending = { ok -> result = ok; latch.countDown() }
        }
        val answered = latch.await(timeoutSec, TimeUnit.SECONDS)
        if (!answered) main.post { answer(false) }
        return answered && result
    }

    fun cancelPending() { main.post { answer(false) } }

    /** Lets injected gestures reach the app under the bar. Runs synchronously on the main thread. */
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
}
