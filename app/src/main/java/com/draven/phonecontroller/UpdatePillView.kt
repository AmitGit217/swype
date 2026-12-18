package com.draven.phonecontroller

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * The updater pill: warm white, #E8E3DC hairline, a #FF8A4C dot, a short label, and a drawn download arrow.
 * While downloading, a thin accent arc traces the hairline as progress (it sweeps gently when size is unknown).
 */
class UpdatePillView @JvmOverloads constructor(
    c: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(c, attrs, defStyleAttr) {
    private var ui = UpdateChecker.Ui()
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFDFB.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d; color = 0xFFE8E3DC.toInt() }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * d; color = 0xFFFF8A4C.toInt(); strokeCap = Paint.Cap.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF8A4C.toInt() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2B313B.toInt(); textSize = 13f * resources.displayMetrics.scaledDensity
        try { typeface = resources.getFont(R.font.inter_500) } catch (_: Exception) { }
    }
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.7f * d; color = 0xFF2B313B.toInt(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()
    private var sweep = 0f
    private var spin: ValueAnimator? = null

    init {
        isClickable = true; isFocusable = true
        elevation = 1f * d
        visibility = GONE
    }

    fun bind(next: UpdateChecker.Ui) {
        ui = next
        val show = next.phase != UpdateChecker.Phase.HIDDEN
        if (show && visibility != VISIBLE) {
            visibility = VISIBLE; alpha = 0f; translationY = -6f * d
            animate().alpha(1f).translationY(0f).setDuration(260).start()
        } else if (!show && visibility == VISIBLE) {
            animate().alpha(0f).setDuration(180).withEndAction { if (ui.phase == UpdateChecker.Phase.HIDDEN) visibility = GONE }.start()
        }
        val indeterminate = next.phase == UpdateChecker.Phase.DOWNLOADING && next.progress < 0
        if (indeterminate && spin == null) {
            spin = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 1100; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
                addUpdateListener { sweep = it.animatedValue as Float; invalidate() }
                start()
            }
        } else if (!indeterminate) { spin?.cancel(); spin = null }
        contentDescription = when (next.phase) {
            UpdateChecker.Phase.DOWNLOADING -> "Downloading update " + (next.version ?: "")
            UpdateChecker.Phase.ERROR -> "Update failed, tap to retry"
            UpdateChecker.Phase.READY, UpdateChecker.Phase.NEEDS_PERMISSION -> "Install update " + (next.version ?: "")
            else -> "Update to " + (next.version ?: "")
        }
        requestLayout(); invalidate()
    }

    override fun onDetachedFromWindow() { spin?.cancel(); spin = null; super.onDetachedFromWindow() }

    private fun label() = UpdateChecker.label(ui)

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = 12 * d + 6 * d + 7 * d + ink.measureText(label()) + 8 * d + 14 * d + 12 * d
        setMeasuredDimension(w.toInt(), (34 * d).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        val inset = 1f * d
        val rr = RectF(inset, inset, w - inset, h - inset)
        canvas.drawRoundRect(rr, h / 2f, h / 2f, fill)
        canvas.drawRoundRect(rr, h / 2f, h / 2f, line)
        if (ui.phase == UpdateChecker.Phase.DOWNLOADING) {
            path.reset(); path.addRoundRect(rr, h / 2f, h / 2f, Path.Direction.CW)
            if (ui.progress < 0) canvas.drawArc(rr, sweep, 70f, false, arc)
            else canvas.drawArc(rr, -90f, 360f * ui.progress / 100f, false, arc)
        }
        var x = 12 * d
        val dotColor = if (ui.phase == UpdateChecker.Phase.ERROR) 0xFFDC2626.toInt() else 0xFFFF8A4C.toInt()
        dot.color = dotColor
        canvas.drawCircle(x + 3 * d, h / 2f, 3 * d, dot)
        x += 6 * d + 7 * d
        val fm = ink.fontMetrics
        canvas.drawText(label(), x, h / 2f - (fm.ascent + fm.descent) / 2f, ink)
        x += ink.measureText(label()) + 8 * d
        // Right glyph: download arrow, retry arrow on error, check-free install arrow-into-tray when ready.
        val cx = x + 7 * d; val cy = h / 2f; val u = 5.5f * d
        icon.color = if (ui.phase == UpdateChecker.Phase.ERROR) 0xFFDC2626.toInt() else 0xFF2B313B.toInt()
        path.reset()
        when (ui.phase) {
            UpdateChecker.Phase.ERROR -> {
                canvas.drawArc(RectF(cx - u, cy - u, cx + u, cy + u), -50f, 290f, false, icon)
                path.moveTo(cx + u * 0.95f, cy - u * 1.25f); path.lineTo(cx + u * 0.72f, cy - u * 0.55f); path.lineTo(cx + u * 0.05f, cy - u * 0.85f)
            }
            UpdateChecker.Phase.READY, UpdateChecker.Phase.NEEDS_PERMISSION -> {
                // arrow into tray, pointing up-right out of it: "install"
                path.moveTo(cx - u * 0.6f, cy + u * 0.6f); path.lineTo(cx + u * 0.6f, cy - u * 0.6f)
                path.moveTo(cx - u * 0.1f, cy - u * 0.6f); path.lineTo(cx + u * 0.6f, cy - u * 0.6f); path.lineTo(cx + u * 0.6f, cy + u * 0.1f)
            }
            else -> {
                path.moveTo(cx, cy - u); path.lineTo(cx, cy + u * 0.45f)
                path.moveTo(cx - u * 0.6f, cy - u * 0.1f); path.lineTo(cx, cy + u * 0.5f); path.lineTo(cx + u * 0.6f, cy - u * 0.1f)
                path.moveTo(cx - u * 0.85f, cy + u); path.lineTo(cx + u * 0.85f, cy + u)
            }
        }
        canvas.drawPath(path, icon)
    }
}
