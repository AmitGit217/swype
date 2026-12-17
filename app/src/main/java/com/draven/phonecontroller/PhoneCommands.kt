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
        // "search flamenco on Google" / "busca flamenco en Google Chrome": the engine named at the end is not part of the query.
        val engines = setOf("google", "gogle", "gugle", "chrome", "crome", "web", "internet", "browser", "navegador")
        if (q.size >= 2 && q.last().norm in engines) {
            var k = q.size - 1
            while (k > 0 && q[k - 1].norm in engines) k--
            if (k > 0 && q[k - 1].norm in setOf("on", "in", "en", "with", "con", "using", "the", "el")) {
                var j = k - 1
                while (j > 0 && q[j - 1].norm in setOf("on", "in", "en", "with", "con", "using", "the", "el")) j--
                if (j > 0) q = q.take(j)
            }
        }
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

    // ---------- natural phone commands (no model) ----------

    /** Known app names as people say them (and as the recognizer mishears them) -> the app's usual name. */
    private val APPS: Map<String, String> = linkedMapOf(
        "whatsapp" to "WhatsApp", "whats app" to "WhatsApp", "whatsap" to "WhatsApp", "wasap" to "WhatsApp", "guasap" to "WhatsApp",
        "watsap" to "WhatsApp", "whats" to "WhatsApp", "what's" to "WhatsApp", "wats app" to "WhatsApp", "wassap" to "WhatsApp", "what's app" to "WhatsApp", "whatsapp business" to "WhatsApp Business",
        "instagram" to "Instagram", "insta" to "Instagram", "instagrams" to "Instagram", "insta gram" to "Instagram",
        "youtube" to "YouTube", "you tube" to "YouTube", "yutub" to "YouTube", "youtub" to "YouTube", "youtube music" to "YouTube Music",
        "spotify" to "Spotify", "spoti" to "Spotify", "netflix" to "Netflix", "amazon" to "Amazon", "tiktok" to "TikTok", "tik tok" to "TikTok",
        "facebook" to "Facebook", "face" to "Facebook", "messenger" to "Messenger", "telegram" to "Telegram", "twitter" to "X",
        "pinterest" to "Pinterest", "reddit" to "Reddit", "linkedin" to "LinkedIn", "snapchat" to "Snapchat", "wikipedia" to "Wikipedia",
        "ebay" to "eBay", "gmail" to "Gmail", "chrome" to "Chrome", "google chrome" to "Chrome", "google" to "Google",
        "maps" to "Maps", "google maps" to "Maps", "mapas" to "Maps", "google mapas" to "Maps",
        "play store" to "Play Store", "playstore" to "Play Store", "google play" to "Play Store", "google play store" to "Play Store",
        "settings" to "Settings", "ajustes" to "Settings", "configuracion" to "Settings", "camera" to "Camera", "camara" to "Camera",
        "photos" to "Photos", "google photos" to "Photos", "fotos" to "Photos", "galeria" to "Gallery", "gallery" to "Gallery",
        "contacts" to "Contacts", "contactos" to "Contacts", "phone" to "Phone", "telefono" to "Phone", "messages" to "Messages",
        "mensajes" to "Messages", "calendar" to "Calendar", "calendario" to "Calendar", "clock" to "Clock", "reloj" to "Clock",
        "calculator" to "Calculator", "calculadora" to "Calculator", "uber" to "Uber", "airbnb" to "Airbnb", "booking" to "Booking",
        "wallapop" to "Wallapop", "shazam" to "Shazam", "twitch" to "Twitch", "discord" to "Discord", "threads" to "Threads",
    )
    /** Apps whose own search box is worth using ("search flamenco on YouTube"). Google / Chrome are web searches. */
    private val SEARCHABLE = setOf("YouTube", "YouTube Music", "Spotify", "Netflix", "Amazon", "TikTok", "Instagram", "Facebook", "X",
        "Pinterest", "Reddit", "Wikipedia", "eBay", "Maps", "Play Store", "WhatsApp", "Telegram", "Gmail", "Settings", "Contacts",
        "Photos", "Wallapop", "Twitch", "Discord", "Threads", "LinkedIn", "Messenger", "Booking", "Airbnb", "Shazam", "Messages")

    private fun normApp(s: String) = strip(s).replace(Regex("[^a-z0-9' ]"), " ").replace(Regex("\\s+"), " ").trim()
        .removePrefix("the ").removePrefix("el ").removePrefix("la ").removeSuffix(" app").removeSuffix(" application").trim()

    /** The usual name of a known app ("guasap" -> "WhatsApp", "mapas" -> "Maps"), else the name as said. */
    fun canonicalApp(name: String): String {
        val t = name.trim().trim('"', '“', '”', '\'').trimEnd('.', '!', '?', ',')
        return APPS[normApp(t)] ?: t
    }

    /** Spanish names are kept as said: the phone's own app label is in its language ("Ajustes", not "Settings"). */
    private val KEEP_AS_SAID = setOf("ajustes", "configuracion", "camara", "fotos", "galeria", "contactos", "telefono", "mensajes",
        "calendario", "reloj", "calculadora", "mapas", "google mapas", "face")

    /** Name to open: misheard spellings fixed ("whats app" -> "WhatsApp"), otherwise as said ("camera", "Ajustes"). */
    fun openName(name: String): String {
        val t = name.trim().trim('"', '“', '”', '\'').trimEnd('.', '!', '?', ',').trim()
        val n = normApp(t)
        if (n in KEEP_AS_SAID) return t.removePrefix("the ").removePrefix("el ").removePrefix("la ")
        val c = APPS[n] ?: return t
        return if (c.equals(t, ignoreCase = true)) t else c
    }

    /** App name for a search inside it: the usual name ("youtube" -> "YouTube"), Spanish labels as said. */
    fun searchApp(name: String): String = if (normApp(name) in KEEP_AS_SAID) openName(name) else canonicalApp(name)

    /** Is this a known app name (not just any words)? */
    fun isKnownApp(name: String): Boolean = APPS.containsKey(normApp(name))

    fun isBrowser(app: String): Boolean = normApp(app) in setOf("google", "chrome", "google chrome", "browser", "navegador", "web", "internet", "crome")

    private val SEARCH_VERB = "(?:search(?:\\s+for)?|look\\s+up|look\\s+for|find|busca(?:r|me)?|b[uú]scame|play|pon(?:me)?|reproduce|watch|mira|escucha|listen\\s+to)"
    private val PREP = "(?:on|in|en|at|inside|dentro\\s+de)"
    private val appSearchTail = Regex("^" + SEARCH_VERB + "\\s+(.+?)\\s+" + PREP + "\\s+(?:the\\s+|el\\s+|la\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
    private val appSearchHead = Regex("^" + SEARCH_VERB + "\\s+(?:" + PREP + "\\s+)?(?:the\\s+|el\\s+|la\\s+)?(.+?)(?:\\s+app)?\\s+(?:for|por|a)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val appSearchHeadEn = Regex("^" + SEARCH_VERB + "\\s+" + PREP + "\\s+(?:the\\s+|el\\s+|la\\s+)?(\\S+(?:\\s+\\S+)?)\\s+(.+)$", RegexOption.IGNORE_CASE)

    /** "search for flamenco on YouTube", "busca flamenco en YouTube", "play flamenco on YouTube" -> a search inside that app. */
    fun appSearch(text: String): Step.Search? {
        val s = stripPolite(text).trim().trimEnd('.', '!', '?')
        fun ok(app: String, q: String): Step.Search? {
            val a = canonicalApp(app)
            val query = q.trim().trim('"', '“', '”').trim()
            if (query.isBlank() || a !in SEARCHABLE) return null
            return Step.Search(query, false, searchApp(app))
        }
        appSearchTail.find(s)?.let { m -> ok(m.groupValues[2], m.groupValues[1])?.let { return it } }
        appSearchHead.find(s)?.let { m -> ok(m.groupValues[1], m.groupValues[2])?.let { return it } }
        appSearchHeadEn.find(s)?.let { m ->
            val two = m.groupValues[1]
            ok(two, m.groupValues[2])?.let { return it }
            // "busca en YouTube flamenco gitano": try the first word alone as the app.
            val first = two.substringBefore(' ')
            if (first != two) ok(first, two.substringAfter(' ') + " " + m.groupValues[2])?.let { return it }
        }
        return null
    }

    private val SCROLL_VERB = "(scroll(?:ing)?|scrol|scrawl|scroll's|swipe|desliza(?:r)?|desplaza(?:te)?|despl[aá]zate|baja(?:r)?|sube|subir)"
    private val DIR = "(down|up|downwards|upwards|abajo|arriba|hacia\\s+abajo|hacia\\s+arriba|para\\s+abajo|para\\s+arriba)"
    private val scrollApp = Regex("^" + SCROLL_VERB + "(?:\\s+" + DIR + ")?(?:\\s+(on|in|en|through|thru|at|around|por|de))?\\s+(?:the\\s+|el\\s+|la\\s+|my\\s+|mi\\s+)?(.+?)(?:\\s+(?:app|feed))?(?:\\s+" + DIR + ")?$", RegexOption.IGNORE_CASE)
    private val scrollOnly = Regex("^" + SCROLL_VERB + "(?:\\s+" + DIR + ")?$", RegexOption.IGNORE_CASE)
    /** Words after "scroll" that are not an app: "scroll down a bit", "baja un poco", "scroll the page". */
    private val NOT_APP = setOf("bit", "little", "more", "poco", "mas", "page", "pagina", "screen", "pantalla", "feed", "list", "lista",
        "it", "this", "that", "here", "aqui", "again", "slowly", "fast", "rapido", "todo", "all", "way", "lot", "mucho", "volume",
        "volumen", "brightness", "brillo", "temperatura", "music", "musica", "sound", "sonido", "voz", "voice", "please", "favor",
        "chat", "messages", "mensajes", "down", "up", "abajo", "arriba", "once", "twice", "vez", "veces", "times", "top", "bottom",
        "end", "final", "principio", "start", "hasta", "until", "to", "a", "un", "una", "the", "and", "y")

    private fun scrollDown(verb: String, dir: String): Boolean {
        val d = strip(dir)
        if (d.isNotEmpty()) return !(d == "up" || d == "upwards" || d.endsWith("arriba"))
        return !strip(verb).startsWith("sub")
    }

    private val goTo = Regex("^(?:go\\s+to|go\\s+into|open\\s+up|switch\\s+to|jump\\s+to|take\\s+me\\s+to|ve\\s+a|vete\\s+a|ir\\s+a|vamos\\s+a|entra\\s+(?:a|en)|abreme|[aá]breme|abre|abren|abra|abr[ií]|abrir|open|launch|start|inicia|lanza)\\s+(?:al?\\s+|the\\s+|el\\s+|la\\s+|my\\s+|mi\\s+)?(.+?)(?:\\s+app|\\s+application|\\s+aplicaci[oó]n)?$", RegexOption.IGNORE_CASE)
    private val BACK_SET = setOf("back", "go back", "vuelve atras", "volver atras", "ve atras", "ve hacia atras", "atras", "regresa", "regresar",
        "vuelve", "volver", "go backwards", "previous screen", "pantalla anterior", "press back", "hit back", "go back one", "back up",
        "vuelve para atras", "para atras", "hacia atras", "regresa atras", "dale atras", "dale a atras", "tap back", "go back a screen")
    private val HOME_SET = setOf("home", "go home", "inicio", "ve al inicio", "ve a inicio", "vete al inicio", "ir al inicio", "ir a inicio",
        "volver al inicio", "vuelve al inicio", "pantalla de inicio", "pantalla principal", "go to home", "go to the home screen",
        "home screen", "go to home screen", "take me home", "main screen", "a inicio", "al inicio", "ve a la pantalla de inicio",
        "vuelve a la pantalla de inicio", "go to the main screen", "press home", "hit home", "ve al home", "ir al home", "al home",
        "volver a inicio", "vuelve a inicio", "go to the home", "back to home", "back home", "back to the home screen", "a la pantalla de inicio")
    private val LEAD_IN = Regex("^(?:(?:let'?s|lets|just|go\\s+ahead\\s+and|i\\s+want\\s+to|i'?d\\s+like\\s+to|i\\s+wanna|now|and|then|y|luego|despu[eé]s|ahora|also|tambi[eé]n|quiero|necesito|me\\s+gustar[ií]a|ay[uú]dame\\s+a|try\\s+to|um+|uh+|so|vale|okay|ok)[,]?\\s+)+(?=\\S)", RegexOption.IGNORE_CASE)
    private val TAIL = Regex("(?:[,]?\\s+(?:for\\s+me|para\\s+m[ií]|please|por\\s+favor|pls|now|ahora|right\\s+now|ya|quickly|r[aá]pido|thanks|thank\\s+you|gracias))+$", RegexOption.IGNORE_CASE)

    private fun cleanPart(raw: String): String {
        var s = raw.trim().trimEnd('.', '!', '?', ',').trim()
        var prev: String
        do {
            prev = s
            s = stripPolite(s).trim().trimEnd('.', '!', '?', ',')
            s = LEAD_IN.replace(s, "").trim()
            s = TAIL.replace(s, "").trim()
            s = s.trimStart('¿', '¡', ',').trim()
        } while (s != prev && s.isNotEmpty())
        return s
    }

    private fun quotedAt(s: String, i: Int): Boolean {
        var q: Char? = null
        for (k in 0 until i) {
            val c = s[k]
            if (q != null) { if (c == q || (q == '“' && c == '”')) q = null }
            else if (c == '"' || c == '“') q = c
        }
        return q != null
    }

    private val typeLead = Regex("^(?:type|write|enter|escribe|escribir|teclea|dictate|dicta)\\b", RegexOption.IGNORE_CASE)
    private val typeQuoted = Regex("^\\S+\\s+[\"“][^\"“”]*[\"”]$")
    private val CONJ = Regex("\\s+(?:and|y|e|&|plus)\\s+", RegexOption.IGNORE_CASE)

    /** "open WhatsApp and scroll" -> two commands, only when both halves are commands (never "open Tom and Jerry"). */
    private fun splitAnd(s: String, depth: Int): List<Step>? {
        if (depth > 4) return null
        for (m in CONJ.findAll(s)) {
            if (quotedAt(s, m.range.first)) continue
            val left = s.substring(0, m.range.first)
            // Never split the text to type, unless it was quoted and the "and" comes after it.
            if (typeLead.containsMatchIn(left.trim()) && !typeQuoted.matches(left.trim())) return null
            val right = s.substring(m.range.last + 1)
            val l = single(cleanPart(left)) ?: continue
            val r = natural(right, depth + 1) ?: continue
            return l + r
        }
        return null
    }

    /**
     * A natural phone command: polite lead-ins, mixed English/Spanish and speech noise allowed. Returns the steps,
     * or null when it isn't clearly a phone command (then the caller may ask the model or the bot).
     *   "Can you scroll Instagram" -> [Open Instagram, Scroll down]; "abre WhatsApp y baja" -> [Open WhatsApp, Scroll down];
     *   "busca flamenco en YouTube" -> [Search flamenco in YouTube]; "vuelve atrás" -> [Back]; "toca Ajustes" -> [Tap Ajustes].
     */
    fun natural(text: String): List<Step>? = natural(text, 0)

    private val FILLER_PARTS = setOf("oye", "hey", "ok", "okay", "please", "por favor", "vale", "um", "uh", "so", "and", "y", "then",
        "luego", "mini", "hola", "hi", "hello", "now", "ahora", "well", "bueno", "pues", "venga", "alright", "right")

    /** A piece of a task that is only a filler word ("oye, scroll en Instagram"): skipped when the task has real commands. */
    fun isFillerPart(part: String): Boolean = strip(part).replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim().let { it.isEmpty() || it in FILLER_PARTS }

    private fun natural(text: String, depth: Int): List<Step>? {
        val s = cleanPart(text)
        if (s.isEmpty()) return null
        splitAnd(s, depth)?.let { return it }
        return single(s)
    }

    private fun single(s0: String): List<Step>? {
        val s = s0.trim()
        if (s.isEmpty()) return null
        val n = strip(s).replace(Regex("[¿?¡!.,;:]"), " ").replace(Regex("\\s+"), " ").trim()
        if (n in BACK_SET) return listOf(Step.Back)
        if (n in HOME_SET) return listOf(Step.Home)
        appSearch(s)?.let { return listOf(it) }
        val one = Planner.parseOne(s)
        if (one is Step.Open) return listOf(Step.Open(openName(one.app)))
        if (one !is Step.NeedsModel) return listOf(one)
        when (n) {
            "baja un poco", "scroll para abajo", "desliza hacia abajo", "baja la pantalla", "scroll down a bit", "scroll a bit" -> return listOf(Step.Scroll(true))
            "sube un poco", "desliza hacia arriba", "sube la pantalla", "scroll up a bit" -> return listOf(Step.Scroll(false))
        }
        scrollOnly.find(s)?.let { return listOf(Step.Scroll(scrollDown(it.groupValues[1], it.groupValues[2]))) }
        scrollApp.find(s)?.let { m ->
            val verb = m.groupValues[1]; val prep = m.groupValues[3]; val target = m.groupValues[4].trim()
            val dir = m.groupValues[2].ifEmpty { m.groupValues[5] }
            val down = scrollDown(verb, dir)
            val tw = normApp(target).split(' ').filter { it.isNotEmpty() }
            val notApp = tw.isEmpty() || tw.any { it in NOT_APP } || tw.size > 3
            val ambiguousVerb = strip(verb).let { it.startsWith("baj") || it.startsWith("sub") }
            if (notApp) {
                // "scroll down a bit", "baja un poco": just scroll. "baja el volumen" is not a scroll.
                if (tw.any { it in setOf("volume", "volumen", "brightness", "brillo", "temperatura", "music", "musica", "sound", "sonido", "voz", "voice") }) return null
                return listOf(Step.Scroll(down))
            }
            if (ambiguousVerb && prep.isEmpty() && !isKnownApp(target)) return null
            if (!isKnownApp(target) && prep.isEmpty() && tw.size > 2) return null
            return listOf(Step.Open(openName(target)), Step.Scroll(down))
        }
        goTo.find(s)?.let { m ->
            val target = m.groupValues[1].trim()
            val tn = normApp(target)
            if (tn in HOME_SET || tn in setOf("home", "inicio", "home screen", "pantalla de inicio")) return listOf(Step.Home)
            if (isKnownApp(target)) return listOf(Step.Open(openName(target)))
        }
        esOpen.find(s)?.let { return listOf(Step.Open(openName(it.groupValues[1]))) }
        return null
    }

    private val esOpen = Regex("^(?:[aá]bre(?:me)?|abrir)\\s+(?:el\\s+|la\\s+|the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)

    /** The plain steps for a polite or mixed command, or null when it isn't a clear phone command. */
    fun command(text: String): List<Step>? {
        val s = stripPolite(text)
        val steps = Planner.plan(s)
        if (steps.isNotEmpty() && steps.none { it is Step.NeedsModel }) return steps
        esOpen.find(s)?.let { return listOf(Step.Open(openName(it.groupValues[1]))) }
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

/** Direct links that open a search inside a known app. Pure, so it is unit-testable. */
object AppSearch {
    /** [uri] to open with ACTION_VIEW, preferably in [pkg] (null = any app that handles it). */
    data class Target(val uri: String, val pkg: String?)

    private fun enc(q: String) = java.net.URLEncoder.encode(q.trim(), "UTF-8")

    /** The direct search link for an app, or null when the app has none (then: open it, tap Search, type). */
    fun direct(app: String, query: String): Target? {
        if (query.isBlank()) return null
        return when (PhoneCommands.canonicalApp(app)) {
            "YouTube" -> Target("https://www.youtube.com/results?search_query=" + enc(query), "com.google.android.youtube")
            "YouTube Music" -> Target("https://music.youtube.com/search?q=" + enc(query), "com.google.android.apps.youtube.music")
            "Spotify" -> Target("spotify:search:" + enc(query).replace("+", "%20"), "com.spotify.music")
            "Maps" -> Target("geo:0,0?q=" + enc(query), "com.google.android.apps.maps")
            "Play Store" -> Target("market://search?q=" + enc(query), "com.android.vending")
            "Amazon" -> Target("https://www.amazon.com/s?k=" + enc(query), "com.amazon.mShop.android.shopping")
            "Netflix" -> Target("https://www.netflix.com/search?q=" + enc(query), "com.netflix.mediaclient")
            "Wikipedia" -> Target("https://en.wikipedia.org/w/index.php?search=" + enc(query), null)
            "eBay" -> Target("https://www.ebay.com/sch/i.html?_nkw=" + enc(query), "com.ebay.mobile")
            else -> null
        }
    }

    /** Labels of the search button / box inside apps, English and Spanish. */
    val SEARCH_LABELS = listOf("Search", "Buscar", "Búsqueda", "Search YouTube", "Search Spotify", "Buscar en", "Find", "Busca")
}
