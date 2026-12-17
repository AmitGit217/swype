package com.draven.phonecontroller

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** On-screen step log shared by the app screen and the floating overlay. */
object StepLog {
    private val lines = ArrayList<String>()
    private val listeners = ArrayList<() -> Unit>() // touched on main thread only
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    /** Also called (on the caller's thread) for every line; the live session forwards them to Draven. */
    @Volatile var sink: ((String) -> Unit)? = null

    fun add(msg: String) {
        try { sink?.invoke(msg) } catch (_: Exception) { }
        synchronized(lines) {
            lines.add(fmt.format(Date()) + "  " + msg)
            while (lines.size > 400) lines.removeAt(0)
        }
        notifyListeners()
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun last(): String = synchronized(lines) { lines.lastOrNull() ?: "" }

    fun clear() {
        synchronized(lines) { lines.clear() }
        notifyListeners()
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    private fun notifyListeners() {
        main.post { listeners.toList().forEach { it() } }
    }
}
