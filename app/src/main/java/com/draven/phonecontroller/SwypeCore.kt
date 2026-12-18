package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Bridge to the Rust native core (rust/swype-core -> libswype_core.so, arm64-v8a, 16 KB aligned).
 *
 * Safety rule: every call falls back cleanly to pure Kotlin when the native library is unavailable
 * (e.g. JVM unit tests or non-arm64) or throws, so a failed load can never crash Swype.
 */
object SwypeCore {
    @Volatile private var loaded: Boolean? = null

    val available: Boolean
        get() {
            loaded?.let { return it }
            val ok = try {
                System.loadLibrary("swype_core")
                true
            } catch (_: Throwable) {
                false
            }
            loaded = ok
            return ok
        }

    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeParseAction(input: String): String
    @JvmStatic external fun nativeValidatePlan(input: String, screenLen: Int): String
    @JvmStatic external fun nativePruneScreen(input: String): String
    @JvmStatic external fun nativeParseVersion(input: String): String
    @JvmStatic external fun nativeNewestRelease(listJson: String, current: String): String
    @JvmStatic external fun nativeSha256Hex(input: String): String

    inline fun <T> call(fallback: () -> T, native: () -> T): T =
        if (!available) fallback() else try { native() } catch (_: Throwable) { fallback() }

    data class PlanCheck(
        val ok: Boolean,
        val steps: List<AgentAction>,
        val errors: List<String>
    )

    data class PrunedScreen(
        val text: String,
        val indexMap: List<Int>,
        val inputCount: Int,
        val keptCount: Int
    )

    fun version(): String = call({ "kotlin-fallback" }) { nativeVersion() }

    fun parseAction(raw: String): AgentAction = call(
        fallback = { AgentProtocol.parseKotlin(raw) },
        native = { decodeActionJson(nativeParseAction(raw)) ?: AgentProtocol.parseKotlin(raw) }
    )

    fun validatePlan(raw: String, screenLen: Int = -1): PlanCheck = call(
        fallback = { validatePlanKotlin(raw, screenLen) },
        native = { decodePlanCheckJson(nativeValidatePlan(raw, screenLen)) ?: validatePlanKotlin(raw, screenLen) }
    )

    fun pruneScreen(inputJson: String): PrunedScreen? = call(
        fallback = { null },
        native = { decodePrunedScreenJson(nativePruneScreen(inputJson)) }
    )


    /** Pure-JVM snapshot of a UiElement for Rust [pruneScreen] and its Kotlin fallback. */
    data class PruneNode(
        val text: String,
        val desc: String,
        val hint: String,
        val id: String,
        val cls: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val password: Boolean,
        val bounds: IntArray? = null,
    )

    fun buildPruneInputJson(
        nodes: List<PruneNode>,
        task: String = "",
        limit: Int = 150,
        screenW: Int = 0,
        screenH: Int = 0,
    ): String {
        val arr = JSONArray()
        for (n in nodes) {
            val o = JSONObject()
                .put("text", n.text)
                .put("desc", n.desc)
                .put("hint", n.hint)
                .put("id", n.id)
                .put("cls", n.cls)
                .put("clickable", n.clickable)
                .put("editable", n.editable)
                .put("scrollable", n.scrollable)
                .put("password", n.password)
                .put("visible", true)
            if (n.bounds != null && n.bounds.size == 4) {
                o.put("bounds", JSONArray().put(n.bounds[0]).put(n.bounds[1]).put(n.bounds[2]).put(n.bounds[3]))
            }
            arr.put(o)
        }
        val root = JSONObject()
            .put("elements", arr)
            .put("task", task)
            .put("limit", limit.coerceAtLeast(1))
        if (screenW > 0 && screenH > 0) {
            root.put("screen", JSONArray().put(screenW).put(screenH))
        }
        return root.toString()
    }

