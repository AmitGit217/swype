package com.draven.phonecontroller

/**
 * Reads the on-device model's reply deterministically. The model answers either a short spoken reply or exactly
 * one action line:
 *   OPEN <app> · SCROLL [UP|DOWN] · OPEN_SCROLL <app> · TAP <label> · TYPE <text> · BACK · HOME ·
 *   SEARCH <query> [IN <app>] · SCREEN · BIG <task>   (BIG may also prefix any line: the whole task goes to the AI)
 * Pure JVM (no LiteRT, no Android), so it is unit-tested.
 */
object ModelActions {
    sealed class Decision {
        /** Run these steps on the phone. [script] is the same as a plain task that [Planner.plan] reads without a model. */
        data class Act(val steps: List<Step>, val script: String) : Decision()
        /** Too big for the phone: send [task] to the connected AI (empty = send what the user said). */
        data class Big(val task: String) : Decision()
        /** Read the real screen and talk about it. */
        object Screen : Decision() { override fun toString() = "Screen" }
        /** Just say this. */
        data class Say(val text: String) : Decision()
    }

    val KEYWORDS = setOf("OPEN", "SCROLL", "OPEN_SCROLL", "TAP", "TYPE", "BACK", "HOME", "SEARCH", "SCREEN", "BIG")

    private fun cleanAll(raw: String): String = raw
        .replace(Regex("(?s)<think>.*?</think>"), "").replace(Regex("(?s)<think>.*"), "").replace("</think>", "")

    /** Strips "Action:", bullets, quotes, backticks and end punctuation from one line. */
    private fun cleanLine(line: String): String {
        var s = line.trim().replace(Regex("[*_#`]"), "").trim()
        var prev: String
        do {
            prev = s
            s = s.replace(Regex("^(?:[-•>]+|\\d+[.)])\\s*"), "")
            s = s.replace(Regex("^(?:action|acción|accion|answer|respuesta|reply|output|command|comando)\\s*[:=-]\\s*", RegexOption.IGNORE_CASE), "")
            s = s.trim().trim('"', '\'', '“', '”', '«', '»').trim()
        } while (s != prev)
        return s
    }

    private fun keywordOf(line: String): Pair<String, String>? {
        val m = Regex("^([A-Za-z_]+(?:[ _-]?scroll)?)\\b[:\\s]*(.*)$", RegexOption.IGNORE_CASE).find(line) ?: return null
        var kw = m.groupValues[1].uppercase().replace('-', '_').replace(' ', '_')
        if (kw == "OPENSCROLL") kw = "OPEN_SCROLL"
        if (kw !in KEYWORDS) {
            // "OPEN Instagram" parsed as "OPEN" + rest when the regex grabbed a scroll suffix that isn't one.
            val first = line.substringBefore(' ').trimEnd(':').uppercase()
            if (first !in KEYWORDS) return null
            return first to line.substringAfter(' ', "").trim()
        }
        return kw to m.groupValues[2].trim()
    }

    private fun arg(s: String) = s.trim().trim('"', '\'', '“', '”', '«', '»', '<', '>', '[', ']').trim().trimEnd('.', '!', '?', ',', ';').trim()
        .trim('"', '\'', '“', '”').trim()

    private val DOWN = setOf("", "DOWN", "ABAJO", "DOWNWARDS", "HACIA ABAJO")
    private val UP = setOf("UP", "ARRIBA", "UPWARDS", "HACIA ARRIBA")

    /** Parses the model's raw output (thinking blocks, extra lines and quotes allowed). */
    fun parse(raw: String): Decision {
        val text = cleanAll(raw)
        val lines = text.split('\n').map { cleanLine(it) }.filter { it.isNotBlank() }
        for (line in lines) {
            val kw = keywordOf(line) ?: continue
            return decide(kw.first, kw.second, line) ?: continue
        }
        val say = lines.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        return Decision.Say(say)
    }

