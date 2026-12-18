package com.draven.phonecontroller

/**
 * Hears the assistant's name (any name, not only "Draven") the way a speech recognizer writes it down:
 * "raven", "the raven", "brave in", "drave in", "dray van", "dravin", "draven's" for "Draven"; "cloud", "clod"
 * for "Claude". Pure JVM, unit-tested.
 *
 * How: every run of 1 to 3 heard words is glued together and turned into a sound key (similar letters merged,
 * vowels reduced to two classes, silent final e dropped). It matches the name's key exactly, the key of a
 * plausible variant exactly (first consonant dropped: "raven"), or the name's key with one soft change (a vowel
 * for a vowel, d/t/b/p/k, m/n, l/r, s/z, or an extra/missing vowel). Ordinary words like "seven", "heaven",
 * "open" or "service" (for "Jarvis") stay out.
 */
object NameVariants {
    /** Words that may come before the name and are dropped with it. */
    val FILLERS = setOf(
        "hey", "hi", "ok", "okay", "alright", "oye", "mira", "dime", "escucha", "buenas",
        "the", "a", "hello", "hola", "ey", "oi", "yo", "mini", "el", "la", "so", "um", "uh", "eh", "please"
    )

    /** High-frequency Whisper EN/ES phonetic spellings for short/foreign AI names that fall below the 5-char soft-edit gate. */
    private val KNOWN_ALIASES = mapOf(
        "grok" to listOf("grog", "croc", "crock", "brock", "grox", "grok's"),
        "claude" to listOf("cloud", "clod", "clawed", "claud", "clot", "claude's"),
        "draven" to listOf("dreiven", "draben", "dravin", "traven", "raven"),
        "swype" to listOf("swipe", "suaip", "swaip"),
    )

    private fun clean(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z' ]"), " ").replace(Regex("\\s+"), " ").trim()

    /** The name without a "Mini " prefix, as plain lowercase words. */
    private fun base(name: String): List<String> {
        val w = clean(name).split(' ').filter { it.isNotBlank() }
        return if (w.size > 1 && w[0] == "mini") w.drop(1) else w
    }

    private fun word(w: String): String {
        var s = w.replace("'", "")
        if (s.endsWith("s") && w.endsWith("'s")) s = s.dropLast(1)
        return s
    }

    private fun isV(c: Char) = c in "aeiouy"

    /** Sound key of one or more words (glued). */
    fun key(words: List<String>): String {
        val sb = StringBuilder()
        for (raw in words) {
            var w = word(raw).filter { it in 'a'..'z' }
            if (w.isEmpty()) continue
            // Silent final e: "drave" -> "drav", "claude" -> "claud", "service" -> "servic".
            if (w.length > 3 && w.endsWith("e") && !isV(w[w.length - 2])) w = w.dropLast(1)
            if (w.startsWith("kn") || w.startsWith("wr")) w = w.drop(1)
            w = w.replace("ph", "f").replace("ck", "k").replace("sh", "s").replace("ch", "s").replace("th", "t")
                .replace("qu", "k").replace("x", "ks").replace("ng", "nk")
            var i = 0
            while (i < w.length) {
                val c = w[i]
                if (isV(c) && !(c == 'y' && i == 0)) {
                    var j = i
                    while (j < w.length && isV(w[j])) j++
                    val run = w.substring(i, j)
                    sb.append(if (run.contains('o') || run.contains('u')) 'o' else 'e')
                    i = j; continue
                }
                val next = w.getOrNull(i + 1)
                val m = when (c) {
                    'h' -> if (i == 0 && sb.isEmpty()) 'h' else null
                    'c' -> if (next != null && next in "eiy") 's' else 'k'
                    'g', 'q' -> 'k'
                    'd' -> 't'
                    'v', 'w' -> if (c == 'w') 'w' else 'b'
                    'z' -> 's'
                    'j' -> 'y'
                    else -> c
                }
                if (m != null) sb.append(m)
                i++
            }
        }
        val out = StringBuilder()
        for (ch in sb) if (out.isEmpty() || out.last() != ch) out.append(ch)
        return out.toString()
    }

    private val SOFT = listOf("eo", "ptbkf", "mn", "lr", "sz")
    private fun soft(a: Char, b: Char) = SOFT.any { a in it && b in it }

    /** One soft change: a similar sound swapped, or a vowel added or dropped. */
    private fun oneSoftEdit(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length == b.length) {
            val diff = a.indices.filter { a[it] != b[it] }
            return diff.size == 1 && soft(a[diff[0]], b[diff[0]])
        }
        if (Math.abs(a.length - b.length) != 1) return false
        val (long, short) = if (a.length > b.length) a to b else b to a
        for (i in long.indices) {
            if (long.removeRange(i, i + 1) == short) return long[i] in "eo"
        }
        return false
    }

