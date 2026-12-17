package com.draven.phonecontroller

/**
 * Pure helpers for the voice conversation with the mini agent (MiniCallActivity) and the wake name.
 * The mini is the default: saying the connected bot's name opens the conversation with the mini in Swype.
 */
object MiniCall {
    private val FILLERS = setOf("hey", "ok", "okay", "hi", "hello", "hola", "oye", "ey")
    private val HANGUP = setOf(
        "bye", "goodbye", "bye bye", "hang up", "end call", "end the call", "stop call", "stop the call",
        "that's all", "thats all", "adiós", "adios", "chao", "chau", "cuelga", "colgar", "terminar llamada",
        "fin de la llamada", "hasta luego",
    )
    private val HANGUP_WORDS = setOf("adiós", "adios", "bye", "goodbye", "chao", "chau", "cuelga")

    fun words(s: String): List<String> =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N}' ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    /** The user ends the conversation. */
    fun isHangup(text: String): Boolean {
        val w = words(text)
        val t = w.joinToString(" ")
        return t in HANGUP || (w.size <= 3 && w.any { it in HANGUP_WORDS })
    }

    /** Small talk the mini answers by itself, at once, without touching the phone or the bot. Null otherwise. */
    fun smallTalk(text: String, mini: String, bot: String): String? {
        val t = words(text).joinToString(" ")
        val w = words(text).toSet()
        return when {
            t.isEmpty() -> null
            w.any { it in setOf("hello", "hi", "hola", "hey") } && w.size <= 3 -> "Hi, I'm here."
            t.contains("how are you") || t.contains("cómo estás") || t.contains("como estas") || t.contains("qué tal") || t.contains("que tal") ->
                "I'm good, ready. What should I do?"
            t.contains("who are you") || t.contains("your name") || t.contains("quién eres") || t.contains("quien eres") || t.contains("cómo te llamas") ->
                "I'm " + mini + ". I live on this phone and do small things myself. For big things I call " + bot + "."
            t.contains("thank") || w.any { it in setOf("gracias") } -> "You're welcome."
            t.contains("what can you do") || t.contains("qué puedes hacer") || t.contains("que puedes hacer") ->
                "I can tap, type, scroll, go back or home, open apps, read the screen, and run skills " + bot + " taught me."
            t.contains("instructions") || t.contains("instrucciones") || t.contains("your profile") -> "PROFILE"
            t in setOf("are you there", "estás ahí", "estas ahi", "me oyes") -> "Yes, I'm here."
            else -> null
        }
    }

    /** Did this utterance say the wake name (exact words, or a sound-alike from the recognizer, see [NameVariants])? */
    fun heardName(text: String, name: String): Boolean {
        val target = WakeMatcher.words(name)
        if (target.isEmpty()) return false
        if (words(text).windowed(target.size).any { it == target }) return true
        return NameVariants.matches(text, name)
    }

    /**
     * What was asked besides the name: "Hey Draven, open Chrome" -> "open chrome", "the raven open WhatsApp" ->
     * "open whatsapp". Empty when only the name (plus hey/ok) was said, so the conversation just starts and waits.
     */
    fun requestAfterName(text: String, name: String): String {
        val target = WakeMatcher.words(name)
        val w = words(text).toMutableList()
        if (target.isNotEmpty()) {
            var i = 0
            var found = false
            while (i + target.size <= w.size) {
                if (w.subList(i, i + target.size) == target) { repeat(target.size) { w.removeAt(i) }; found = true; break }
                i++
            }
            if (!found) {
                val s = NameVariants.strip(w.joinToString(" "), name)
                if (s != w.joinToString(" ")) return words(s).filter { it !in FILLERS }.joinToString(" ")
            }
        }
        return w.filter { it !in FILLERS }.joinToString(" ")
    }

    /** Short spoken reply for what the mini did with a request. */
    fun reply(outcome: String, result: String, bot: String, connected: Boolean, lang: String = "en"): String = when (outcome) {
        "running" -> {
            val r = result.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()
            when {
                result.startsWith("✓") || r.isBlank() -> "Done."
                else -> r.take(160)
            }
        }
        "busy" -> "I'm busy with another task. Try again in a moment."
        "for_bot" -> if (lang == "es") {
                if (connected) "Eso es algo grande, así que se lo mandé a " + bot + "."
                else "Eso es algo grande. Lo guardé para " + bot + " y se lo mando cuando se conecte."
            } else if (connected) "That's a big one, so I sent it to " + bot + "."
            else "That's a big one. I kept it for " + bot + " and will send it when " + bot + " connects."
        "no_controller" -> "Turn on Swype in Accessibility first, so I can tap for you."
        else -> "I didn't understand that."
    }
}