    private fun decide(kw: String, rest: String, line: String): Decision? {
        val a = arg(rest)
        return when (kw) {
            "BIG" -> {
                // "BIG" alone, "BIG: task", or "BIG OPEN ..." (a big task written as an action): the whole task goes to the AI.
                Decision.Big(a)
            }
            "SCREEN" -> if (a.isEmpty() || a.split(' ').size <= 2) Decision.Screen else null
            "BACK" -> if (a.isEmpty() || a.lowercase() in setOf("please", "now")) act(listOf(Step.Back)) else null
            "HOME" -> if (a.isEmpty() || a.lowercase() in setOf("please", "now", "screen")) act(listOf(Step.Home)) else null
            "SCROLL" -> {
                val u = a.uppercase()
                when {
                    u in DOWN -> act(listOf(Step.Scroll(true)))
                    u in UP -> act(listOf(Step.Scroll(false)))
                    else -> {
                        // "SCROLL Instagram" = open it and scroll; "SCROLL DOWN Instagram" too.
                        val m = Regex("^(?:(DOWN|UP|ABAJO|ARRIBA)\\s+)?(?:(?:ON|IN|EN)\\s+)?(.+?)(?:\\s+(DOWN|UP|ABAJO|ARRIBA))?$", RegexOption.IGNORE_CASE).find(a)
                        val app = m?.groupValues?.get(2)?.let { arg(it) } ?: ""
                        if (app.isEmpty() || app.split(' ').size > 4) null
                        else {
                            val d = (m!!.groupValues[1] + m.groupValues[3]).uppercase()
                            act(listOf(Step.Open(PhoneCommands.openName(app)), Step.Scroll(d !in UP)))
                        }
                    }
                }
            }
            "OPEN_SCROLL" -> {
                val m = Regex("^(.+?)(?:\\s+(DOWN|UP|ABAJO|ARRIBA))?$", RegexOption.IGNORE_CASE).find(a)
                val app = arg(m?.groupValues?.get(1) ?: "")
                if (app.isEmpty() || app.split(' ').size > 4) null
                else act(listOf(Step.Open(PhoneCommands.openName(app)), Step.Scroll((m!!.groupValues[2].uppercase()) !in UP)))
            }
            "OPEN" -> {
                val app = arg(a.replace(Regex("^(?:the|el|la|app)\\s+", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+app$", RegexOption.IGNORE_CASE), ""))
                if (app.isEmpty() || app.split(' ').size > 4) null else act(listOf(Step.Open(PhoneCommands.openName(app))))
            }
            "TAP" -> if (a.isEmpty() || a.split(' ').size > 8) null else act(listOf(Step.Tap(a)))
            "TYPE" -> {
                // The text keeps its own punctuation ("hola, ¿qué tal?"); only wrapping quotes go.
                val t = rest.trim().trim('"', '“', '”', '«', '»').trim()
                    .let { if (it.length >= 2 && it.first() == '\'' && it.last() == '\'') it.substring(1, it.length - 1).trim() else it }
                if (t.isEmpty()) null else act(listOf(Step.Type(t, null)))
            }
            "SEARCH" -> {
                if (a.isEmpty()) return null
                // "SEARCH flamenco IN YouTube": IN in capitals, or a known app after in/on/en.
                val upper = Regex("^(.+?)\\s+IN\\s+(.+)$").find(a)
                val lower = Regex("^(.+?)\\s+(?:in|on|en)\\s+(?:the\\s+)?(.+)$", RegexOption.IGNORE_CASE).find(a)
                val (q, app) = when {
                    upper != null -> arg(upper.groupValues[1]) to arg(upper.groupValues[2])
                    lower != null && PhoneCommands.isKnownApp(arg(lower.groupValues[2])) -> arg(lower.groupValues[1]) to arg(lower.groupValues[2])
                    else -> a to ""
                }
                if (q.isEmpty()) null
                else if (app.isEmpty() || PhoneCommands.isBrowser(app)) act(listOf(Step.Search(q, PhoneCommands.canonicalApp(app) == "Chrome")))
                else act(listOf(Step.Search(q, false, PhoneCommands.searchApp(app))))
            }
            else -> null
        }
    }

    private fun act(steps: List<Step>) = Decision.Act(steps, script(steps))

    private val SEPARATORS = Regex("[,;\\n]|\\b(?:then|luego|and|y|despu[eé]s)\\b", RegexOption.IGNORE_CASE)

    private fun q(s: String): String {
        val t = s.replace('"', '\'').replace('“', '\'').replace('”', '\'')
        return if (SEPARATORS.containsMatchIn(t)) "\"" + t + "\"" else t
    }

    /** A plain task the free planner reads back into the same steps: "open Instagram, scroll down". */
    fun script(steps: List<Step>): String = steps.joinToString(", ") { s ->
        when (s) {
            is Step.Open -> "open " + q(s.app)
            is Step.Scroll -> if (s.down) "scroll down" else "scroll up"
            is Step.Tap -> "tap " + q(s.label)
            is Step.Type -> "type \"" + s.text.replace('"', '\'') + "\""
            is Step.Back -> "go back"
            is Step.Home -> "go home"
            is Step.Search -> when {
                s.app.isNotBlank() -> "search \"" + s.query.replace('"', '\'') + "\" on " + s.app
                s.chrome -> "search Chrome for \"" + s.query.replace('"', '\'') + "\""
                else -> "search Google for \"" + s.query.replace('"', '\'') + "\""
            }
            is Step.Wait -> "wait " + s.seconds
            is Step.ReadScreen -> "read screen"
            is Step.NeedsModel -> s.original
        }
    }
}