    /**
     * Plausible ways a speech recognizer writes [name]: dropped first consonant, "the"/"hey"/"ok"/"oye" before it,
     * split into two words that sound alike ("brave in", "dray van", "drive in"), d/t, v/b/f, a/e and -en/-in/-an
     * swaps, and single or doubled letters.
     */
    fun variants(name: String): List<String> {
        val words = base(name)
        if (words.isEmpty()) return emptyList()
        val n = words.joinToString(" ")
        val out = LinkedHashSet<String>()
        out.add(n)
        val compact = words.joinToString("")
        val swaps = listOf("d" to "t", "t" to "d", "v" to "b", "b" to "v", "v" to "f", "f" to "v", "a" to "e", "e" to "a", "e" to "i",
            "i" to "e", "c" to "k", "k" to "c", "s" to "z", "ck" to "k", "ph" to "f", "o" to "ou", "au" to "o")
        for ((x, y) in swaps) {
            var idx = compact.indexOf(x)
            while (idx >= 0) {
                out.add(compact.substring(0, idx) + y + compact.substring(idx + x.length))
                idx = compact.indexOf(x, idx + 1)
            }
        }
        if (compact.length > 4 && compact.takeLast(2) in setOf("en", "in", "an", "on")) for (end in listOf("en", "in", "an", "on")) out.add(compact.dropLast(2) + end)
        // Single / doubled letters.
        out.add(compact.replace(Regex("(.)\\1"), "$1"))
        for (i in 1 until compact.length) if (!isV(compact[i]) && compact[i] != compact[i - 1]) { out.add(compact.substring(0, i + 1) + compact.substring(i)); break }
        // First consonant dropped: "draven" -> "raven", "claude" -> "laude".
        val drop = if (compact.length >= 5 && !isV(compact[0]) && !isV(compact[1])) compact.drop(1) else null
        drop?.let { out.add(it) }
        // Split into two sound-alike words at the last vowel: "drav|en" -> "drave in", "brave in", "drive in", "dray van".
        val lastV = compact.indexOfLast { isV(it) }
        if (compact.length >= 5 && lastV >= 3 && lastV == compact.length - 2) {
            val head = compact.substring(0, lastV)            // "drav"
            val tail = compact.substring(lastV)               // "en"
            val heads = linkedSetOf(head + "e", head.replace('a', 'i') + "e", head.replaceFirst(head[0].toString(), "b") + "e")
            for (h in heads) for (t in listOf(tail, "in", "an")) out.add(h + " " + t)
            val h2 = compact.substring(0, lastV - 1)          // "dra"
            if (h2.isNotEmpty() && isV(h2.last())) out.add(h2 + "y " + compact[lastV - 1] + "an")
        }
        val bare = out.toList()
        for (p in listOf("the", "hey", "ok", "okay", "oye", "hi")) {
            out.add(p + " " + n)
            drop?.let { out.add(p + " " + it) }
        }
        return (bare + out.toList()).distinct()
    }

