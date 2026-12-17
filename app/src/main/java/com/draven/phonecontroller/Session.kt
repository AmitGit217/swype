package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM pieces of the live session (unit-tested off the phone).
 *
 * While Draven watches, the phone pushes events by itself instead of waiting to be asked:
 *   {"type":"event","seq":7,"ts":...,"kind":"screen","app":"com.whatsapp","mode":"delta","len":40,"changed":{"12":"..."},"typing":"..."}
 *   kinds: screen (full or delta), confirm (a Confirm / Cancel question is showing), answer (you tapped it),
 *          task (a task finished), log (step lines), wake (you said "Draven"), bye (watching ended).
 */
object ScreenDiff {
    /** Returns null when nothing changed, else a full or delta screen payload. */
    fun diff(prevApp: String?, prev: List<String>?, app: String, lines: List<String>): JSONObject? {
        if (prev != null && prevApp == app && prev == lines) return null
        val full = JSONObject().put("mode", "full").put("app", app).put("lines", JSONArray(lines))
        if (prev == null || prevApp != app) return full
        val changed = JSONObject()
        for (i in lines.indices) if (i >= prev.size || prev[i] != lines[i]) changed.put(i.toString(), lines[i])
        // A delta that rewrites most of the screen is no smaller than the full screen.
        if (changed.length() * 2 > lines.size + 2) return full
        return JSONObject().put("mode", "delta").put("app", app).put("len", lines.size).put("changed", changed)
    }

    /** Applies a payload from [diff] to the previous lines. Used by tests and mirrors tools/swype.py. */
    fun apply(prev: List<String>, payload: JSONObject): List<String> {
        if (payload.optString("mode") == "full") {
            val a = payload.getJSONArray("lines")
            return (0 until a.length()).map { a.getString(it) }
        }
        val len = payload.getInt("len")
        val out = ArrayList<String>(len)
        for (i in 0 until len) out.add(prev.getOrElse(i) { "" })
        val ch = payload.getJSONObject("changed")
        for (k in ch.keys()) out[k.toInt()] = ch.getString(k)
        return out
    }
}

/**
 * Paces pushed events. The free relay (ntfy.sh) allows about 250 messages a day per phone, so over the relay
 * events are spaced out and capped per day. Over the direct link (no message limit) they flow almost live.
 */
class EventThrottle(var minIntervalMs: Long, var dailyCap: Int) {
    private var lastSent = Long.MIN_VALUE / 2
    private var day = -1L
    var sentToday = 0
        private set

    /** Milliseconds to wait before the next event may go out, or null when today's budget is used up. */
    fun delayFor(now: Long): Long? {
        roll(now)
        if (sentToday >= dailyCap) return null
        return (lastSent + minIntervalMs - now).coerceAtLeast(0)
    }

    fun sent(now: Long) { roll(now); lastSent = now; sentToday++ }

    private fun roll(now: Long) {
        val d = now / 86_400_000L
        if (d != day) { day = d; sentToday = 0 }
    }
}

/** One direct action from Draven, checked before anything touches the phone. */
data class ActSpec(
    val action: String, val index: Int? = null, val label: String? = null, val text: String? = null,
    val x: Float? = null, val y: Float? = null, val app: String? = null, val down: Boolean = true,
    val ms: Long = 0, val submit: Boolean = false,
) {
    companion object {
        val ACTIONS = listOf("tap", "type", "scroll", "back", "home", "open", "wait", "enter", "long_press")

        /** Parses {"action":"tap","index":3} etc. Returns an error string when it must be refused. */
        fun parse(j: JSONObject): Any {
            val a = j.optString("action", "").trim().lowercase()
            if (a !in ACTIONS) return "unknown action '" + a + "'"
            val index = if (j.has("index")) j.optInt("index", -1).takeIf { it >= 0 } ?: return "bad index" else null
            val label = j.optString("label", "").trim().ifBlank { null }
            val x = if (j.has("x")) j.optDouble("x").toFloat() else null
            val y = if (j.has("y")) j.optDouble("y").toFloat() else null
            val spec = ActSpec(
                action = a, index = index, label = label,
                text = if (j.has("text")) j.optString("text") else null,
                x = x, y = y, app = j.optString("app", "").trim().ifBlank { null },
                down = j.optString("direction", "down").lowercase() != "up",
                ms = j.optLong("ms", 800L).coerceIn(0L, 10_000L), submit = j.optBoolean("submit", false),
            )
            return when (a) {
                "tap", "long_press" -> if (index == null && label == null && (x == null || y == null)) "tap needs index, label or x+y" else spec
                "type" -> if (spec.text == null) "type needs text" else spec
                "open" -> if (spec.app == null) "open needs app" else spec
                else -> spec
            }
        }

        /** A batch is {"actions":[...]} (max 10) or a single action object. */
        fun parseBatch(args: JSONObject): Any {
            val arr = args.optJSONArray("actions") ?: return parse(args).let { if (it is ActSpec) listOf(it) else it }
            if (arr.length() == 0 || arr.length() > 10) return "actions must have 1 to 10 items"
            val out = ArrayList<ActSpec>()
            for (i in 0 until arr.length()) {
                val r = parse(arr.optJSONObject(i) ?: return "action " + i + " is not an object")
                if (r !is ActSpec) return "action " + i + ": " + r
                out.add(r)
            }
            return out
        }
    }
}

