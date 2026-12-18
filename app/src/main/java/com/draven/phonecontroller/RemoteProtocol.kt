package com.draven.phonecontroller

import org.json.JSONObject

/**
 * The Freefall-style tool set Draven uses across the relay. Pure JVM, unit-testable.
 *
 * Tools: ping, observe, run_task, task_status, stop_task, act (direct tap/type/scroll/back/home/open),
 *        watch (start or renew the live session: the phone pushes screen changes), unwatch,
 *        set_wake_name (the bot's name, which the phone listens for if the user turned listening on).
 *        Mini agent: handoff (give it a job: now, later, repeating), teach / forget (skills it runs offline),
 *        mini (its status, jobs, and tasks it kept for the bot), cancel_job, claim (bot took the kept tasks).
 *        Any request may carry args.bot_name: the phone remembers it as the default wake name.
 * Request  {"id":"...","ts":<epoch ms>,"tool":"observe|run_task|task_status|stop_task|ping","args":{...}}
 * Response {"id":"...","ok":true,"result":{...}}  or  {"id":"...","ok":false,"error":"..."}
 */
object RemoteProtocol {
    val TOOLS = listOf("ping", "observe", "run_task", "task_status", "stop_task", "act", "watch", "unwatch", "set_wake_name",
        "handoff", "teach", "forget", "mini", "mini_profile", "cancel_job", "claim", "escalations", "say", "say_append")
    /** Tools that may wait for the user's Confirm; they run off the listener thread. */
    val SLOW_TOOLS = setOf("act", "run_task")
    /** Returned by [parse] for messages that are not commands at all (e.g. our own events echoed back). */
    const val NOT_A_REQUEST = "not a request"
    const val MAX_AGE_MS = 5 * 60 * 1000L

    data class Request(val id: String, val ts: Long, val tool: String, val args: JSONObject)

    fun request(id: String, tool: String, args: JSONObject = JSONObject(), ts: Long = System.currentTimeMillis()) =
        JSONObject().put("id", id).put("ts", ts).put("tool", tool).put("args", args).toString()

    /** Parses and checks a decrypted request. Returns an error string instead when it must be refused. */
    fun parse(text: String, now: Long = System.currentTimeMillis()): Any {
        val j = try { JSONObject(text) } catch (e: Exception) { return "not json" }
        if (j.has("type")) return NOT_A_REQUEST
        val id = j.optString("id", "")
        if (id.isBlank() || id.length > 64) return "missing id"
        val ts = j.optLong("ts", 0L)
        if (kotlin.math.abs(now - ts) > MAX_AGE_MS) return "stale or future command"
        val tool = j.optString("tool", "")
        if (tool !in TOOLS) return "unknown tool " + tool
        return Request(id, ts, tool, j.optJSONObject("args") ?: JSONObject())
    }

    fun ok(id: String, result: JSONObject) = JSONObject().put("id", id).put("ok", true).put("result", result).toString()
    fun error(id: String, msg: String) = JSONObject().put("id", id).put("ok", false).put("error", msg).toString()
}

/** Remembers recent command ids so a replayed message runs at most once. */
class ReplayGuard(private val max: Int = 500) {
    private val seen = LinkedHashSet<String>()
    @Synchronized fun firstTime(id: String): Boolean {
        if (!seen.add(id)) return false
        while (seen.size > max) seen.remove(seen.first())
        return true
    }
}
