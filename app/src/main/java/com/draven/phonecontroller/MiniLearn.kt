package com.draven.phonecontroller

import org.json.JSONArray

/**
 * Small offline learning loop for the mini. No model.
 * - When the mini hands a request to the connected bot, it remembers the request (unless it may hold a secret).
 * - When the bot later teaches a skill, the remembered request that best matches that skill is added as one of
 *   its trigger phrases, so the user's own wording runs it next time.
 * - When the bot later runs a phone task itself (remote run_task) and it succeeds with steps the free planner
 *   can run, the most recent remembered request becomes a taught skill with those steps.
 * At most MAX remembered requests, kept on the phone.
 */
object MiniLearn {
    const val MAX = 20
    private const val MATCH = 0.5

    private val SECRET = Regex("(?i)(password|passcode|contrase|pin\\b|token|pair|c[oó]digo|code|secret|clave|\\b\\d{4,}\\b|[a-z0-9]{16,})")

    fun safe(request: String): Boolean = request.isNotBlank() && request.length <= 200 && !SECRET.containsMatchIn(request)

    fun parse(json: String): List<String> = try {
        val a = JSONArray(json); (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    } catch (_: Exception) { emptyList() }

    fun toJson(list: List<String>): String = JSONArray(list).toString()

    fun remember(list: List<String>, request: String): List<String> {
        val r = request.trim()
        if (!safe(r)) return list
        val n = MiniMatch.norm(r)
        return (list.filter { MiniMatch.norm(it) != n } + r).takeLast(MAX)
    }

    private fun overlap(a: String, b: String): Double {
        val x = MiniMatch.words(a); val y = MiniMatch.words(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        return x.intersect(y).size.toDouble() / minOf(x.size, y.size)
    }

    /** Adds the best matching remembered request as a phrase of a skill the bot just taught. */
    fun onTaught(pending: List<String>, skill: Skill): Pair<Skill, List<String>> {
        val keys = skill.phrases + skill.name
        val best = pending.map { it to keys.maxOf { k -> overlap(it, k) } }.filter { it.second >= MATCH }.maxByOrNull { it.second }?.first
            ?: return Pair(skill, pending)
        val phrases = (skill.phrases + best).distinctBy { MiniMatch.norm(it) }.take(12)
        return Pair(skill.copy(phrases = phrases), pending.filter { it != best })
    }

    /** The bot ran steps itself and they succeeded: turn the latest remembered request into a skill. */
    fun onBotRan(pending: List<String>, steps: String, ok: Boolean): Pair<Skill?, List<String>> {
        if (!ok || pending.isEmpty() || !safe(steps)) return Pair(null, pending)
        if (Skill.check(steps) != null) return Pair(null, pending)
        val req = pending.last()
        val skill = Skill(req.take(60), listOf(req), steps.trim().take(2000))
        return Pair(skill, pending.dropLast(1))
    }
}
