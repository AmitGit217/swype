package com.draven.phonecontroller

import org.json.JSONObject

/**
 * The Freefall-style tool set Draven uses across the relay. Pure JVM, unit-testable.
 *
 * Request  {"id":"...","ts":<epoch ms>,"tool":"observe|run_task|task_status|stop_task|ping","args":{...}}
 * Response {"id":"...","ok":true,"result":{...}}  or  {"id":"...","ok":false,"error":"..."}
 */
object RemoteProtocol {
    val TOOLS = listOf("ping", "observe", "run_task", "task_status", "stop_task")
    const val MAX_AGE_MS = 5 * 60 * 1000L

    data class Request(val id: String, val ts: Long, val tool: String, val args: JSONObject)

    fun request(id: String, tool: String, args: JSONObject = JSONObject(), ts: Long = System.currentTimeMillis()) =
        JSONObject().put("id", id).put("ts", ts).put("tool", tool).put("args", args).toString()

    /** Parses and checks a decrypted request. Returns an error string instead when it must be refused. */
    fun parse(text: String, now: Long = System.currentTimeMillis()): Any {
        val j = try { JSONObject(text) } catch (e: Exception) { return "not json" }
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
