package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NameVariantsTest {
    private val common = listOf("open", "scroll", "search", "back", "home", "whatsapp", "instagram", "youtube", "settings", "abre",
        "busca", "tap", "type", "go", "please", "down", "up", "chrome", "google", "spotify", "maps", "toca", "escribe", "baja", "sube",
        "inicio", "atrás", "play", "music", "camera", "photos", "weather", "turn on the lights", "what is the weather", "seven", "heaven",
        "eleven", "driving", "travel", "given", "service", "over", "the", "hello", "thanks")

    @Test fun dravenSoundAlikes() {
        for (h in listOf("raven", "draven", "the raven", "brave in", "drave in", "dravin", "draven's", "hey raven", "Draven",
                "dray van", "drive in", "driven", "okay drave in please", "hey draven open chrome", "trav en")) {
            assertTrue(h, NameVariants.matches(h, "Draven"))
        }
        assertTrue(NameVariants.matches("raven", "Mini Draven"))
    }

    @Test fun noFalsePositivesOnCommonWords() {
        for (name in listOf("Draven", "Claude", "Grok", "Nova", "Jarvis")) for (w in common) {
            assertFalse(name + " ~ " + w, NameVariants.matches(w, name))
        }
    }

    @Test fun otherNames() {
        for (h in listOf("claude", "cloud", "clod", "the claude", "hey claude")) assertTrue(h, NameVariants.matches(h, "Claude"))
        for (h in listOf("grok", "grock", "hey grok")) assertTrue(h, NameVariants.matches(h, "Grok"))
        for (h in listOf("nova", "noba", "ok nova")) assertTrue(h, NameVariants.matches(h, "Nova"))
        for (h in listOf("jarvis", "jervis", "hey jarvis")) assertTrue(h, NameVariants.matches(h, "Jarvis"))
        assertFalse(NameVariants.matches("service", "Jarvis"))
        assertFalse(NameVariants.matches("anything", ""))
    }

    @Test fun variantsList() {
        val v = NameVariants.variants("Draven")
        for (x in listOf("draven", "raven", "the raven", "hey draven", "ok draven", "oye draven", "brave in", "drave in", "drive in",
                "dray van", "traven", "drafen", "dravin")) assertTrue(x + " in " + v, x in v)
        assertTrue(NameVariants.variants("Claude").contains("the claude"))
        assertTrue(NameVariants.variants("").isEmpty())
    }

    @Test fun stripName() {
        assertEquals("open WhatsApp", NameVariants.strip("the raven open WhatsApp", "Draven"))
        assertEquals("scroll Instagram", NameVariants.strip("brave in, scroll Instagram", "Draven"))
        assertEquals("open Chrome", NameVariants.strip("Hey Draven, open Chrome", "Draven"))
        assertEquals("abre WhatsApp", NameVariants.strip("oye draven abre WhatsApp", "Draven"))
        assertEquals("", NameVariants.strip("raven?", "Draven"))
        assertEquals("", NameVariants.strip("hey cloud", "Claude"))
        assertEquals("open the settings", NameVariants.strip("open the settings", "Draven"))
        assertEquals("seven apples", NameVariants.strip("seven apples", "Draven"))
        assertEquals("open WhatsApp", NameVariants.stripTrailing("open WhatsApp Draven", "Draven"))
        assertEquals("open WhatsApp", NameVariants.stripTrailing("open WhatsApp", "Draven"))
    }

    @Test fun wakeReliabilityHandlesWhisperTagsSpanishFillersAndShortAiNames() {
        assertTrue(NameVariants.matches("[Music] Hey Draven", "Draven"))
        assertEquals("open Chrome", NameVariants.strip("[Music] Hey Draven, open Chrome", "Draven"))
        assertEquals("abre WhatsApp", NameVariants.strip("oye mira Draven abre WhatsApp", "Draven"))
        assertTrue(NameVariants.matches("dreiven abre spotify", "Draven"))
        assertTrue(NameVariants.matches("draben", "Draven"))
        for (h in listOf("grog", "croc", "brock", "grok's")) assertTrue(h, NameVariants.matches(h, "Grok"))
        for (h in listOf("clawed", "claud", "claude's")) assertTrue(h, NameVariants.matches(h, "Claude"))
    }

    @Test fun wiredIntoMiniCall() {
        assertTrue(MiniCall.heardName("the raven", "Draven"))
        assertTrue(MiniCall.heardName("brave in scroll Instagram", "Draven"))
        assertFalse(MiniCall.heardName("turn on the lights", "Draven"))
        assertFalse(MiniCall.heardName("open seven apps", "Draven"))
        assertEquals("open whatsapp", MiniCall.requestAfterName("the raven open WhatsApp", "Draven"))
        assertEquals("scroll instagram", MiniCall.requestAfterName("brave in, scroll Instagram", "Draven"))
        assertEquals("", MiniCall.requestAfterName("hey raven", "Draven"))
    }
}
