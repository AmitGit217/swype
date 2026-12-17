package com.draven.phonecontroller

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/** The call screen's three round buttons (0.3.11 styling) for design review. Run: gradle -Psnapshots recordPaparazziDebug */
class CallButtonsSnapshot {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, theme = "Swype")

    @Test fun callButtons() {
        val c = paparazzi.context
        val d = c.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setBackgroundColor(c.getColor(R.color.page)); setPadding(0, dp(40), 0, dp(40)) }
        fun round(icon: Int, color: Int?, size: Int) = ImageButton(c).apply {
            setImageResource(icon); scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(CallIcons.padding(size)); setPadding(pad, pad, pad, pad)
            background = if (color == null) c.getDrawable(R.drawable.btn_round_side) else GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            if (color != null) imageTintList = ColorStateList.valueOf(c.getColor(R.color.card))
            elevation = dp(if (color == null) 1 else 3).toFloat()
        }.also { row.addView(it, LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginStart = dp(CallIcons.GAP_DP); marginEnd = dp(CallIcons.GAP_DP) }) }
        round(R.drawable.ic_keyboard, null, CallIcons.SIDE_DP)
        round(R.drawable.ic_end_call, c.getColor(R.color.red), CallIcons.END_DP)
        round(R.drawable.ic_eye, null, CallIcons.SIDE_DP)
        val head = LinearLayout(c).apply { gravity = Gravity.END; setBackgroundColor(c.getColor(R.color.page)); setPadding(dp(20), dp(10), dp(20), dp(10)) }
        head.addView(ImageButton(c).apply { setImageResource(R.drawable.ic_gear); background = c.getDrawable(R.drawable.btn_icon); setPadding(dp(10), dp(10), dp(10), dp(10)); scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val all = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; addView(head); addView(row) }
        paparazzi.snapshot(all)
    }
}
