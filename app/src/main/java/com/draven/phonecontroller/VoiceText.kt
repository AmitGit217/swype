package com.draven.phonecontroller

/**
 * Pure text helpers for the offline voice engine (Ears / Mouth). No Android types, so they are unit-tested.
 */
object VoiceText {
    /**
     * Splits a reply into speakable sentences so the first one can play while the next is synthesized.
     * Keeps abbreviations and numbers ("3.5", "Dr.") together and folds very short pieces into the next one.
     */
    fun sentences(text: String): List<String> {
        val t = text.replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < t.length) {
            val c = t[i]
            cur.append(c)
            val end = c == '.' || c == '!' || c == '?' || c == ';' || c == '…' || c == '\n'
            if (end) {
                // Swallow closing quotes / repeated punctuation.
                while (i + 1 < t.length && t[i + 1] in ".!?…\"”')") { i++; cur.append(t[i]) }
                val next = t.getOrNull(i + 1)
                val prevWord = cur.toString().trimEnd('.', '!', '?', '…').substringAfterLast(' ')
                val number = c == '.' && next != null && next.isDigit()
                val abbrev = c == '.' && prevWord.length <= 3 && prevWord.lowercase() in ABBREV
                if (!number && !abbrev && (next == null || next == ' ')) {
                    out.add(cur.toString().trim()); cur.setLength(0)
                }
            }
            i++
        }
        if (cur.isNotBlank()) out.add(cur.toString().trim())
        // Very short pieces ("Ok.", "Sí.") ride with the next sentence; very long ones are cut at commas.
        val merged = ArrayList<String>()
        var carry = ""
        for (s in out) {
            val piece = if (carry.isEmpty()) s else "$carry $s"
            if (piece.length < 12 && s !== out.last()) { carry = piece; continue }
            carry = ""
            merged.addAll(cutLong(piece))
        }
        if (carry.isNotEmpty()) merged.add(carry)
        return merged
    }

    private val ABBREV = setOf("dr", "mr", "mrs", "ms", "sr", "sra", "st", "vs", "etc", "e.g", "i.e", "no", "p.ej", "ej")

    /**
     * Speculative first-clause chunking for minimum time-to-first-audio: if the first sentence is long (> 48 chars)
     * and has a natural clause break (", ", " — ", " - ", ": ") between chars 16..55, split only that opening
     * clause so Piper starts speaking in ~100 ms while the rest synthesizes behind it.
     */
    fun speakChunks(text: String): List<String> {
        val sents = sentences(text)
        if (sents.isEmpty()) return emptyList()
        val first = sents[0]
        if (first.length <= 48) return sents
        val splitIdx = firstClauseBreak(first)
        if (splitIdx < 0) return sents
        val head = first.substring(0, splitIdx).trim()
        val tail = first.substring(splitIdx).trim()
        if (head.length < 10 || tail.length < 14) return sents
        val out = ArrayList<String>(sents.size + 1)
        out.add(head)
        out.add(tail)
        for (i in 1 until sents.size) out.add(sents[i])
        return out
    }

    /** True when a chunk ends at a mid-sentence clause boundary (gets a shorter comma breath, not a full stop). */
    fun isClauseChunk(chunk: String): Boolean {
        val s = chunk.trimEnd()
        return s.endsWith(",") || s.endsWith(":") || s.endsWith("—") || s.endsWith("-")
    }

    private fun firstClauseBreak(s: String): Int {
        val maxEnd = minOf(56, s.length - 14)
        if (maxEnd < 16) return -1
        for (sep in listOf(", ", " — ", " - ", ": ")) {
            val idx = s.indexOf(sep, 9)
            if (idx in 9..maxEnd) return idx + sep.trimEnd().length
        }
        return -1
    }

    private fun cutLong(s: String, max: Int = 180): List<String> {
        if (s.length <= max) return listOf(s)
        val parts = ArrayList<String>()
        var rest = s
        while (rest.length > max) {
            val cut = rest.lastIndexOf(", ", max).takeIf { it > 40 } ?: rest.lastIndexOf(' ', max).takeIf { it > 40 } ?: max
            parts.add(rest.substring(0, cut + 1).trim())
            rest = rest.substring(cut + 1).trim()
        }
        if (rest.isNotBlank()) parts.add(rest)
        return parts
    }

    /** Whisper's language tag ("<|es|>", "es", "spanish") as "en" / "es", or "" for other languages. */
    fun lang(tag: String?): String {
        val t = (tag ?: "").lowercase().trim().removePrefix("<|").removeSuffix("|>")
        return when (t) { "en", "english" -> "en"; "es", "spanish", "español" -> "es"; else -> "" }
    }

    /**
     * Whisper invents text on noise and silence ("Thank you.", "Subtítulos realizados por la comunidad de
     * Amara.org"). Those are dropped, as is anything without a letter.
     */
    fun isHallucination(text: String, seconds: Double = 1.0): Boolean {
        val t = MiniMatch.norm(text)
        if (t.isEmpty() || t.none { it.isLetter() }) return true
        if (HALLUCINATIONS.any { t == it } && seconds < 2.5) return true
        if (HALLUCINATION_PARTS.any { t.contains(it) }) return true
        // The same word over and over ("you you you you").
        val w = t.split(' ')
        if (w.size >= 4 && w.toSet().size == 1) return true
        return false
    }

    private val HALLUCINATIONS = setOf(
        // Not "thank you" / "gracias" / "bye": people say those to the assistant.
        "thanks for watching", "thank you for watching", "you", "gracias por ver",
        "gracias por ver el video", "musica", "music", "applause", "aplausos", "risas", "silencio", "subtitulos",
        "so", "um", "uh", "hmm", "mm", "eh", "ah", "oh", "the end", "fin")
    private val HALLUCINATION_PARTS = listOf("amara org", "subtitulos realizados", "subtitles by", "subtitulado por",
        "please subscribe", "suscribete", "transcribed by", "www ", " com ")

    /** Drops Whisper's bracketed sound tags and stray spacing: "[Music] open chrome" -> "open chrome". */
    fun clean(text: String): String =
        text.replace(Regex("\\[[^\\]]*\\]|\\([^)]*\\)|♪"), " ").replace(Regex("\\s+"), " ").trim()

    /**
     * Pre-TTS phonetic normalizer (0.3.12): makes Piper pronounce mixed-language app/tech names and
     * common symbols cleanly in English and Spanish while leaving on-screen captions untouched.
     */
    fun forSpeech(text: String, lang: String): String {
        var s = text.trim()
        if (s.isEmpty()) return s
        val es = lang == "es"
        // Strip markdown emphasis / code ticks / bullet dots so Piper never reads punctuation aloud.
        s = s.replace(Regex("[`*]+"), "").replace(Regex("""(^|\s)[•·]\s*"""), "$1")
        // Currency, units, and symbols with numbers first ("€55", "$25", "85%", "22°C", "120 km/h", "50 MB").
        s = s.replace(Regex("""€\s*(\d+(?:[.,]\d+)?)"""), "$1 euros")
        s = s.replace(Regex("""(\d+(?:[.,]\d+)?)\s*€"""), "$1 euros")
        s = s.replace(Regex("""\$\s*(\d+(?:[.,]\d+)?)"""), if (es) "$1 dólares" else "$1 dollars")
        s = s.replace(Regex("""(\d+(?:[.,]\d+)?)\s*%"""), if (es) "$1 por ciento" else "$1 percent")
        s = s.replace(Regex("""(\d+(?:[.,]\d+)?)\s*°\s*[CF]\b""", RegexOption.IGNORE_CASE), if (es) "$1 grados" else "$1 degrees")
        s = s.replace(Regex("""(\d+(?:[.,]\d+)?)\s*km/h\b""", RegexOption.IGNORE_CASE), if (es) "$1 kilómetros por hora" else "$1 kilometers per hour")
        s = s.replace(Regex("""(\d+(?:[.,]\d+)?)\s*GB\b"""), if (es) "$1 gigas" else "$1 gigabytes")
        s = s.replace(Regex("""(\d+(?:[.,]\d+)?)\s*MB\b"""), if (es) "$1 megas" else "$1 megabytes")
        // Natural clock times ("9:05" -> "9 oh 5" / "9 y 5", "8:00" -> "8 o'clock" / "8 en punto").
        s = s.replace(Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""")) { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val min = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            when {
                min == 0 -> if (es) "$h en punto" else "$h o'clock"
                min < 10 -> if (es) "$h y $min" else "$h oh $min"
                else -> if (es) "$h y $min" else "$h $min"
            }
        }
        s = s.replace(Regex("""\s+&\s+"""), if (es) " y " else " and ")
        // Mixed-language app & tech names.
        val rules = if (es) ES_SPEECH_RULES else EN_SPEECH_RULES
        for ((pat, rep) in rules) s = s.replace(pat, rep)
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    private val EN_SPEECH_RULES = listOf(
        Regex("\\bSwype\\b", RegexOption.IGNORE_CASE) to "Swipe",
        Regex("\\bWhatsApp\\b", RegexOption.IGNORE_CASE) to "Whats App",
        Regex("\\bWi-?Fi\\b", RegexOption.IGNORE_CASE) to "Wi Fi",
        Regex("\\bChatGPT\\b", RegexOption.IGNORE_CASE) to "Chat G P T",
        Regex("\\bGmail\\b", RegexOption.IGNORE_CASE) to "G mail",
        Regex("\\bTikTok\\b", RegexOption.IGNORE_CASE) to "Tik Tok",
        Regex("\\beToro\\b", RegexOption.IGNORE_CASE) to "e Toro",
        Regex("\\bS23\\+", RegexOption.IGNORE_CASE) to "S 23 Plus",
        Regex("\\bAI\\b") to "A I",
        Regex("\\bOK\\b") to "okay",
    )

    private val ES_SPEECH_RULES = listOf(
        Regex("\\bSwype\\b", RegexOption.IGNORE_CASE) to "Suaip",
        Regex("\\bWhatsApp\\b", RegexOption.IGNORE_CASE) to "Guasap",
        Regex("\\bYouTube\\b", RegexOption.IGNORE_CASE) to "Yutub",
        Regex("\\bWi-?Fi\\b", RegexOption.IGNORE_CASE) to "Guifi",
        Regex("\\bBluetooth\\b", RegexOption.IGNORE_CASE) to "Blutuz",
        Regex("\\bChatGPT\\b", RegexOption.IGNORE_CASE) to "Chat ge pe te",
        Regex("\\biPhone\\b", RegexOption.IGNORE_CASE) to "Aifon",
        Regex("\\bGmail\\b", RegexOption.IGNORE_CASE) to "Yimeil",
        Regex("\\bGoogle\\b", RegexOption.IGNORE_CASE) to "Gugel",
        Regex("\\bSpotify\\b", RegexOption.IGNORE_CASE) to "Espótifai",
        Regex("\\bTikTok\\b", RegexOption.IGNORE_CASE) to "Tic Toc",
        Regex("\\beToro\\b", RegexOption.IGNORE_CASE) to "e Toro",
        Regex("\\bS23\\+", RegexOption.IGNORE_CASE) to "S 23 Plus",
        Regex("\\bClaude\\b", RegexOption.IGNORE_CASE) to "Clod",
        Regex("\\bGrok\\b", RegexOption.IGNORE_CASE) to "Groc",
        Regex("\\bDraven\\b", RegexOption.IGNORE_CASE) to "Dreiven",
        Regex("\\bCursor\\b", RegexOption.IGNORE_CASE) to "Cúrsor",
        Regex("\\bInstagram\\b", RegexOption.IGNORE_CASE) to "Ínstagram",
        Regex("\\bSamsung\\b", RegexOption.IGNORE_CASE) to "Sámsung",
        Regex("\\bAndroid\\b", RegexOption.IGNORE_CASE) to "Ándroid",
        Regex("\\bAI\\b") to "I A",
        Regex("\\bOK\\b") to "okey",
    )

    /** 16-bit PCM to floats in [-1, 1]. */
    fun toFloat(pcm: ShortArray, n: Int = pcm.size): FloatArray = FloatArray(n) { pcm[it] / 32768f }
}
