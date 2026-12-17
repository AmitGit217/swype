package com.draven.phonecontroller

/**
 * Clear phone requests the plain planner misses, on the phone only (no model, no network):
 * - web searches, also mixed English/Spanish and with speech mistakes:
 *   "Can you Search en Google Chrome baud penguince" -> search "baud penguince"
 * - polite or mixed commands: "can you open chrome", "puedes go back", "abre el WhatsApp por favor"
 * - short follow-ups after a command: "and WhatsApp", "y ahora YouTube", "search again for cats".
 */
object PhoneCommands {
    data class Search(val query: String, val chrome: Boolean)
    /** A follow-up resolved against the previous command. */
    data class Follow(val kind: String, val text: String)

    private fun strip(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    /** Words with their normalized form, keeping the original spelling for the query. */
    private class Tok(val raw: String, val norm: String)
    private fun tokens(text: String): List<Tok> =
        text.replace(Regex("[¿?¡!.,;:\"“”]"), " ").trim().split(Regex("\\s+"))
            .filter { it.isNotBlank() }.map { Tok(it, strip(it).replace(Regex("[^a-z0-9']"), "")) }
            .filter { it.norm.isNotEmpty() }

    private fun lev(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    private val SEARCH_WORDS = setOf("search", "searches", "serch", "seach", "sreach", "serach", "searched", "busqueda")
    private fun isSearchVerb(w: String): Boolean {
        if (w in SEARCH_WORDS) return true
        if (w.length >= 5 && w.startsWith("se") && lev(w, "search") <= 1) return true
        return w in setOf("busca", "buscame", "buscar", "busque", "busques", "buscalo", "buscala", "googlea", "googlear")
    }

    private val LEAD = setOf("can", "could", "would", "will", "you", "please", "hey", "ok", "okay", "mini", "hi", "hello",
        "i", "want", "need", "to", "puedes", "podrias", "puede", "quiero", "que", "por", "favor", "oye", "me", "ahora",
        "now", "so", "and", "y", "um", "uh", "vale", "draven", "just")
    /** Words between the search verb and the query: engine, browser, connectors, and "home" as misheard "Chrome". */
    private val GAP = setOf("en", "in", "on", "at", "for", "the", "el", "la", "por", "de", "about", "sobre", "a", "google",
        "gogle", "gugle", "googel", "guguel", "chrome", "crome", "crom", "krom", "home", "browser", "navegador", "web",
        "internet", "algo", "something", "me", "up")
    private val QUERY_LEAD = setOf("about", "for", "sobre", "de", "por", "acerca")

    /** A web search request, or null. The query is what was heard after the engine words, garbled or not. */
    fun search(text: String): Search? {
        val t = tokens(text)
        if (t.isEmpty()) return null
        val n = t.map { it.norm }
        // "look up X on google", "find X on google": only a search when Google/Chrome is named.
        val lookUp = Regex("^(look|find|busca)\\s+up?\\b").containsMatchIn(n.joinToString(" "))
        var verb = n.indexOfFirst { isSearchVerb(it) }
        if (verb < 0 && lookUp) verb = n.indexOfFirst { it == "look" || it == "find" }
        if (verb < 0) {
            // "google penguins", "googlea pingüinos"
            val g = n.indexOfFirst { it in setOf("google", "googlea") }
            if (g >= 0 && g <= 3 && n.take(g).all { it in LEAD } && g < n.size - 1 && n[g + 1] !in setOf("maps", "home", "play", "photos", "drive", "translate", "lens"))
                return Search(t.drop(g + 1).dropWhile { it.norm in QUERY_LEAD }.joinToString(" ") { it.raw }, false)
            return null
        }
        if (n.take(verb).any { it !in LEAD }) return null
        // "search" used as a noun in talk ("the search was long") is not a command; verb must be near the start.
        val rest = t.drop(verb + 1)
        val chrome = rest.any { it.norm in setOf("chrome", "crome", "crom") }
        val engineNamed = rest.any { it.norm in setOf("google", "gogle", "gugle", "chrome", "crome", "browser", "navegador", "web", "internet") }
        if (lookUp && !isSearchVerb(n[verb]) && !engineNamed) return null
        var i = 0
        var skippedEngine = false
        while (i < rest.size && rest[i].norm in GAP) {
            // "home" only counts as the engine when it follows Google ("Google home" = "Google Chrome" misheard).
            if (rest[i].norm == "home" && !(i > 0 && rest[i - 1].norm.startsWith("goog"))) break
            if (rest[i].norm !in setOf("about", "for", "sobre", "de", "por", "a", "algo", "something")) skippedEngine = true
            i++
        }
        // Bare "search" with nothing after it is not a request to search.
        if (i >= rest.size && !skippedEngine && !engineNamed) return null
        var q = rest.drop(i)
        while (q.isNotEmpty() && q.last().norm in setOf("please", "por", "favor")) q = q.dropLast(1)
        return Search(q.joinToString(" ") { it.raw }, chrome)
    }

    private val POLITE_PREFIX = Regex(
        "^(?:(?:can|could|would|will)\\s+(?:you|u)\\s+|please\\s+|i\\s+(?:want|need)\\s+you\\s+to\\s+|" +
            "(?:me\\s+)?(?:puedes|podr[ií]as|puede)\\s+|quiero\\s+que\\s+|oye\\s+|hey\\s+|ok(?:ay)?\\s+)+(?=\\S)",
        RegexOption.IGNORE_CASE)
    private val POLITE_SUFFIX = Regex("\\s+(?:please|por\\s+favor|pls|now|ahora)[.!]?$", RegexOption.IGNORE_CASE)

    /** Drops polite lead-ins and tails: "Can you open Chrome please" -> "open Chrome". */
    fun stripPolite(text: String): String {
        var s = text.trim().trimEnd('.', '!', '?')
        var prev: String
        do { prev = s; s = POLITE_PREFIX.replace(s, "").trim(); s = POLITE_SUFFIX.replace(s, "").trim() } while (s != prev)
        return s.ifBlank { text.trim() }
    }

    private val esOpen = Regex("^(?:[aá]bre(?:me)?|abrir)\\s+(?:el\\s+|la\\s+|the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)

    /** The plain steps for a polite or mixed command, or null when it isn't a clear phone command. */
    fun command(text: String): List<Step>? {
        val s = stripPolite(text)
        val steps = Planner.split(s).map { Planner.parseOne(it) }
        if (steps.isNotEmpty() && steps.none { it is Step.NeedsModel }) return steps
        esOpen.find(s)?.let { return listOf(Step.Open(it.groupValues[1])) }
        val n = strip(s)
        return when (n) {
            "vuelve atras", "regresa", "ve atras", "go backwards" -> listOf(Step.Back)
            "ve a inicio", "ve al inicio", "go to the home screen", "take me home" -> listOf(Step.Home)
            "baja", "baja un poco", "scroll para abajo", "desliza hacia abajo" -> listOf(Step.Scroll(true))
            "sube", "sube un poco", "desliza hacia arriba" -> listOf(Step.Scroll(false))
            "lee la pantalla", "que hay en la pantalla", "what's on my screen", "whats on my screen" -> listOf(Step.ReadScreen)
            else -> null
        }
    }

    private val FOLLOW_LEAD = setOf("and", "y", "now", "ahora", "then", "luego", "also", "tambien", "next", "despues")

    /**
     * Short follow-up to the previous command. lastKind is "search" or "open"; lastTarget is the last search query
     * or opened app. Returns a new search query or app to open.
     */
    fun followUp(text: String, lastKind: String, lastTarget: String): Follow? {
        if (lastKind.isEmpty()) return null
        val t = tokens(text)
        if (t.isEmpty() || t.size > 6) return null
        val n = t.map { it.norm }
        if (n.joinToString(" ") in setOf("again", "otra vez", "do it again", "hazlo otra vez", "repeat", "search again", "busca otra vez", "one more time")) {
            return if (lastTarget.isBlank()) null else Follow(lastKind, lastTarget)
        }
        if (n.any { it in setOf("again", "vez") } && lastTarget.isNotBlank() && n.none { it in setOf("you", "tu") }) {
            val extra = t.filter { it.norm !in FOLLOW_LEAD && it.norm !in setOf("again", "otra", "vez", "search", "busca", "do", "it", "hazlo", "please") }
                .dropWhile { it.norm in QUERY_LEAD }
            if (extra.isEmpty()) return Follow(lastKind, lastTarget)
            if (lastKind == "search") return Follow("search", extra.joinToString(" ") { it.raw })
        }
        search(text)?.let { if (it.query.isNotBlank() && lastKind == "search") return Follow("search", it.query) }
        val led = n[0] in FOLLOW_LEAD
        if (!led) return null
        var rest = t.drop(1)
        while (rest.isNotEmpty() && rest[0].norm in FOLLOW_LEAD) rest = rest.drop(1)
        if (rest.isEmpty()) return null
        // "and open WhatsApp" / "y abre WhatsApp"
        command(rest.joinToString(" ") { it.raw })?.let { st ->
            val o = st.singleOrNull()
            if (o is Step.Open) return Follow("open", o.app)
            return null
        }
        search(rest.joinToString(" ") { it.raw })?.let { if (it.query.isNotBlank()) return Follow("search", it.query) }
        val words = rest.dropWhile { it.norm in QUERY_LEAD || it.norm in setOf("open", "abre") }
        if (words.isEmpty() || words.size > 4) return null
        if (words.any { it.norm in setOf("you", "tu", "me", "what", "que", "how", "como", "why", "por") }) return null
        return Follow(if (lastKind == "open" && rest.none { it.norm in QUERY_LEAD }) "open" else "search", words.joinToString(" ") { it.raw })
    }
}
