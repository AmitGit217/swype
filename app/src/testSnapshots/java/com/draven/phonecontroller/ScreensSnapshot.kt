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

    /** The connected screen, as MainActivity fills it for a phone paired with a bot called [bot]. */
    private fun connected(v: View, bot: String) {
        set(v, R.id.status, "Live"); dot(v, R.id.statusDot, R.drawable.dot_accent)
        set(v, R.id.heroLine, "$bot is watching live"); dot(v, R.id.heroDot, R.drawable.dot_accent)
        set(v, R.id.miniName, "Mini $bot"); set(v, R.id.miniTitle, "Mini $bot")
        v.findViewById<TextView>(R.id.task).hint = "Ask Mini $bot"
        set(v, R.id.modelLine, "Works offline")
        set(v, R.id.botHeader, bot.uppercase())
        set(v, R.id.remoteLine, "Connected · encrypted")
        set(v, R.id.liveLine, "$bot is watching · relay"); dot(v, R.id.liveDot, R.drawable.dot_accent)
        set(v, R.id.miniLine, "Works offline · 2 skills · 1 job")
        set(v, R.id.wakeTitle, "Hey $bot"); set(v, R.id.wakeLine, "Listening · tap to stop · say “$bot”")
        v.findViewById<View>(R.id.setupBox).visibility = View.GONE
        v.findViewById<View>(R.id.sendAgent).visibility = View.GONE
        set(v, R.id.log, listOf(
            "📞 Tapped \"Iniciar un chat de voz\"",
            "🎙 Heard \"$bot\"",
            "🤖 Mini $bot · job (skill call mom)",
            "📥 Mini $bot took a job from $bot",
        ).joinToString("\n"))
    }

    @Test fun firstLaunch() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        set(v, R.id.status, "Off"); dot(v, R.id.statusDot, R.drawable.dot_red)
        set(v, R.id.heroLine, "Allow Swype to start"); dot(v, R.id.heroDot, R.drawable.dot_red)
        set(v, R.id.botHeader, "YOUR BOT")
        set(v, R.id.remoteLine, "Turns on when allowed"); set(v, R.id.liveLine, "Not watching")
        set(v, R.id.miniLine, "Works offline"); set(v, R.id.wakeLine, "Off · Advanced to turn on")
        set(v, R.id.setupDetail, "Android asks you once: Swype Controller, On, Allow. After that Swype connects to your bot by itself. Nothing else to set up.")
        set(v, R.id.log, "Nothing yet.")
        paparazzi.snapshot(v)
    }

    /** A brand-new phone, accessibility on, never paired: one row to forward to the agent. */
    @Test fun newPhone() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        set(v, R.id.status, "Ready")
        set(v, R.id.heroLine, "Ready · not paired yet"); dot(v, R.id.heroDot, R.drawable.dot_grey)
        set(v, R.id.botHeader, "YOUR BOT")
        set(v, R.id.remoteLine, "Waiting for your agent"); set(v, R.id.liveLine, "Not watching")
        set(v, R.id.miniLine, "Works offline"); set(v, R.id.wakeLine, "Pair with your bot first, or set a name in settings")
        v.findViewById<View>(R.id.setupBox).visibility = View.GONE
        v.findViewById<View>(R.id.sendAgent).visibility = View.VISIBLE
        set(v, R.id.log, "Nothing yet.")
        paparazzi.snapshot(v)
    }

    @Test fun main() {
        val v = paparazzi.inflate<View>(R.layout.activity_main)
        connected(v, "Draven")
        paparazzi.snapshot(v)
    }
}

/** The whole scrolling page in one image. */
class ScreensFullSnapshot : ScreensSnapshot() {
    override val mode = SessionParams.RenderingMode.V_SCROLL
}
