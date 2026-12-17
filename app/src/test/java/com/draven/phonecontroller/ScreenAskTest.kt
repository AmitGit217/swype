package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAskTest {
    private val mini = "Mini Draven"
    private val bot = "Draven"

    private val screenAsks = listOf(
        // The two lines from Amit's screenshot.
        "Kenia screen",
        "Can you see my screen",
        "Can you see my screen?",
        "can you see the screen",
        "Kenya screen",
        "what's on my screen",
        "whats on the screen",
        "What is on my screen?",
        "read the screen",
        "read my screen",
        "look at my screen",
        "can you look at my screen",
        "tell me what's on the screen",
        "what do you see",
        "my screen",
        "ves mi pantalla",
        "¿Ves mi pantalla?",
        "puedes ver mi pantalla",
        "qué hay en la pantalla",
        "que hay en mi pantalla",
        "lee la pantalla",
        "léeme la pantalla",
        "mira la pantalla",
        "¿qué ves?",
    )

    @Test fun detectsScreenQuestions() {
        for (q in screenAsks) assertTrue(q, ScreenAsk.isScreenQuestion(q))
    }

    @Test fun notScreenQuestions() {
        for (q in listOf("go to home screen", "home screen", "take a screenshot", "open chrome", "how are you",
                "search google for screen protectors", "Kenia", "screen brightness", "turn off the screen")) {
            assertFalse(q, ScreenAsk.isScreenQuestion(q))
        }
    }

    @Test fun screenshotLinesReadTheScreen() {
        for (q in listOf("Kenia screen", "Can you see my screen")) {
            val o = MiniTalk().respond(q, mini, bot, false)
            assertEquals(q, MiniTalk.Kind.COMMAND, o.kind)
            assertEquals(q, "read_screen", o.action)
        }
    }

    @Test fun allScreenPhrasingsReadTheScreen() {
        for (q in screenAsks) {
            val o = MiniTalk().respond(q, mini, bot, false)
            assertEquals(q, MiniTalk.Kind.COMMAND, o.kind)
            assertEquals(q, "read_screen", o.action)
        }
        assertEquals("es", MiniTalk().respond("¿Ves mi pantalla?", mini, bot, false).lang)
    }

    @Test fun realQuestionsNeverGetFiller() {
        val filler = listOf("listening", "tell me more", "what would you like to do", "te escucho", "qué te gustaría", "cuéntame", "what else", "go on")
        for (q in listOf("Kenia screen", "Can you see my screen", "do you know where I am", "can you help me with my homework",
                "what is my name", "puedes ayudarme con algo raro", "hmm okay whatever", "banana phone maybe later")) {
            val o = MiniTalk().respond(q, mini, bot, false)
            for (f in filler) assertFalse(q + " -> " + o.say, o.say.lowercase().contains(f))
        }
    }

    @Test fun unknownQuestionOffersASearchInsteadOfADeadEnd() {
        val o = MiniTalk().respond("do you know where I am", mini, bot, false)
        assertEquals(MiniTalk.Kind.CHAT, o.kind)
        assertEquals("clarify", o.intent)
        assertTrue(o.say, o.say.endsWith("Google?"))
        assertEquals(MiniTalk.Kind.MODEL, MiniTalk().respond("do you know where I am", mini, bot, false, modelReady = true).kind)
        assertEquals(MiniTalk.Kind.BIG, MiniTalk().respond("do you know where I am", mini, bot, false, aiConnected = true).kind)
    }

    @Test fun openAppAndBattery() {
        for (q in listOf("what app is open", "which app am I in", "qué app está abierta")) {
            assertEquals(q, "open_app", MiniTalk().respond(q, mini, bot, false).action)
        }
        for (q in listOf("what's my battery", "battery level", "cuánta batería tengo")) {
            assertEquals(q, "battery", MiniTalk().respond(q, mini, bot, false).action)
        }
        assertEquals("open chrome", run { val o = MiniTalk().respond("open chrome", mini, bot, true); if (o.kind == MiniTalk.Kind.COMMAND) "open chrome" else "" })
    }

    @Test fun searchesStillSearches() {
        val o = MiniTalk().respond("Can you Search en Google Chrome baud penguince", mini, bot, false)
        assertEquals(MiniTalk.Kind.COMMAND, o.kind)
        assertEquals("search", o.action)
    }

    @Test fun summaryIsShortAndDeduped() {
        val s = ScreenAsk.summarize(listOf("Mini Draven", "Mini Draven", "Hi, I'm Mini Draven. I'm here.", "", "(nothing readable)", "You: Kenia screen"))
        assertEquals("Mini Draven, Hi, I'm Mini Draven. I'm here., You: Kenia screen", s)
        val long = ScreenAsk.summarize((1..100).map { "line number " + it })
        assertTrue(long.length <= 320)
    }
}