    /**
     * Task-aware screen pruning: runs in Rust (libswype_core.so) on arm64-v8a with a
     * parity Kotlin fallback on JVM/non-arm64 so prompt tokens focus on relevant controls.
     */
    fun pruneNodes(
        nodes: List<PruneNode>,
        task: String = "",
        limit: Int = 150,
        screenW: Int = 0,
        screenH: Int = 0,
    ): PrunedScreen? {
        if (nodes.isEmpty()) return PrunedScreen("", emptyList(), 0, 0)
        val inputJson = buildPruneInputJson(nodes, task, limit, screenW, screenH)
        return pruneScreen(inputJson) ?: pruneNodesKotlin(nodes, task, limit, screenW, screenH)
    }

    /** Maps a pruned prompt index back to the original UiElement index, or null if out of bounds. */
    fun resolvePrunedIndex(indexMap: List<Int>, promptIndex: Int): Int? =
        if (promptIndex in indexMap.indices) indexMap[promptIndex] else null

    internal fun pruneNodesKotlin(
        nodes: List<PruneNode>,
        task: String = "",
        limit: Int = 150,
        screenW: Int = 0,
        screenH: Int = 0,
    ): PrunedScreen {
        val cap = limit.coerceAtLeast(1)
        val taskTokens = task.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .map { it.lowercase() }
            .toSet()

        data class Candidate(
            val orig: Int,
            val kind: String,
            val label: String,
            val hint: String,
            val editable: Boolean,
            val scrollable: Boolean,
            val score: Int,
        )

        val seen = HashSet<String>()
        val candidates = ArrayList<Candidate>(nodes.size)
        nodes.forEachIndexed { idx, n ->
            if (n.bounds != null && n.bounds.size == 4) {
                val l = n.bounds[0]; val t = n.bounds[1]; val r = n.bounds[2]; val b = n.bounds[3]
                if (r <= l || b <= t) return@forEachIndexed
                if (screenW > 0 && screenH > 0 && (r <= 0 || b <= 0 || l >= screenW || t >= screenH)) {
                    return@forEachIndexed
                }
            }
            val rawLabel = when {
                n.password -> "(password field)"
                n.text.isNotBlank() -> n.text.trim()
                n.desc.isNotBlank() -> n.desc.trim()
                n.hint.isNotBlank() -> n.hint.trim()
                else -> n.id.substringAfterLast('/').trim()
            }
            if (rawLabel.isBlank() && !n.editable && !n.scrollable) return@forEachIndexed
            val kind = when {
                n.editable -> "field"
                n.cls.endsWith("Button") || n.cls.endsWith("ImageButton") -> "button"
                n.cls.endsWith("CheckBox") || n.cls.endsWith("Switch") -> "toggle"
                n.clickable -> "clickable"
                n.scrollable -> "list"
                else -> "text"
            }
            val dedupKey = kind + "|" + rawLabel.lowercase()
            if (!seen.add(dedupKey)) return@forEachIndexed

            var score = 0
            if (n.editable) score += 60
            if (n.clickable) score += 45
            if (n.scrollable) score += 15
            if (rawLabel.isNotBlank()) score += 10
            if (taskTokens.isNotEmpty()) {
                val hay = (rawLabel + " " + n.hint + " " + n.id).lowercase()
                for (tok in taskTokens) {
                    if (hay.contains(tok)) score += 100
                }
            }
            candidates.add(Candidate(idx, kind, rawLabel.take(80), n.hint.trim().take(40), n.editable, n.scrollable, score))
        }

        val kept = if (candidates.size <= cap) candidates
        else candidates.sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.orig })
            .take(cap)
            .sortedBy { it.orig }

        val sb = StringBuilder()
        val indexMap = ArrayList<Int>(kept.size)
        kept.forEachIndexed { promptIdx, c ->
            indexMap.add(c.orig)
            sb.append('[').append(promptIdx).append("] ").append(c.kind)
                .append(" \"").append(c.label).append('"')
            if (c.editable && c.hint.isNotBlank() && c.hint != c.label) {
                sb.append(" hint=\"").append(c.hint).append('"')
            }
            if (c.scrollable) sb.append(" scrollable")
            sb.append('\n')
        }
        return PrunedScreen(sb.toString(), indexMap, nodes.size, kept.size)
    }

    fun parseVersion(raw: String?): UpdateChecker.Version? {
        if (raw == null) return null
        return call(
            fallback = { UpdateChecker.parseVersionKotlin(raw) },
            native = { decodeVersionJson(nativeParseVersion(raw)) }
        )
    }

    fun newestRelease(listJson: String, current: String = "0.0.0"): UpdateChecker.Release? = call(
        fallback = { UpdateChecker.newestInListKotlin(listJson) },
        native = { decodeReleaseJson(nativeNewestRelease(listJson, current)) }
    )

    fun sha256Hex(input: String): String = call(
        fallback = { sha256HexKotlin(input) },
        native = { nativeSha256Hex(input) }
    )

    // ---------------- JSON decoders for Rust FFI output ----------------

    internal fun decodeActionObject(o: JSONObject): AgentAction? {
        val action = o.optString("action", "").lowercase()
        val index: Int? = if (o.has("index") && !o.isNull("index")) o.optInt("index", -1).takeIf { it >= 0 } else null
        return when (action) {
            "tap" -> AgentAction.Tap(index, if (o.has("label") && !o.isNull("label")) o.optString("label") else null)
            "type" -> AgentAction.Type(index, o.optString("text", ""))
            "scroll" -> AgentAction.Scroll(down = o.optString("direction", "down").lowercase() != "up")
            "back" -> AgentAction.Back
            "home" -> AgentAction.Home
            "open" -> AgentAction.Open(o.optString("app", ""))
            "wait" -> AgentAction.Wait(o.optInt("seconds", 2).coerceIn(1, 30))
            "done" -> AgentAction.Done(o.optString("answer", ""))
            "invalid" -> AgentAction.Invalid(o.optString("reason", "invalid"))
            else -> null
        }
    }

    internal fun decodeActionJson(json: String): AgentAction? = try {
        decodeActionObject(JSONObject(json))
    } catch (_: Exception) {
        null
    }

    internal fun decodePlanCheckJson(json: String): PlanCheck? {
        return try {
        val o = JSONObject(json)
        if (!o.has("ok")) return null
        val ok = o.optBoolean("ok", false)
        val stepsArr = o.optJSONArray("steps") ?: JSONArray()
        val steps = mutableListOf<AgentAction>()
        for (i in 0 until stepsArr.length()) {
            val item = stepsArr.optJSONObject(i) ?: continue
            decodeActionObject(item)?.let(steps::add)
        }
        val errArr = o.optJSONArray("errors") ?: JSONArray()
        val errors = (0 until errArr.length()).map { errArr.optString(it) }
            PlanCheck(ok = ok, steps = steps, errors = errors)
        } catch (_: Exception) {
            null
        }
    }

    internal fun decodePrunedScreenJson(json: String): PrunedScreen? {
        return try {
        val o = JSONObject(json)
        if (o.has("error") || !o.has("text")) return null
        val mapArr = o.optJSONArray("map") ?: JSONArray()
        val map = (0 until mapArr.length()).map { mapArr.optInt(it) }
        val stats = o.optJSONObject("stats")
        PrunedScreen(
            text = o.optString("text", ""),
            indexMap = map,
            inputCount = stats?.optInt("input", map.size) ?: map.size,
            keptCount = stats?.optInt("kept", map.size) ?: map.size
        )
        } catch (_: Exception) {
            null
        }
    }

    internal fun decodeVersionJson(json: String): UpdateChecker.Version? {
        val trimmed = json.trim()
        if (trimmed == "null" || trimmed.isEmpty()) return null
        return try {
            val o = JSONObject(trimmed)
            UpdateChecker.parseVersionKotlin(o.optString("version", ""))
        } catch (_: Exception) {
            null
        }
    }

    internal fun decodeReleaseJson(json: String): UpdateChecker.Release? {
        val trimmed = json.trim()
        if (trimmed == "null" || trimmed.isEmpty()) return null
        return try {
            val o = JSONObject(trimmed)
            val v = UpdateChecker.parseVersionKotlin(o.optString("version", "")) ?: return null
            val url = o.optString("apkUrl", "")
            if (!url.startsWith("https://")) return null
            UpdateChecker.Release(v, url, o.optString("apkName", ""), o.optLong("size", -1L))
        } catch (_: Exception) {
            null
        }
    }

    // ---------------- Pure Kotlin fallbacks ----------------

    internal fun sha256HexKotlin(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private val allowedKeysByAction = mapOf(
        "tap" to setOf("action", "index", "label"),
        "type" to setOf("action", "index", "text"),
        "scroll" to setOf("action", "direction"),
        "open" to setOf("action", "app"),
        "wait" to setOf("action", "seconds"),
        "done" to setOf("action", "answer"),
        "back" to setOf("action"),
        "home" to setOf("action")
    )

    internal fun validatePlanKotlin(raw: String, screenLen: Int = -1): PlanCheck {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return PlanCheck(false, emptyList(), listOf("empty input"))
        val rawSteps = mutableListOf<JSONObject>()
        try {
            when {
                trimmed.startsWith("{") -> {
                    val o = JSONObject(trimmed)
                    if (o.has("steps")) {
                        val arr = o.optJSONArray("steps")
                            ?: return PlanCheck(false, emptyList(), listOf("steps must be an array"))
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i)
                                ?: return PlanCheck(false, emptyList(), listOf("step $i must be an object"))
                            rawSteps.add(item)
                        }
                    } else {
                        rawSteps.add(o)
                    }
                }
                trimmed.startsWith("[") -> {
                    val arr = JSONArray(trimmed)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i)
                            ?: return PlanCheck(false, emptyList(), listOf("step $i must be an object"))
                        rawSteps.add(item)
                    }
                }
                else -> return PlanCheck(false, emptyList(), listOf("exact JSON object or array required"))
            }
        } catch (_: Exception) {
            return PlanCheck(false, emptyList(), listOf("invalid JSON"))
        }

        if (rawSteps.isEmpty()) return PlanCheck(false, emptyList(), listOf("empty plan"))
        if (rawSteps.size > AgentProtocol.MAX_STEPS) {
            return PlanCheck(false, emptyList(), listOf("too many steps (${rawSteps.size} > ${AgentProtocol.MAX_STEPS})"))
        }

        val steps = mutableListOf<AgentAction>()
        val errors = mutableListOf<String>()
        rawSteps.forEachIndexed { idx, o ->
            val act = o.optString("action", "").trim().lowercase()
            val allowed = allowedKeysByAction[act]
            if (allowed == null) {
                errors.add("step $idx: unknown action '$act'")
                return@forEachIndexed
            }
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k !in allowed) errors.add("step $idx: unknown field '$k'")
            }
            if (o.has("index") && !o.isNull("index")) {
                val v = o.opt("index")
                if (v !is Int && v !is Long) {
                    errors.add("step $idx: index must be an integer")
                } else {
                    val n = (v as Number).toInt()
                    if (n < 0 || (screenLen >= 0 && n >= screenLen)) {
                        errors.add("step $idx: index $n out of bounds")
                    }
                }
            }
            val parsed = AgentProtocol.parseKotlin(o.toString())
            if (parsed is AgentAction.Invalid) {
                errors.add("step $idx: ${parsed.reason}")
            } else {
                steps.add(parsed)
                if (parsed is AgentAction.Done && idx != rawSteps.lastIndex) {
                    errors.add("step $idx: done must be last")
                }
            }
        }
        return PlanCheck(ok = errors.isEmpty(), steps = if (errors.isEmpty()) steps else emptyList(), errors = errors)
    }
}
