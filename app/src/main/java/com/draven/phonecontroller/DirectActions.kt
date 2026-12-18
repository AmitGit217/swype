package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct commands from Draven: tap, type, scroll, back, home, open, enter, wait. Each runs at once (no task
 * planner, no extra round trip) and the reply carries the screen as it is right after, so Draven does not
 * need a separate observe. The same safety gate as tasks applies: send / delete / pay / submit taps, the
 * keyboard's Enter (it can send), and typing into password fields wait for the user's Confirm on the phone.
 */
class DirectActions(private val svc: ControllerService) {
    private val act = PhoneActions(svc)

    fun run(args: JSONObject): JSONObject {
        val parsed = ActSpec.parseBatch(args)
        if (parsed !is List<*>) throw IllegalArgumentException(parsed.toString())
        if (svc.isBusy()) throw IllegalStateException("a task is running; stop it first")
        val done = JSONArray()
        var error: String? = null
        for (a in parsed.filterIsInstance<ActSpec>()) {
            StepLog.add("⚡ " + describe(a))
            error = try { exec(a) } catch (e: InterruptedException) { "stopped" } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            done.put(JSONObject().put("action", describe(a)).put("ok", error == null).apply { error?.let { put("error", it) } })
            if (error != null) { StepLog.add("  ✗ " + error); break }
            Thread.sleep(if (a.action == "open") 0 else 250)
        }
        settle()
        val els = act.snapshot()
        return JSONObject().put("ok", error == null).put("done", done).apply { error?.let { put("error", it) } }
            .put("app", act.foregroundApp())
            .put("lines", JSONArray(act.describeForModel(els).lines().filter { it.isNotBlank() }))
            .put("waiting_for_user_confirm", svc.overlay.asking)
    }

    private fun describe(a: ActSpec): String = when (a.action) {
        "tap", "long_press" -> a.action + " " + (a.index?.let { "[$it]" } ?: "") + (a.label?.let { " \"$it\"" } ?: "") +
            (if (a.x != null && a.y != null) " at " + a.x.toInt() + "," + a.y.toInt() else "")
        "type" -> "type \"" + (a.text ?: "").take(40) + "\"" + (a.index?.let { " into [$it]" } ?: "")
        "scroll" -> "scroll " + if (a.down) "down" else "up"
        "open" -> "open " + a.app
        "wait" -> "wait " + a.ms + " ms"
        else -> a.action
    }

    private fun target(a: ActSpec, els: List<UiElement>, editable: Boolean = false): UiElement? {
        val byIndex = a.index?.let { els.getOrNull(it) }
        if (byIndex != null && (a.label == null || byIndex.label().contains(a.label, ignoreCase = true))) return byIndex
        return a.label?.let { act.find(it, els, editableOnly = editable) ?: act.find(it, els) }
    }

    private fun confirm(q: String): Boolean = svc.confirmFromRemote(q)

    private fun exec(a: ActSpec): String? {
        when (a.action) {
            "tap", "long_press" -> {
                val els = act.snapshot()
                val e = target(a, els) ?: if (a.index == null && a.label != null && IconFallback.parseCoordTag(a.label) == null) {
                    act.findWithScroll(a.label, maxScrolls = 2)
                } else null
                if (e == null && (a.x == null || a.y == null)) return "can't see that element now (screen changed?)"
                if (e != null) {
                    Safety.riskReason(e.safetyText())?.let { r -> if (!confirm("Tap \"" + e.label().take(40) + "\"? " + r)) return "cancelled by you" }
                    val ok = if (a.action == "tap") act.click(e) else act.longPress(e.bounds.exactCenterX(), e.bounds.exactCenterY())
                    return if (ok) null else "tap failed"
                }
                // Raw coordinates: we can't read what is there, so ask only if what's under the point looks risky.
                val under = els.lastOrNull { it.bounds.contains(a.x!!.toInt(), a.y!!.toInt()) }
                under?.let { u -> Safety.riskReason(u.safetyText())?.let { r -> if (!confirm("Tap \"" + u.label().take(40) + "\"? " + r)) return "cancelled by you" } }
                val ok = if (a.action == "tap") act.tapAt(a.x!!, a.y!!) else act.longPress(a.x!!, a.y!!)
                return if (ok) null else "tap failed"
            }
            "type" -> {
                val els = act.snapshot()
                val e = target(a, els, editable = true)?.takeIf { it.editable }
                    ?: (if (a.index == null && a.label == null) act.focusedInput() ?: els.firstOrNull { it.editable } else null)
                    ?: return "no text field there"
                if (Safety.isPasswordField(e.password, e.safetyText()) && !confirm("Type into a password / PIN field?")) return "cancelled by you"
                if (!act.typeInto(e, a.text ?: "")) return "typing failed"
                if (a.submit) return exec(ActSpec("enter"))
                return null
            }
            "enter" -> {
                if (!confirm("Press Enter? In a chat this can send the message.")) return "cancelled by you"
                return if (act.enter()) null else "no field to press Enter in (Android 11+ needed)"
            }
            "scroll" -> return if (act.scroll(a.down)) null else "nothing to scroll"
            "back" -> return if (act.back()) null else "back failed"
            "home" -> return if (act.home()) null else "home failed"
            "open" -> return act.openAppVerified(a.app!!).first
            "wait" -> { Thread.sleep(a.ms); return null }
        }
        return "unknown action"
    }

    /** Waits until the screen stops changing (or 1.5 s), so the reply shows the result of the action. */
    private fun settle() {
        var prev = ""
        val end = System.currentTimeMillis() + 1500
        Thread.sleep(150)
        while (System.currentTimeMillis() < end) {
            val now = act.describeForModel(act.snapshot(120))
            if (now == prev) return
            prev = now
            Thread.sleep(200)
        }
    }
}
