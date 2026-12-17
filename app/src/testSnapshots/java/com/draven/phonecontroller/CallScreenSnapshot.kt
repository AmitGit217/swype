package com.draven.phonecontroller

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/**
 * The live call screen for design review: logo + name + one state word, the soft radial-glow orb,
 * one calm caption line (the multi-line transcript is tucked away), and the three round buttons.
 * Mirrors MiniCallActivity.buildUi at rest (orb mid-breath). Run: gradle -Psnapshots recordPaparazziDebug
 */
class CallScreenSnapshot {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, theme = "Swype")

    @Test fun call() {
        val c = paparazzi.context
        val d = c.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(c.getColor(R.color.page)); setPadding(dp(20), dp(24), dp(20), dp(20))
        }
        val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(c).apply { setImageResource(R.drawable.ic_logo) }, LinearLayout.LayoutParams(dp(36), dp(36)))
        val names = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
        names.addView(TextView(c).apply { setTextAppearance(R.style.T_Title); text = "Mini Claude"; textSize = 19f })
        names.addView(TextView(c).apply { setTextAppearance(R.style.T_Label); text = "Listening" })
        head.addView(names)
        root.addView(head)

        val orbBox = FrameLayout(c)
        val orb = View(c).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                colors = intArrayOf(0xFFFF9A62.toInt(), 0xF2FF8A4C.toInt(), 0x80FF8A4C.toInt(), 0x1FFF8A4C, 0x00FF8A4C)
                gradientRadius = dp(CallIcons.ORB_DP) * 0.5f
            }
            alpha = 0.92f; scaleX = 0.93f; scaleY = 0.93f
        }
        orbBox.addView(orb, FrameLayout.LayoutParams(dp(CallIcons.ORB_DP), dp(CallIcons.ORB_DP), Gravity.CENTER))
        root.addView(orbBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(TextView(c).apply {
            setTextAppearance(R.style.T_Row); textSize = 17f; gravity = Gravity.CENTER; setTextColor(c.getColor(R.color.muted))
            minLines = 1; maxLines = 2; text = "Open YouTube and play lo-fi …"
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(26) })

        val icons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4)) }
        fun round(icon: Int, color: Int?, size: Int) = android.widget.ImageButton(c).apply {
            setImageResource(icon); scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(CallIcons.padding(size)); setPadding(pad, pad, pad, pad)
            background = if (color == null) c.getDrawable(R.drawable.btn_round_side) else GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            if (color != null) imageTintList = android.content.res.ColorStateList.valueOf(c.getColor(R.color.card))
            elevation = dp(if (color == null) 1 else 3).toFloat()
        }.also { icons.addView(it, LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginStart = dp(CallIcons.GAP_DP); marginEnd = dp(CallIcons.GAP_DP) }) }
        round(R.drawable.ic_keyboard, null, CallIcons.SIDE_DP)
        round(R.drawable.ic_end_call, c.getColor(R.color.red), CallIcons.END_DP)
        round(R.drawable.ic_eye, null, CallIcons.SIDE_DP)
        root.addView(icons)
        paparazzi.snapshot(root)
    }
}
