package com.draven.phonecontroller

import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import org.junit.Rule
import org.junit.Test

/** Renders the main screen for design review. Run: gradle -Psnapshots recordPaparazziDebug */
open class ScreensSnapshot {
    open val mode = SessionParams.RenderingMode.NORMAL
    @get:Rule val paparazzi by lazy { Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, theme = "Swype", renderingMode = mode) }

    private fun set(v: View, id: Int, s: String) { v.findViewById<TextView?>(id)?.text = s }

    private fun fill(v: View, setupDone: Int) {
        val c = v.context
        val d = c.resources.displayMetrics.density
        set(v, R.id.status, "Live")
        v.findViewById<ImageView>(R.id.statusDot).setImageResource(R.drawable.dot_accent)
        set(v, R.id.modelLine, "Free demo")
        set(v, R.id.remoteLine, "Connected · encrypted")
        set(v, R.id.liveLine, "Draven is watching · relay")
        v.findViewById<ImageView>(R.id.liveDot).setImageResource(R.drawable.dot_accent)
        set(v, R.id.wakeLine, "Listening on this phone · say “Draven”")
        v.findViewById<Switch>(R.id.remoteSwitch).isChecked = true
        v.findViewById<Switch>(R.id.wakeSwitch).isChecked = true
        set(v, R.id.botHeader, "DRAVEN")
        set(v, R.id.wakeTitle, "Hey Draven")
        // Everything Android needs is granted, so there is no setup card: just the connected screen.
        v.findViewById<View>(R.id.setupBox).visibility = if (setupDone >= 3) View.GONE else View.VISIBLE
        set(v, R.id.log, listOf(
            "17:14:09  ⚡ type \"Hola mamá\" into [7]",
            "17:14:08  ⚡ tap [2] \"Mamá\"",
            "17:14:06    opened WhatsApp (in front: com.whatsapp)",
            "17:14:05  ⚡ open WhatsApp",
            "17:14:00  👁 Draven is watching live",
        ).joinToString("\n"))
    }

    @Test fun firstLaunch() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        fill(v, 0)
        set(v, R.id.status, "Off")
        v.findViewById<ImageView>(R.id.statusDot).setImageResource(R.drawable.dot_red)
        set(v, R.id.botHeader, "YOUR BOT"); set(v, R.id.wakeTitle, "Wake name")
        set(v, R.id.remoteLine, "Turns on when allowed"); set(v, R.id.liveLine, "Needs remote control"); set(v, R.id.wakeLine, "Pair with your bot first, or set a name in settings")
        v.findViewById<Switch>(R.id.remoteSwitch).isChecked = false
        v.findViewById<Switch>(R.id.wakeSwitch).isChecked = false
        v.findViewById<ImageView>(R.id.liveDot).setImageResource(R.drawable.dot_grey)
        set(v, R.id.setupTitle, "ONE STEP")
        set(v, R.id.setupStep, "Allow Swype to see and tap")
        set(v, R.id.setupDetail, "Android asks you once: Swype Controller, On, Allow. After that Swype connects to your bot by itself. Nothing else to set up.")
        set(v, R.id.setupGo, "Open accessibility")
        v.findViewById<TextView>(R.id.setupAlt).visibility = View.GONE
        set(v, R.id.log, "Nothing yet. Ask Swype to do something.")
        paparazzi.snapshot(v)
    }

    @Test fun main() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        fill(v, 3)
        paparazzi.snapshot(v)
    }
}

/** The whole scrolling page in one image. */
class ScreensFullSnapshot : ScreensSnapshot() {
    override val mode = SessionParams.RenderingMode.V_SCROLL
}
