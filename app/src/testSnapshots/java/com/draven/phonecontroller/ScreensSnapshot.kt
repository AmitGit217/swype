package com.draven.phonecontroller

import android.view.View
import android.widget.ImageView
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
    private fun dot(v: View, id: Int, d: Int) = v.findViewById<ImageView>(id).setImageResource(d)
    private fun show(v: View, id: Int, on: Boolean) { v.findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }

    /** The connected screen, as MainActivity fills it for a phone paired with an AI called [bot]. */
    private fun connected(v: View, bot: String) {
        set(v, R.id.status, "Live"); dot(v, R.id.statusDot, R.drawable.dot_accent)
        set(v, R.id.stateLine, "Ready · Connected to $bot"); dot(v, R.id.stateDot, R.drawable.dot_green)
        v.findViewById<TextView>(R.id.task).hint = "Ask Mini $bot"
        set(v, R.id.remoteLine, "Connected to $bot · encrypted")
        set(v, R.id.wakeLine, "Say “$bot”")
        show(v, R.id.setupBox, false); show(v, R.id.mainBox, true); show(v, R.id.connectAi, false)
        set(v, R.id.log, listOf(
            "📞 Tapped \"Iniciar un chat de voz\"",
            "🎙 Heard \"$bot\"",
            "🤖 Mini $bot · job (skill call mom)",
        ).joinToString("\n"))
    }

    /** First open: step 1 of the two-step setup. */
    @Test fun firstLaunch() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        set(v, R.id.status, "Off"); dot(v, R.id.statusDot, R.drawable.dot_red)
        show(v, R.id.setupBox, true); show(v, R.id.mainBox, false)
        set(v, R.id.setupTitle, "STEP 1 OF 2")
        set(v, R.id.setupStep, "Let Swype see and tap")
        set(v, R.id.setupDetail, "Turn on Swype Controller, then Allow.")
        set(v, R.id.setupGo, "Allow see and tap")
        paparazzi.snapshot(v)
    }

    /** A brand-new phone, setup done, never paired: the connect icon shows. */
    @Test fun newPhone() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        set(v, R.id.status, "Ready")
        show(v, R.id.setupBox, false); show(v, R.id.mainBox, true); show(v, R.id.connectAi, true)
        set(v, R.id.stateLine, "Ready · No AI connected"); dot(v, R.id.stateDot, R.drawable.dot_grey)
        set(v, R.id.remoteLine, "No AI connected")
        set(v, R.id.wakeLine, "Connect an AI first, or set a name below")
        paparazzi.snapshot(v)
    }

    @Test fun main() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        connected(v, "Claude")
        paparazzi.snapshot(v)
    }
}

/** The whole scrolling page in one image (settings open). */
class ScreensFullSnapshot : ScreensSnapshot() {
    override val mode = SessionParams.RenderingMode.V_SCROLL
}