/**
 * Decides whether recognized speech is the wake name (the paired bot's name, e.g. "Draven").
 *
 * Two modes: when every word of the name is in the offline model's dictionary, the recognizer gets a tiny
 * grammar (the name, or [unk]) and we check its confidence. When the name is not in the dictionary, the
 * recognizer runs free-form and we compare a sound-alike key of what it heard with the name's key. The
 * second mode is less reliable; the app says so.
 */
object WakeMatcher {
    fun cleanName(raw: String): String =
        raw.lowercase().replace(Regex("[^\\p{L}' ]"), " ").trim().replace(Regex("\\s+"), " ").take(40)

    fun words(name: String) = cleanName(name).split(' ').filter { it.isNotBlank() }

    /** Vosk grammar for an in-dictionary name. */
    fun grammar(name: String): String {
        val n = cleanName(name)
        return org.json.JSONArray(listOf(n, "hey " + n, "ok " + n, "[unk]")).toString()
    }

    fun isWake(resultJson: String, name: String, minConf: Double = 0.6): Boolean {
        val target = words(name)
        if (target.isEmpty()) return false
        val j = try { JSONObject(resultJson) } catch (_: Exception) { return false }
        val ws = j.optJSONArray("result")
        if (ws != null && ws.length() > 0) {
            val heard = (0 until ws.length()).mapNotNull { ws.optJSONObject(it) }
            for (start in heard.indices) {
                if (start + target.size > heard.size) break
                val run = heard.subList(start, start + target.size)
                if (run.map { it.optString("word") } == target && run.all { it.optDouble("conf", 0.0) >= minConf }) return true
            }
            return false
        }
        val text = words(j.optString("text", ""))
        return text.windowed(target.size).any { it == target }
    }

    /** Free-form mode: does any run of heard words sound like the name? */
    fun soundsLike(text: String, name: String): Boolean {
        val target = key(words(name).joinToString(""))
        if (target.length < 2) return false
        val heard = words(text)
        for (n in 1..3) for (w in heard.windowed(n)) {
            val k = key(w.joinToString(""))
            if (k == target || (target.length >= 4 && distance(k, target) <= 1)) return true
        }
        return false
    }

    /** A small sound-alike key: first letter kept, similar consonants merged, vowels dropped. */
    fun key(word: String): String {
        val w = word.lowercase().filter { it.isLetter() }
            .replace("ph", "f").replace("ck", "k").replace("sh", "s").replace("th", "t")
        if (w.isEmpty()) return ""
        val map = mapOf('b' to 'p', 'v' to 'f', 'w' to 'f', 'c' to 'k', 'q' to 'k', 'g' to 'k', 'z' to 's', 'x' to 's', 'd' to 't', 'j' to 'y')
        val sb = StringBuilder()
        sb.append(map[w[0]] ?: w[0])
        for (ch in w.drop(1)) {
            if (ch in "aeiouyh") continue
            val m = map[ch] ?: ch
            if (sb.last() != m) sb.append(m)
        }
        return sb.toString()
    }

    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }
}

/**
 * Zero-typing pairing. The bot sends the user a one-time link in their private chat:
 *   swype://pair?t=<32 hex one-time token>&b=<bot name>&r=<relay url, optional>
 * Tapping it opens Swype, which runs [PairBootstrap]: the phone and the bot do an ECDH key exchange over the
 * relay, authenticated by the token, and both derive the real pair code from it. The pair code itself never
 * appears in the chat, and the token is spent after one use (the bot stops listening for it after 10 min).
 * Legacy links with c=<pair code> still work (manual fallback).
 */
object PairLink {
    data class Pair(val token: String, val code: String, val bot: String, val relay: String)

    fun find(text: String?): Pair? {
        if (text.isNullOrBlank()) return null
        val m = Regex("swype://pair\\?([^\\s]+)").find(text) ?: return null
        val q = HashMap<String, String>()
        for (kv in m.groupValues[1].split('&')) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            q[kv.substring(0, i)] = try { java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8") } catch (_: Exception) { "" }
        }
        val hex32 = Regex("[0-9a-f]{32}")
        val token = q["t"]?.lowercase()?.takeIf { it.matches(hex32) } ?: ""
        val code = q["c"]?.lowercase()?.takeIf { it.matches(hex32) } ?: ""
        if (token.isEmpty() && code.isEmpty()) return null
        val relay = q["r"]?.trim()?.trimEnd('/') ?: ""
        if (relay.isNotEmpty() && !relay.startsWith("https://") && !relay.startsWith("http://")) return null
        return Pair(token, code, WakeMatcher.cleanName(q["b"] ?: ""), relay)
    }
}

/** The key exchange behind a one-time pair link. Pure JVM; mirrors tools/swype.py. */
object PairBootstrap {
    fun topic(token: String) = "swype-pair-" + RelayCrypto.hexSha("swype-pair:" + token).take(32)

