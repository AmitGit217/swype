package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NaturalCommandsTest {
    private val openScroll = listOf(Step.Open("Instagram"), Step.Scroll(true))

    private fun runnable(task: String): List<Step> {
        val p = Planner.plan(task)
        assertTrue(task + " -> " + p, p.isNotEmpty() && p.none { it is Step.NeedsModel })
        assertEquals(task, p, PhoneCommands.command(task))
        val brain = RuleBrain.plan(task, emptyList())
        assertTrue(task, brain is MiniPlan.Run)
        assertEquals(task, p, Planner.plan((brain as MiniPlan.Run).script))
        return p
    }

    @Test fun scrollAnApp() {
        for (q in listOf("Can you scroll Instagram", "scroll en Instagram", "scroll Instagram", "scroll down on Instagram",
                "desliza en Instagram", "could you please scroll through my Instagram feed", "puedes scroll en Instagram por favor",
                "scroll Instagram down", "scroll in insta", "oye, scroll en Instagram")) {
            assertEquals(q, openScroll, runnable(q))
        }
        assertEquals(listOf(Step.Open("Instagram"), Step.Scroll(false)), runnable("scroll up on Instagram"))
        assertEquals(listOf(Step.Open("TikTok"), Step.Scroll(true)), runnable("scroll tik tok"))
    }

    @Test fun openAndThenSplitOnlyWhenBothAreCommands() {
        assertEquals(listOf(Step.Open("WhatsApp"), Step.Scroll(true)), runnable("open WhatsApp and scroll"))
        assertEquals(listOf(Step.Open("WhatsApp"), Step.Scroll(true)), runnable("abre WhatsApp y baja"))
        assertEquals(listOf(Step.Open("WhatsApp"), Step.Scroll(false)), runnable("abre WhatsApp y sube"))
        assertEquals(listOf(Step.Back, Step.Home), runnable("go back and go home"))
        assertEquals(listOf(Step.Open("Settings"), Step.Tap("Wi-Fi")), runnable("open Settings and tap Wi-Fi"))
        assertEquals(listOf(Step.Open("Tom and Jerry")), runnable("open Tom and Jerry"))
        assertEquals(listOf(Step.Type("hello and scroll", null)), runnable("type hello and scroll"))
        assertEquals(listOf(Step.Type("fish and chips", null), Step.Back), runnable("type \"fish and chips\" and go back"))
    }

    @Test fun simpleCommandsEnglishAndSpanish() {
        assertEquals(listOf(Step.Open("WhatsApp")), runnable("abre WhatsApp"))
        assertEquals(listOf(Step.Open("WhatsApp")), runnable("open the WhatsApp app please"))
        assertEquals(listOf(Step.Open("WhatsApp")), runnable("open whats app"))
        assertEquals(listOf(Step.Open("WhatsApp")), runnable("go to WhatsApp"))
        assertEquals(listOf(Step.Open("Instagram")), runnable("ve a Instagram"))
        assertEquals(listOf(Step.Back), runnable("go back"))
        assertEquals(listOf(Step.Back), runnable("vuelve atrás"))
        assertEquals(listOf(Step.Back), runnable("regresa por favor"))
        assertEquals(listOf(Step.Home), runnable("home"))
        assertEquals(listOf(Step.Home), runnable("ve al inicio"))
        assertEquals(listOf(Step.Home), runnable("take me home"))
        assertEquals(listOf(Step.Scroll(false)), runnable("scroll up"))
        assertEquals(listOf(Step.Scroll(false)), runnable("sube"))
        assertEquals(listOf(Step.Scroll(true)), runnable("baja un poco"))
        assertEquals(listOf(Step.Scroll(true)), runnable("scroll down a bit"))
        assertEquals(listOf(Step.Tap("Settings")), runnable("tap Settings"))
        assertEquals(listOf(Step.Tap("Ajustes")), runnable("toca Ajustes"))
        assertEquals(listOf(Step.Tap("Ajustes")), runnable("puedes toca en Ajustes"))
        assertEquals(listOf(Step.Type("hello", null)), runnable("type hello"))
        assertEquals(listOf(Step.Type("hola", null)), runnable("escribe hola"))
        assertEquals(listOf(Step.Open("Ajustes")), runnable("abre Ajustes"))
    }

    @Test fun searchInsideAnApp() {
        val yt = listOf(Step.Search("flamenco", false, "YouTube"))
        for (q in listOf("search for flamenco on YouTube", "busca flamenco en YouTube", "play flamenco on YouTube",
                "pon flamenco en YouTube", "can you search flamenco on you tube please", "search YouTube for flamenco",
                "busca en YouTube flamenco", "open YouTube and search flamenco", "open YouTube, search flamenco")) {
            assertEquals(q, yt, runnable(q))
        }
        assertEquals(listOf(Step.Search("tapas", false, "Maps")), runnable("search tapas on Google Maps"))
        assertEquals(listOf(Step.Search("Rosalía", false, "Spotify")), runnable("play Rosalía on Spotify"))
        // Plain searches stay Google web searches.
        assertEquals(listOf(Step.Search("flamenco", false)), runnable("search flamenco on Google"))
        assertEquals(listOf(Step.Search("flamenco", false)), runnable("search flamenco"))
        assertEquals(listOf(Step.Search("cats and dogs", false)), runnable("search cats and dogs"))
        assertEquals("", Step.Search("x").app)
    }

    @Test fun directSearchLinks() {
        assertEquals("https://www.youtube.com/results?search_query=flamenco+gitano", AppSearch.direct("YouTube", "flamenco gitano")!!.uri)
        assertEquals("spotify:search:flamenco%20gitano", AppSearch.direct("spotify", "flamenco gitano")!!.uri)
        assertEquals("geo:0,0?q=tapas", AppSearch.direct("Maps", "tapas")!!.uri)
        assertEquals("market://search?q=swype", AppSearch.direct("Play Store", "swype")!!.uri)
        assertTrue(AppSearch.direct("Amazon", "guitar")!!.uri.startsWith("https://www.amazon."))
        assertNull(AppSearch.direct("WhatsApp", "mom"))
        assertEquals("Search YouTube for \"flamenco\"", Step.Search("flamenco", false, "YouTube").describe())
    }

    @Test fun notCommands() {
        for (q in listOf("book me a table for two tonight", "I was thinking", "banana phone maybe later", "baja el volumen",
                "how are you", "go to sleep", "what is the weather")) {
            assertNull(q, PhoneCommands.natural(q))
        }
        assertTrue(Planner.plan("open WhatsApp, reply nicely to everyone").any { it is Step.NeedsModel })
    }

    /** What Whisper really produced for "Abre WhatsApp y baja" in a host check of the offline voice engine. */
    @Test fun whisperConjugationsOfAbre() {
        assertEquals(listOf(Step.Open("WhatsApp"), Step.Scroll(true)), runnable("abren WhatsApp y baja"))
        assertEquals(listOf<Step>(Step.Open("YouTube")), runnable("abra YouTube"))
    }
}
