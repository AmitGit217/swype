package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniTalkTest {
    private val mini = "Mini Draven"
    private val bot = "Draven"
    private fun MiniTalk.say(t: String, run: Boolean = false) = respond(t, mini, bot, run)

    @Test fun screenshotConversationStaysOnPhone() {
        val c = MiniTalk()
        val how = c.say("How are you")
        assertEquals(MiniTalk.Kind.CHAT, how.kind)
        assertFalse(how.say.contains("What should I do"))
        val hello = c.say("Hello")
        assertEquals(MiniTalk.Kind.CHAT, hello.kind)
        val id = c.say("So You de Mini Raven")
        assertEquals(MiniTalk.Kind.CHAT, id.kind)
        assertTrue(id.say.contains("Mini Draven"))
        assertFalse(id.say.contains("big one"))
    }

    @Test fun identityWithSpeechMistakes() {
        for (q in listOf("are you mini", "are you mini draven", "so are you mini draven", "are you the mini raven",
                "is this mini driven", "you mini darvin?", "who are you", "what's your name", "¿eres el mini draven?",
                "quién eres", "cómo te llamas", "eres mini raven")) {
            val o = MiniTalk().say(q)
            assertEquals(q, MiniTalk.Kind.CHAT, o.kind)
            assertTrue(q, o.say.contains("Mini Draven"))
        }
    }

    @Test fun nameSoundsLike() {
        val c = MiniTalk()
        for (w in listOf("draven", "raven", "driven", "darvin", "darwin", "dravin")) assertTrue(w, c.nameLike(w, "Draven"))
        assertFalse(c.nameLike("chrome", "Draven"))
        assertFalse(c.nameLike("phone", "Draven"))
    }

    @Test fun bigRequestsGoToBot() {
        for (q in listOf("write me an email to my landlord", "research the best flamenco guitars", "summarize this article",
                "what's the weather tomorrow", "translate this to Spanish", "escríbeme un correo", "investiga sobre SEO",
                "tell me about the history of Sevilla")) {
            assertEquals(q, MiniTalk.Kind.BIG, MiniTalk().say(q).kind)
        }
    }

    @Test fun phoneCommandsStayCommands() {
        assertEquals(MiniTalk.Kind.COMMAND, MiniTalk().say("open chrome", run = true).kind)
        assertEquals(MiniTalk.Kind.COMMAND, MiniTalk().say("write hello", run = true).kind)
    }

    @Test fun unclearSmallTalkStaysLocal() {
        for (q in listOf("hmm okay whatever", "banana phone maybe later", "I was thinking", "pues nada", "well you know")) {
            assertEquals(q, MiniTalk.Kind.CHAT, MiniTalk().say(q).kind)
        }
    }

    @Test fun followUpsUseHistory() {
        val c = MiniTalk()
        c.say("who are you")
        val rep = c.say("repeat that")
        assertEquals(MiniTalk.Kind.CHAT, rep.kind)
        assertTrue(rep.say.contains("Mini Draven"))
        val c2 = MiniTalk()
        c2.say("how are you")
        val andYou = c2.say("and you?")
        assertEquals(MiniTalk.Kind.CHAT, andYou.kind)
        assertTrue(c2.history().size == 2)
        val c3 = MiniTalk()
        c3.say("do you know my name")
        assertTrue(c3.say("I'm Amit").say.contains("Amit"))
    }

    @Test fun languageFollowsUser() {
        assertEquals("es", MiniTalk().say("Hola, ¿cómo estás?").lang)
        assertEquals("en", MiniTalk().say("How are you").lang)
        val es = MiniTalk().say("¿Quién eres?")
        assertTrue(es.say.contains("soy"))
        val c = MiniTalk()
        c.say("hola")
        assertEquals("es", c.say("ok").lang)
        assertEquals(MiniTalk.Kind.BIG, MiniTalk().say("investiga sobre flamenco").kind)
        assertEquals("es", MiniTalk().say("investiga sobre flamenco").lang)
    }

    @Test fun repliesVary() {
        val a = MiniTalk().say("how are you").say
        val b = MiniTalk(1).say("how are you").say
        assertNotEquals(a, b)
    }

    @Test fun hangup() {
        val o = MiniTalk().say("adiós")
        assertEquals(MiniTalk.Kind.HANGUP, o.kind)
        assertTrue(o.hangup)
    }

    @Test fun timeAnsweredLocally() {
        val cal = java.util.Calendar.getInstance().apply { set(java.util.Calendar.HOUR_OF_DAY, 15); set(java.util.Calendar.MINUTE, 5) }
        val o = MiniTalk().respond("what time is it", mini, bot, false, now = cal)
        assertEquals(MiniTalk.Kind.CHAT, o.kind)
        assertEquals("It's 3:05 PM.", o.say)
    }
}
