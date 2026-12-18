package com.draven.phonecontroller

import org.json.JSONObject

/** One action an AI model asks for. Pure Kotlin + org.json, unit-testable. */
sealed class AgentAction {
    abstract fun describe(): String

    data class Tap(val index: Int?, val label: String?) : AgentAction() {
        override fun describe() = "Tap " + (if (index != null) "[" + index + "] " else "") + (label?.let { "\"" + it + "\"" } ?: "")
    }
    data class Type(val index: Int?, val text: String) : AgentAction() {
        override fun describe() = "Type \"" + text + "\"" + (if (index != null) " into [" + index + "]" else "")
    }
    data class Scroll(val down: Boolean) : AgentAction() {
        override fun describe() = if (down) "Scroll down" else "Scroll up"
    }
    object Back : AgentAction() { override fun describe() = "Go back" }
    object Home : AgentAction() { override fun describe() = "Go home" }
    data class Open(val app: String) : AgentAction() { override fun describe() = "Open \"" + app + "\"" }
    data class Wait(val seconds: Int) : AgentAction() { override fun describe() = "Wait " + seconds + "s" }
    data class Done(val answer: String) : AgentAction() { override fun describe() = "Done" }
    data class Invalid(val reason: String) : AgentAction() { override fun describe() = "Invalid reply: " + reason }
}

object AgentProtocol {
    const val MAX_STEPS = 20

    val SYSTEM = """
You control an Android phone for the user, one action at a time.
You get the task, the actions done so far, and the current screen as a numbered list of elements.
Reply with ONE JSON object (or a JSON array of 2-3 sequential actions on the same screen) and nothing else. Allowed actions:
{"action":"tap","index":3}
{"action":"type","index":5,"text":"hello"}   (index of an editable field; omit index to type into the focused field)
{"action":"scroll","direction":"down"}        (or "up")
{"action":"back"}
{"action":"home"}
{"action":"open","app":"WhatsApp"}            (launch an installed app by name)
{"action":"wait","seconds":2}
{"action":"done","answer":"short answer or summary for the user"}
Rules: prefer indexes from the list. Never invent passwords, card numbers or codes; if one is needed, reply done and say so.
The phone asks the user before anything that sends, deletes, pays or submits, so just choose the right action.
If the task is finished or impossible, reply done.
""".trim()

    fun userPrompt(task: String, screen: String, history: List<String>): String {
        val sb = StringBuilder()
        sb.append("TASK: ").append(task).append("\n\n")
        sb.append("DONE SO FAR:\n")
        if (history.isEmpty()) sb.append("(nothing yet)\n") else history.takeLast(15).forEachIndexed { i, h -> sb.append(i + 1).append(". ").append(h).append('\n') }
        sb.append("\nCURRENT SCREEN:\n").append(screen.ifBlank { "(no readable elements)" })
        sb.append("\n\nReply with one JSON action.")
        return sb.toString()
    }

    fun parse(raw: String): AgentAction = SwypeCore.parseAction(raw)

    /**
     * Validates a single-step or multi-step JSON plan via Rust [SwypeCore.validatePlan] (with bounds
     * checks against [screenLen]). Falls back to single-object extraction only for prose-wrapped replies
     * from chatty remote models, still enforcing index bounds.
     */
    fun parsePlan(raw: String, screenLen: Int = -1): SwypeCore.PlanCheck {
        val strict = SwypeCore.validatePlan(raw, screenLen)
        if (strict.ok && strict.steps.isNotEmpty()) return strict
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) return strict
        val single = parse(raw)
        if (single is AgentAction.Invalid) return strict
        val idx = when (single) {
            is AgentAction.Tap -> single.index
            is AgentAction.Type -> single.index
            else -> null
        }
        if (idx != null && (idx < 0 || (screenLen >= 0 && idx >= screenLen))) {
            return SwypeCore.PlanCheck(false, emptyList(), listOf("step 0: index " + idx + " out of bounds"))
        }
        return SwypeCore.PlanCheck(true, listOf(single), emptyList())
    }

    internal fun parseKotlin(raw: String): AgentAction {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return AgentAction.Invalid("no JSON object")
        val o = try { JSONObject(raw.substring(start, end + 1)) } catch (e: Exception) {
            return AgentAction.Invalid("bad JSON")
        }
        val index: Int? = if (o.has("index") && !o.isNull("index")) o.optInt("index", -1).takeIf { it >= 0 } else null
        fun str(k: String) = if (o.has(k) && !o.isNull(k)) o.optString(k, "").trim() else ""
        return when (str("action").lowercase()) {
            "tap", "click", "press" -> {
                val label = str("label").ifBlank { str("text") }.ifBlank { null }
                if (index == null && label == null) AgentAction.Invalid("tap without index or label") else AgentAction.Tap(index, label)
            }
            "type", "input", "write" -> if (!o.has("text")) AgentAction.Invalid("type without text") else AgentAction.Type(index, o.optString("text", ""))
            "scroll", "swipe" -> AgentAction.Scroll(down = str("direction").lowercase() != "up")
            "back" -> AgentAction.Back
            "home" -> AgentAction.Home
            "open", "launch" -> str("app").ifBlank { str("name") }.let { if (it.isBlank()) AgentAction.Invalid("open without app") else AgentAction.Open(it) }
            "wait" -> AgentAction.Wait(o.optInt("seconds", 2).coerceIn(1, 30))
            "done", "finish", "answer" -> AgentAction.Done(str("answer").ifBlank { str("text") })
            "" -> AgentAction.Invalid("missing action")
            else -> AgentAction.Invalid("unknown action " + str("action"))
        }
    }
}
