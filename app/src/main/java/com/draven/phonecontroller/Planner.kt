package com.draven.phonecontroller

/** One thing the controller can do. Pure Kotlin, no Android imports, so it is unit-testable. */
sealed class Step {
    abstract fun describe(): String

    data class Tap(val label: String) : Step() {
        override fun describe() = "Tap \"" + label + "\""
    }
    data class Type(val text: String, val into: String?) : Step() {
        override fun describe() =
            if (into == null) "Type \"" + text + "\"" else "Type \"" + text + "\" into \"" + into + "\""
    }
    data class Scroll(val down: Boolean) : Step() {
        override fun describe() = if (down) "Scroll down" else "Scroll up"
    }
    object Back : Step() { override fun describe() = "Go back" }
    object Home : Step() { override fun describe() = "Go home" }
    data class Open(val app: String) : Step() {
        override fun describe() = "Open \"" + app + "\""
    }
    data class Wait(val seconds: Int) : Step() {
        override fun describe() = "Wait " + seconds + "s"
    }
    object ReadScreen : Step() { override fun describe() = "Read the screen" }
    /**
     * Web search in the browser / Google app (empty query opens Google), or, when [app] is set, a search inside
     * that app ("search flamenco on YouTube"): a direct link for known apps, else open it, tap Search and type.
     */
    data class Search(val query: String, val chrome: Boolean = false, val app: String = "") : Step() {
        override fun describe() = when {
            app.isNotBlank() -> "Search " + app + " for \"" + query + "\""
            query.isBlank() -> "Open Google"
            else -> "Search Google for \"" + query + "\""
        }
    }
    data class NeedsModel(val original: String) : Step() {
        override fun describe() = "Needs an AI model: \"" + original + "\""
    }
}

/**
 * Free, local planner. It understands only explicit commands, no AI.
 * Commands: tap/click/press X, type "text" [into X], scroll down/up, back, home,
 * open X, wait N, read screen (plus a few Spanish words). Anything else becomes NeedsModel.
 */
object Planner {

    /**
     * Plain steps for a task. Each part is read as a natural command first ("can you scroll Instagram",
     * "abre WhatsApp y baja", "search flamenco on YouTube"), else as one explicit command.
     */
    fun plan(task: String): List<Step> {
        val parts = split(task).let { p -> if (p.any { !PhoneCommands.isFillerPart(it) }) p.filter { !PhoneCommands.isFillerPart(it) } else p }
        return mergeAppSearch(parts.flatMap { PhoneCommands.natural(it) ?: listOf(parseOne(it)) })
    }

    /** "open YouTube, search flamenco" is one search inside YouTube. */
    private fun mergeAppSearch(steps: List<Step>): List<Step> {
        val out = ArrayList<Step>()
        var i = 0
        while (i < steps.size) {
            val a = steps[i]; val b = steps.getOrNull(i + 1)
            if (a is Step.Open && b is Step.Search && b.app.isBlank() && !b.chrome && b.query.isNotBlank() && !PhoneCommands.isBrowser(a.app)) {
                out.add(Step.Search(b.query, false, PhoneCommands.searchApp(a.app))); i += 2; continue
            }
            out.add(a); i++
        }
        return out
    }

    /** Split on commas, semicolons, new lines, and the word "then"/"luego", but never inside quotes. */
    fun split(task: String): List<String> {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        val s = task
        while (i < s.length) {
            val c = s[i]
            if (quote != null) {
                cur.append(c)
                if (c == quote || (quote == '“' && c == '”')) quote = null
                i++
                continue
            }
            if (c == '"' || c == '“') { quote = c; cur.append(c); i++; continue }
            if (c == ',' || c == ';' || c == '\n') { parts.add(cur.toString()); cur.setLength(0); i++; continue }
            val rest = s.substring(i).lowercase()
            val sep = listOf(" and then ", " then ", " luego ", " y luego ", " después ", " despues ")
                .firstOrNull { rest.startsWith(it) }
            if (sep != null) { parts.add(cur.toString()); cur.setLength(0); i += sep.length - 1; continue }
            cur.append(c)
            i++
        }
        parts.add(cur.toString())
        return parts.map { cleanFiller(it.trim()) }.filter { it.isNotEmpty() }
    }

