package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds a compact, secret-scrubbed escalation payload when the on-phone Mini hands a big
 * request to the paired full AI (Draven). Keeps relay frames well under [MAX_BYTES].
 */
object EscalationContext {
    const val MAX_TURNS = 8
    const val MAX_SCREEN_LINES = 40
    const val MAX_BYTES = 12_000
    const val DEFAULT_REPLY_TIMEOUT_MS = 20_000

    private val SECRET_RE = Regex(
        "(?i)(password|contraseña|passcode|otp|one[- ]time|verification code|código de verificación|pin\\s*:|cvv|card number|secret|token\\s*:|bearer\\s+[a-z0-9._-]+)"
    )

    fun isSafeLine(line: String): Boolean {
        val t = line.trim()
        if (t.isEmpty()) return false
        if (SECRET_RE.containsMatchIn(t)) return false
        return true
    }

    fun build(
        id: String,
        task: String,
        source: String,
        lang: String,
        miniName: String,
        app: String,
        appLabel: String,
        screenLines: List<String>,
        turns: List<String>,
        memory: PhoneMemoryState,
        created: Long = System.currentTimeMillis(),
    ): JSONObject {
        val cleanLang = if (lang.lowercase().startsWith("es")) "es" else "en"
        var screen = screenLines.asSequence()
            .map { it.trim().take(160) }
            .filter { isSafeLine(it) }
            .take(MAX_SCREEN_LINES)
            .toList()
        var recentTurns = turns.takeLast(MAX_TURNS)
            .map { it.trim().take(240) }
            .filter { isSafeLine(it) }
        var memJson = memory.factsJson(maxItems = 8)

        fun assemble(): JSONObject = JSONObject()
            .put("escalation_id", id)
            .put("id", id)
            .put("task", task.trim().take(600))
            .put("source", source)
            .put("status", Job.FOR_BOT)
            .put("mini", miniName)
            .put("lang", cleanLang)
            .put("app", app)
            .put("app_label", appLabel)
            .put("screen", JSONArray(screen))
            .put("turns", JSONArray(recentTurns))
            .put("memory", memJson)
            .put(
                "reply",
                JSONObject()
                    .put("tool", "say")
                    .put("stream_tool", "say_append")
                    .put("timeout_ms", DEFAULT_REPLY_TIMEOUT_MS),
            )
            .put("created", created)

        var payload = assemble()
        // Enforce byte budget: trim screen first, then turns to 4, then memory.
        while (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_BYTES && screen.isNotEmpty()) {
            screen = screen.dropLast(maxOf(1, screen.size / 3))
            payload = assemble()
        }
        if (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_BYTES && recentTurns.size > 4) {
            recentTurns = recentTurns.takeLast(4)
            payload = assemble()
        }
        if (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            memJson = JSONObject()
            payload = assemble()
        }
        return payload
    }
}
