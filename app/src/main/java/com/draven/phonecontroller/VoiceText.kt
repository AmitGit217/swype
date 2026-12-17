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
        // Symbols with numbers first ("€55", "55€", "85%", "22°C").
        s = s.replace(Regex("€\\s*(\\d+(?:[.,]\\d+)?)"), "$1 euros")
        s = s.replace(Regex("(\\d+(?:[.,]\\d+)?)\\s*€"), "$1 euros")
        s = s.replace(Regex("(\\d+(?:[.,]\\d+)?)\\s*%"), if (es) "$1 por ciento" else "$1 percent")
        s = s.replace(Regex("(\\d+(?:[.,]\\d+)?)\\s*°\\s*C\\b", RegexOption.IGNORE_CASE), if (es) "$1 grados" else "$1 degrees")
        s = s.replace(Regex("\\s+&\\s+"), if (es) " y " else " and ")
        // Mixed-language app & tech names.
        val rules = if (es) ES_SPEECH_RULES else EN_SPEECH_RULES
        for ((pat, rep) in rules) s = s.replace(pat, rep)
        return s.replace(Regex("\\s+"), " ").trim()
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
        Regex("\\bAI\\b") to "I A",
        Regex("\\bOK\\b") to "okey",
    )

    /** 16-bit PCM to floats in [-1, 1]. */
    fun toFloat(pcm: ShortArray, n: Int = pcm.size): FloatArray = FloatArray(n) { pcm[it] / 32768f }
}