    private fun cleanFiller(s: String): String {
        var t = s.trim().trimEnd('.', '!')
        val fillers = listOf("and ", "then ", "please ", "y ", "por favor ")
        var changed = true
        while (changed) {
            changed = false
            for (f in fillers) if (t.lowercase().startsWith(f)) { t = t.substring(f.length).trim(); changed = true }
        }
        return t
    }

    private fun unquote(s: String): String {
        val t = s.trim()
        if (t.length >= 2 && ((t.first() == '"' && t.last() == '"') || (t.first() == '“' && t.last() == '”') ||
                (t.first() == '\'' && t.last() == '\''))) return t.substring(1, t.length - 1)
        return t
    }

    private val tapRe = Regex("^(?:tap|click|press|touch|select|toca|pulsa|presiona|pincha|dale\\s+a|haz\\s+cl[ií]c?k?\\s+en|click\\s+on)\\s+(?:on\\s+|en\\s+|sobre\\s+)?(?:the\\s+|el\\s+|la\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val typeIntoRe = Regex("^(?:type|write|enter|escribe)\\s+([\"“'].*[\"”'])\\s+(?:into|in|en)\\s+(?:the\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val typeRe = Regex("^(?:type|write|enter|escribe)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val scrollRe = Regex("^(?:scroll|desliza|baja|sube)(?:\\s+(down|up|abajo|arriba))?$", RegexOption.IGNORE_CASE)
    private val backRe = Regex("^(?:(?:go\\s+)?back|press back|atr[aá]s|volver|vuelve)$", RegexOption.IGNORE_CASE)
    private val homeRe = Regex("^(?:(?:go\\s+)?home|(?:go\\s+to\\s+)?home screen|press home|inicio|pantalla de inicio)$", RegexOption.IGNORE_CASE)
    private val openRe = Regex("^(?:open|launch|start|abre|abren|abra|abrir)\\s+(?:the\\s+|el\\s+|la\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
    private val waitRe = Regex("^(?:wait|espera)\\s+(\\d{1,2})\\s*(?:s|sec|secs|seconds?|segundos?)?$", RegexOption.IGNORE_CASE)
    private val readRe = Regex("^(?:read|show|lee|muestra)(?:\\s+the)?\\s+(?:screen|pantalla|la pantalla)$|^what'?s on (?:the )?screen\\??$", RegexOption.IGNORE_CASE)

    fun parseOne(raw: String): Step {
        val s = PhoneCommands.stripPolite(raw.trim())
        PhoneCommands.appSearch(s)?.let { return it }
        PhoneCommands.search(s)?.let { return Step.Search(it.query, it.chrome) }
        typeIntoRe.find(s)?.let { return Step.Type(unquote(it.groupValues[1]), unquote(it.groupValues[2])) }
        typeRe.find(s)?.let { return Step.Type(unquote(it.groupValues[1]), null) }
        if (backRe.matches(s)) return Step.Back
        if (homeRe.matches(s)) return Step.Home
        scrollRe.find(s)?.let {
            val d = it.groupValues[1].lowercase()
            val word = s.lowercase()
            val up = d == "up" || d == "arriba" || (d.isEmpty() && word.startsWith("sube"))
            return Step.Scroll(down = !up)
        }
        waitRe.find(s)?.let { return Step.Wait(it.groupValues[1].toInt().coerceIn(1, 30)) }
        if (readRe.matches(s)) return Step.ReadScreen
        tapRe.find(s)?.let { return Step.Tap(unquote(it.groupValues[1])) }
        openRe.find(s)?.let { return Step.Open(unquote(it.groupValues[1]).trim()) }
        return Step.NeedsModel(s)
    }
}