    fun newKeys(): java.security.KeyPair =
        java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun pubB64(k: java.security.KeyPair): String = java.util.Base64.getEncoder().encodeToString(k.public.encoded)

    /** Pair code both sides derive from the ECDH secret and the token. */
    fun deriveCode(mine: java.security.KeyPair, theirPubB64: String, token: String): String {
        val pub = java.security.KeyFactory.getInstance("EC")
            .generatePublic(java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(theirPubB64)))
        val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
        ka.init(mine.private)
        ka.doPhase(pub, true)
        val shared = ka.generateSecret()
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("swype-pair-code:".toByteArray()); md.update(shared); md.update(token.toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * Phone side: announces its public key on the token's topic and waits for the bot's. Returns the pair
     * code and the bot's name, or null on timeout. Blocking; call it off the main thread.
     */
    fun run(relay: String, token: String, timeoutMs: Long = 60_000): Pair<String, String>? {
        val base = relay.trim().trimEnd('/')
        val keys = newKeys()
        val since = (System.currentTimeMillis() / 1000 - 5).toString()
        val hello = org.json.JSONObject().put("type", "pair_hello").put("pub", pubB64(keys)).put("ts", System.currentTimeMillis())
        val c = java.net.URL(base + "/" + topic(token)).openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "Swype")
        c.outputStream.use { it.write(RelayCrypto.seal(token, hello.toString()).toByteArray()) }
        if (c.responseCode >= 400) return null
        c.inputStream.use { it.readBytes() }
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val s = java.net.URL(base + "/" + topic(token) + "/json?since=" + since).openConnection() as java.net.HttpURLConnection
            s.connectTimeout = 15000; s.readTimeout = 20000
            s.setRequestProperty("User-Agent", "Swype")
            try {
                s.inputStream.bufferedReader().use { r ->
                    while (System.currentTimeMillis() < end) {
                        val line = r.readLine() ?: break
                        val ev = try { org.json.JSONObject(line) } catch (_: Exception) { continue }
                        if (ev.optString("event") != "message") continue
                        val plain = RelayCrypto.open(token, ev.optString("message")) ?: continue
                        val j = try { org.json.JSONObject(plain) } catch (_: Exception) { continue }
                        if (j.optString("type") != "pair_ok" || j.optString("to") != pubB64(keys)) continue
                        return Pair(deriveCode(keys, j.getString("pub"), token), WakeMatcher.cleanName(j.optString("bot", "")))
                    }
                }
            } catch (_: java.net.SocketTimeoutException) { } finally { s.disconnect() }
        }
        return null
    }

    /** One-time link the phone shares with its agent (only for a phone no agent has paired yet). */
    fun hostLink(token: String, relay: String): String =
        "swype://pair?t=" + token + "&from=phone" + (if (relay.trimEnd('/') != Prefs.DEFAULT_RELAY) "&r=" + java.net.URLEncoder.encode(relay.trimEnd('/'), "UTF-8") else "")

    /**
     * Phone as host: waits for the agent's key on the token's topic (the agent joined from the shared link),
     * answers with its own, and derives the same pair code. The code itself is never sent or shown.
     * Returns the code and the agent's name, or null on timeout. Blocking; call it off the main thread.
     */
    fun host(relay: String, token: String, sinceSec: Long, timeoutMs: Long = 30 * 60_000L, stop: () -> Boolean = { false }): Pair<String, String>? {
        val base = relay.trim().trimEnd('/')
        val keys = newKeys()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end && !stop()) {
            val s = java.net.URL(base + "/" + topic(token) + "/json?since=" + sinceSec).openConnection() as java.net.HttpURLConnection
            s.connectTimeout = 15000; s.readTimeout = 30000
            s.setRequestProperty("User-Agent", "Swype")
            try {
                s.inputStream.bufferedReader().use { r ->
                    while (System.currentTimeMillis() < end && !stop()) {
                        val line = r.readLine() ?: break
                        val ev = try { org.json.JSONObject(line) } catch (_: Exception) { continue }
                        if (ev.optString("event") != "message") continue
                        val plain = RelayCrypto.open(token, ev.optString("message")) ?: continue
                        val j = try { org.json.JSONObject(plain) } catch (_: Exception) { continue }
                        if (j.optString("type") != "pair_hello" || !j.has("pub")) continue
                        val code = deriveCode(keys, j.getString("pub"), token)
                        val ok = org.json.JSONObject().put("type", "pair_ok").put("pub", pubB64(keys)).put("to", j.getString("pub")).put("phone", true)
                        val c = java.net.URL(base + "/" + topic(token)).openConnection() as java.net.HttpURLConnection
                        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 15000
                        c.setRequestProperty("User-Agent", "Swype")
                        c.outputStream.use { it.write(RelayCrypto.seal(token, ok.toString()).toByteArray()) }
                        if (c.responseCode >= 400) return null
                        c.inputStream.use { it.readBytes() }
                        return Pair(code, WakeMatcher.cleanName(j.optString("bot", "")))
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (_: java.io.IOException) { try { Thread.sleep(3000) } catch (_: InterruptedException) { return null } } finally { s.disconnect() }
        }
        return null
    }
}