    private fun keysFor(name: String): Pair<String, Set<String>> {
        val words = base(name)
        val full = key(words)
        val exact = HashSet<String>()
        exact.add(full)
        val compact = words.joinToString("")
        if (compact.length >= 5 && !isV(compact[0]) && !isV(compact[1])) key(listOf(compact.drop(1))).takeIf { it.length >= 4 }?.let { exact.add(it) }
        KNOWN_ALIASES[compact]?.forEach { alias ->
            key(alias.split(' ')).takeIf { it.length >= 3 }?.let { exact.add(it) }
        }
        for (v in variants(name)) {
            val vw = v.split(' ')
            if (vw.first() in FILLERS) continue
            key(vw).takeIf { it.length >= 4 || it == full }?.let { exact.add(it) }
        }
        return full to exact
    }

    /** Does this run of heard words sound like the name? */
    private fun windowMatches(win: List<String>, full: String, exact: Set<String>, plain: String): Boolean {
        val glued = win.joinToString("") { word(it) }
        if (glued == plain) return true
        val k = key(win)
        if (k.length < 2) return false
        if (k in exact) return true
        return full.length >= 5 && oneSoftEdit(k, full)
    }

    private fun tokens(heard: String): List<Pair<String, String>> =
        VoiceText.clean(heard).split(Regex("""\s+""")).filter { it.isNotBlank() }.map { it to clean(it).replace(" ", "") }

    /** Did the recognizer hear the name, exactly or as a sound-alike? */
    fun matches(heard: String, name: String): Boolean {
        val words = base(name)
        if (words.isEmpty()) return false
        val (full, exact) = keysFor(name)
        val plain = words.joinToString("")
        val w = tokens(heard).map { it.second }.filter { it.isNotEmpty() }
        for (n in 1..3) for (win in w.windowed(n)) {
            if (n > 1 && (win.first() in FILLERS)) continue
            if (windowMatches(win, full, exact, plain)) return true
        }
        return false
    }

    /**
     * Removes the name (or a sound-alike run of 1 to 3 words) and the fillers before it (hey / ok / oye / the) from the
     * start of what was heard: "the raven open WhatsApp" -> "open WhatsApp", "brave in, scroll Instagram" ->
     * "scroll Instagram", "Draven" -> "". Keeps the original spelling. Unchanged when the start is not the name.
     */
    fun strip(heard: String, name: String): String {
        val words = base(name)
        val t = tokens(heard)
        if (words.isEmpty() || t.isEmpty()) return heard.trim()
        val (full, exact) = keysFor(name)
        val plain = words.joinToString("")
        var i = 0
        while (i < t.size && (t[i].second in FILLERS || t[i].second.isEmpty())) i++
        for (n in 3 downTo 1) {
            if (i + n > t.size) continue
            val win = t.subList(i, i + n).map { it.second }
            if (win.any { it.isEmpty() }) continue
            if (windowMatches(win, full, exact, plain)) {
                return t.drop(i + n).joinToString(" ") { it.first }.trim().trimStart(',', '.', '!', '?', ':', ';', '-').trim()
            }
        }
        return heard.trim()
    }

    /** Removes the name said at the end: "open WhatsApp Draven" -> "open WhatsApp". Unchanged otherwise. */
    fun stripTrailing(heard: String, name: String): String {
        val words = base(name)
        val t = tokens(heard)
        if (words.isEmpty() || t.size < 2) return heard.trim()
        val (full, exact) = keysFor(name)
        val plain = words.joinToString("")
        for (n in 3 downTo 1) {
            if (n >= t.size) continue
            val win = t.takeLast(n).map { it.second }
            if (win.any { it.isEmpty() } || win.first() in FILLERS) continue
            if (windowMatches(win, full, exact, plain)) {
                var rest = t.dropLast(n)
                while (rest.isNotEmpty() && rest.last().second in FILLERS) rest = rest.dropLast(1)
                return rest.joinToString(" ") { it.first }.trim().trimEnd(',', '.', '!', '?', ':', ';', '-').trim()
            }
        }
        return heard.trim()
    }
}
