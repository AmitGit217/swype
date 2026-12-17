package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTextTest {
    @Test fun splitsSentencesForStreaming() {
        val s = VoiceText.sentences("Opening WhatsApp now. Then I'll scroll down! Anything else?")
        assertEquals(listOf("Opening WhatsApp now.", "Then I'll scroll down!", "Anything else?"), s)
    }

    @Test fun keepsNumbersAndAbbreviationsTogether() {
        val s = VoiceText.sentences("The battery is at 3.5 volts, Dr. Smith said so. Okay.")
        assertEquals(2, s.size)
        assertTrue(s[0].contains("3.5 volts") && s[0].contains("Dr. Smith"))
    }

    @Test fun foldsTinyPiecesIntoTheNextSentence() {
        val s = VoiceText.sentences("Vale. Abro YouTube y busco flamenco.")
        assertEquals(listOf("Vale. Abro YouTube y busco flamenco."), s)
    }

    @Test fun cutsVeryLongSentencesAtCommas() {
        val long = (1..30).joinToString(", ") { "item number $it" } + "."
        val s = VoiceText.sentences(long)
        assertTrue(s.size > 1)
        assertTrue(s.all { it.length <= 181 })
        assertEquals(MiniCall.words(long), MiniCall.words(s.joinToString(" ")))
    }

    @Test fun emptyTextHasNoSentences() {
        assertTrue(VoiceText.sentences("   ").isEmpty())
        assertEquals(listOf("No punctuation at all"), VoiceText.sentences("No punctuation at all"))
    }

    @Test fun whisperLanguageTags() {
        assertEquals("es", VoiceText.lang("<|es|>"))
        assertEquals("es", VoiceText.lang("es"))
        assertEquals("en", VoiceText.lang("en"))
        assertEquals("", VoiceText.lang("pt"))
        assertEquals("", VoiceText.lang(null))
    }

    @Test fun dropsWhisperHallucinations() {
        assertTrue(VoiceText.isHallucination("Subtítulos realizados por la comunidad de Amara.org"))
        assertTrue(VoiceText.isHallucination("Thanks for watching!"))
        assertTrue(VoiceText.isHallucination("..."))
        assertTrue(VoiceText.isHallucination("you you you you"))
        assertFalse(VoiceText.isHallucination("Can you scroll Instagram"))
        assertFalse(VoiceText.isHallucination("Gracias"))
        assertFalse(VoiceText.isHallucination("Thank you"))
        assertFalse(VoiceText.isHallucination("bye"))
        assertFalse(VoiceText.isHallucination("abre WhatsApp"))
    }

    @Test fun cleansSoundTags() {
        assertEquals("open chrome", VoiceText.clean("[Music] open chrome ♪"))
        assertEquals("abre YouTube", VoiceText.clean("(risas) abre  YouTube"))
    }

    @Test fun pcmToFloat() {
        val f = VoiceText.toFloat(shortArrayOf(0, 16384, -32768), 3)
        assertEquals(0f, f[0], 0f); assertEquals(0.5f, f[1], 1e-6f); assertEquals(-1f, f[2], 0f)
    }

    @Test fun preTtsNormalizesMixedLanguageNamesAndSymbols() {
        assertEquals("Opening Whats App on Swipe", VoiceText.forSpeech("Opening WhatsApp on Swype", "en"))
        assertEquals("Abriendo Guasap en Suaip", VoiceText.forSpeech("Abriendo WhatsApp en Swype", "es"))
        assertEquals("Poniendo Yutub con Guifi y Blutuz", VoiceText.forSpeech("Poniendo YouTube con Wi-Fi y Bluetooth", "es"))
        assertEquals("Chat G P T on S 23 Plus", VoiceText.forSpeech("ChatGPT on S23+", "en"))
        assertEquals("55 euros and 85 percent at 22 degrees", VoiceText.forSpeech("€55 & 85% at 22°C", "en"))
        assertEquals("55 euros y 85 por ciento a 22 grados", VoiceText.forSpeech("55€ & 85% a 22°C", "es"))
        assertEquals("Hello friend, how are you?", VoiceText.forSpeech("Hello friend, how are you?", "en"))
    }
}
