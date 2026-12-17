package com.draven.phonecontroller

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/**
 * The floating pill for design review: the drawn glyphs that replace the emoji (tap, listening, thinking,
 * typing, scrolling, opening, search) and the drawn stop chip. Uses the real GlyphView / StopView from Overlay.kt.
 * Run: gradle -Psnapshots recordPaparazziDebug
 */
class OverlaySnapshot {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, theme = "Swype")

    @Test fun overlayPills() {
        val c = paparazzi.context
        val d = c.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val page = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(c.getColor(R.color.page)); setPadding(dp(24), dp(40), dp(24), dp(40))
        }
        val states = listOf("👆" to "Search", "👂" to "Listening", "🧠" to "", "⌨" to "hello", "⬇" to "", "🚀" to "YouTube", "🔍" to "weather", "✓" to "Done", "✗" to "Not found", "⚠" to "Send it?")
        for ((icon, words) in states) {
            val pill = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(6), dp(6))
                background = GradientDrawable().apply { setColor(0xF20E1116.toInt()); cornerRadius = dp(24).toFloat() }
                elevation = dp(6).toFloat()
            }
            pill.addView(GlyphView(c).apply { glyph = icon }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
            pill.addView(TextView(c).apply {
                setTextColor(0xFFF7F4EE.toInt()); textSize = 13f; maxLines = 1; text = words
                visibility = if (words.isBlank()) View.GONE else View.VISIBLE
                try { typeface = c.resources.getFont(R.font.inter_500) } catch (_: Exception) { }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            pill.addView(StopView(c) {}, LinearLayout.LayoutParams(dp(44), dp(32)))
            page.addView(pill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
        }
        // Highlight box + tap ripple + ✓ / ✗ marks, drawn the way the ink layer draws them once faded in.
        page.addView(object : View(c) {
            val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); color = 0xFFFF8A4C.toInt() }
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val st = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = 0xFFFFFFFF.toInt(); strokeWidth = dp(2).toFloat() }
            override fun onDraw(canvas: Canvas) {
                val w = width.toFloat()
                val rr = RectF(dp(8).toFloat(), dp(16).toFloat(), w - dp(8), dp(72).toFloat())
                fill.color = 0x1AFF8A4C; canvas.drawRoundRect(rr, dp(12).toFloat(), dp(12).toFloat(), fill)
                canvas.drawRoundRect(rr, dp(12).toFloat(), dp(12).toFloat(), box)
                val rx = w * 0.5f; val ry = dp(44).toFloat()
                val e = 1f - 0.5f * 0.5f * 0.5f
                st.color = 0xFFFF8A4C.toInt(); st.alpha = ((1f - e) * 220).toInt()
                canvas.drawCircle(rx, ry, dp(12) + e * dp(34), st)
                fill.color = 0xFFFF8A4C.toInt(); fill.alpha = ((1f - e) * 90).toInt()
                canvas.drawCircle(rx, ry, dp(9).toFloat(), fill)
                val u = d
                for ((_, ok) in listOf(true, false).withIndex()) {
                    val cx = w * (if (ok) 0.2f else 0.8f); val cy = dp(120).toFloat()
                    fill.color = if (ok) 0xFF16A34A.toInt() else 0xFFDC2626.toInt(); fill.alpha = 235
                    canvas.drawCircle(cx, cy, dp(13).toFloat(), fill)
                    st.color = 0xFFFFFFFF.toInt(); st.alpha = 255
                    val p = Path()
                    if (ok) { p.moveTo(cx - 5 * u, cy); p.lineTo(cx - 1.5f * u, cy + 3.5f * u); p.lineTo(cx + 5.5f * u, cy - 3.5f * u) }
                    else { p.moveTo(cx - 4 * u, cy - 4 * u); p.lineTo(cx + 4 * u, cy + 4 * u); p.moveTo(cx + 4 * u, cy - 4 * u); p.lineTo(cx - 4 * u, cy + 4 * u) }
                    canvas.drawPath(p, st)
                }
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(160)).apply { topMargin = dp(10) })
        paparazzi.snapshot(page)
    }
}
