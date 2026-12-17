package com.draven.phonecontroller

/**
 * Questions the phone can answer by itself from what it can read: the screen, the open app, the battery.
 * Pure Kotlin, unit-testable. Tolerant of speech mistakes ("Kenia screen" for "can you see screen").
 */
object ScreenAsk {
    private fun strip(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    fun words(text: String): List<String> =
        strip(text).replace(Regex("[^a-z0-9' ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    private fun lev(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    private val SCREEN_WORDS = setOf("screen", "screens", "screan", "screne", "sreen", "pantalla", "pantallas")
    private fun isScreenWord(w: String) = w in SCREEN_WORDS || (w.length >= 5 && w.startsWith("scr") && lev(w, "screen") <= 2) ||
        (w.length >= 7 && w.startsWith("pant") && lev(w, "pantalla") <= 2)

    /** Verbs that ask to see or read. */
    private val SEE = setOf("see", "seeing", "seen", "look", "looking", "read", "reading", "check", "show", "tell", "describe",
        "watch", "view", "ves", "ver", "viendo", "ve", "mira", "mirar", "mirame", "lee", "leer", "leeme", "leeme", "dime", "muestra", "muestrame", "describe")
    /** Speech-recognizer guesses for "can you see" / "can you". */
    private val MISHEARD = setOf("kenia", "kenya", "keniya", "kennia", "kenyan", "cania", "kania", "kanya", "kenia'", "genia", "kenya'")
    private val QUESTION = setOf("what", "whats", "what's", "which", "que", "cual")

    /** Words that mean the sentence is about something else on a "screen": screenshots, brightness, screen time. */
    private val NOT_READ = setOf("screenshot", "screenshots", "captura", "brightness", "brillo", "record", "recording", "grabar",
        "lock", "unlock", "bloquea", "time", "rotate", "rotation", "cast", "share", "mirror", "off", "on")

    /**
     * "Can you see my screen", "Kenia screen", "what's on my screen", "read the screen", "look at my screen",
     * "ves mi pantalla", "qué hay en la pantalla", "lee la pantalla"...
     */
    fun isScreenQuestion(text: String): Boolean {
        val w = words(text)
        if (w.isEmpty() || w.size > 12) return false
        val set = w.toSet()
        val t = w.joinToString(" ")
        if (set.contains("screenshot") || set.contains("screenshots") || set.contains("captura")) return false
        // "go to home screen" / "pantalla de inicio" are navigation, not reading.
        if ((set.contains("home") || set.contains("inicio")) && set.none { it in SEE }) return false
        val hasScreen = w.any { isScreenWord(it) }
        if (hasScreen) {
            if (set.any { it in setOf("brightness", "brillo", "record", "recording", "grabar", "lock", "unlock", "rotate", "cast", "mirror") }) return false
            if (set.contains("time") && set.contains("screen")) return false
            if (set.any { it in SEE } || set.any { it in MISHEARD }) return true
            if (set.any { it in QUESTION } || t.contains("que hay") || set.contains("hay")) return true
            if (set.any { it in setOf("can", "could", "puedes", "do", "does") } && set.any { it in setOf("you", "u") }) return true
            // Bare "screen", "my screen", "la pantalla".
            if (w.filter { it !in setOf("my", "the", "mi", "la", "el", "please", "mini", "hey", "ok") }.size == 1) return true
            return false
        }
        // "what do you see", "qué ves" (no screen word).
        if (Regex("^(what (do|can|did) you see|what are you seeing|que ves|que estas viendo|que puedes ver)( now| ahora)?$").matches(t)) return true
        return false
    }

    /** "what app is open", "which app am I in", "qué app está abierta". */
    fun isOpenAppQuestion(text: String): Boolean {
        val t = words(text).joinToString(" ")
        if (!(t.contains("app") || t.contains("aplicacion") || t.contains("application"))) return false
        return Regex("\\b(what|which|que|cual)\\b.*\\b(app|application|aplicacion)\\b.*\\b(open|opened|this|in|using|running|on|abierta|abierto|estoy|usando)")
            .containsMatchIn(t) || Regex("\\b(en que|in which) (app|aplicacion)").containsMatchIn(t)
    }

    /** "what's my battery", "battery level", "cuánta batería", "batería". */
    fun isBatteryQuestion(text: String): Boolean {
        val w = words(text)
        val set = w.toSet()
        if (set.none { it in setOf("battery", "bateria", "batery", "batería") }) return false
        if (set.any { it in setOf("settings", "ajustes", "saver", "ahorro", "open", "abre") }) return false
        return w.size <= 8
    }

    /** Turns raw screen text (one item per line) into something short enough to say aloud. */
    fun summarize(lines: List<String>, maxChars: Int = 320): String {
        val seen = LinkedHashSet<String>()
        for (l in lines) {
            val s = l.trim().replace(Regex("\\s+"), " ")
            if (s.isEmpty() || s == "(nothing readable)") continue
            seen.add(s.take(90))
        }
        val out = StringBuilder()
        for (s in seen) {
            if (out.isNotEmpty() && out.length + s.length + 2 > maxChars) break
            if (out.isNotEmpty()) out.append(", ")
            out.append(s)
        }
        return out.toString()
    }
}
