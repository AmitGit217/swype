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

    // ---------- never a dead end ----------

    private val normal = listOf("Can you scroll Instagram", "scroll en Instagram", "open WhatsApp and scroll", "abre WhatsApp y baja",
        "abre WhatsApp", "open the WhatsApp app please", "go back", "vuelve atrás", "home", "ve al inicio", "scroll up", "sube",
        "search for flamenco on YouTube", "busca flamenco en YouTube", "play flamenco on YouTube", "tap Settings", "toca Ajustes",
        "type hello", "escribe hola", "search penguins", "the raven open WhatsApp", "brave in, scroll Instagram", "raven?",
        "what's the capital of Peru", "dime algo bonito", "hmm okay whatever", "can you do the thing", "quiero ver fotos de gatos",
        "do you know where I am", "puedes ayudarme")

    @Test fun neverDeadEnds() {
        for (model in listOf(false, true)) for (ai in listOf(false, true)) for (q in normal) {
            val o = MiniTalk().respond(q, mini, bot, false, modelReady = model, aiConnected = ai)
            for (bad in listOf("didn't understand", "No entendí", "can't answer that one", "no la puedo responder")) {
                assertFalse(q + " -> " + o.say, o.say.contains(bad, ignoreCase = true))
            }
            if (o.kind == MiniTalk.Kind.CHAT) assertTrue(q + " -> empty reply", o.say.isNotBlank())
        }
    }

    @Test fun naturalCommandsAreCommands() {
        for (q in normal.take(20)) {
            val o = MiniTalk().say(q)
            assertEquals(q, MiniTalk.Kind.COMMAND, o.kind)
            if (o.action.isEmpty()) {
                val p = Planner.plan(o.script)
                assertTrue(q + " -> " + o.script, p.isNotEmpty() && p.none { it is Step.NeedsModel })
            }
        }
        assertEquals("open Instagram, scroll down", MiniTalk().say("Can you scroll Instagram").script)
        val yt = MiniTalk().say("busca flamenco en YouTube")
        assertEquals("app_search", yt.intent)
        assertEquals(listOf(Step.Search("flamenco", false, "YouTube")), Planner.plan(yt.script))
        // Plain searches are still the local Google search action.
        assertEquals("search", MiniTalk().say("search penguins").action)
    }

    @Test fun misheardWakeNameIsDropped() {
        val a = MiniTalk().say("the raven open WhatsApp")
        assertEquals(MiniTalk.Kind.COMMAND, a.kind)
        assertEquals(listOf(Step.Open("WhatsApp")), Planner.plan(a.script))
        val b = MiniTalk().say("brave in, scroll Instagram")
        assertEquals(MiniTalk.Kind.COMMAND, b.kind)
        assertEquals(listOf(Step.Open("Instagram"), Step.Scroll(true)), Planner.plan(b.script))
        val c = MiniTalk().say("open WhatsApp Draven")
        assertEquals(MiniTalk.Kind.COMMAND, c.kind)
        assertEquals(listOf(Step.Open("WhatsApp")), Planner.plan(c.script))
        for (q in listOf("raven?", "Draven", "hey raven", "the raven")) {
            val o = MiniTalk().say(q)
            assertEquals(q, MiniTalk.Kind.CHAT, o.kind)
            assertEquals(q, "name_only", o.intent)
            assertTrue(q + " -> " + o.say, o.say.startsWith("Yes") || o.say.startsWith("Hi"))
        }
        val es = MiniTalk().also { it.say("hola") }.say("oye draven")
        assertEquals("name_only", es.intent)
        assertTrue(es.say, es.say.startsWith("¿Sí?") || es.say.startsWith("Sí") || es.say.startsWith("Aquí"))
    }

    @Test fun unplacedGoesToModelThenAiThenOneQuestion() {
        val q = "can you do the thing"
        assertEquals(MiniTalk.Kind.MODEL, MiniTalk().respond(q, mini, bot, false, modelReady = true).kind)
        assertEquals(MiniTalk.Kind.MODEL, MiniTalk().respond(q, mini, bot, false, modelReady = true, aiConnected = true).kind)
        assertEquals(MiniTalk.Kind.BIG, MiniTalk().respond(q, mini, bot, false, aiConnected = true).kind)
        val o = MiniTalk().say(q)
        assertEquals(MiniTalk.Kind.CHAT, o.kind)
        assertEquals("clarify", o.intent)
        assertTrue(o.say, o.say.endsWith("?"))
        val es = MiniTalk().say("dime algo bonito")
        assertEquals("clarify", es.intent)
        assertTrue(es.say, es.say.startsWith("¿"))
        // Commands still win over the model; chat rules still answer first.
        assertEquals(MiniTalk.Kind.COMMAND, MiniTalk().respond("scroll Instagram", mini, bot, false, modelReady = true).kind)
        assertEquals(MiniTalk.Kind.CHAT, MiniTalk().respond("how are you", mini, bot, false, modelReady = true).kind)
    }

    @Test fun yesAfterSearchOfferSearches() {
        val c2 = MiniTalk()
        val ask = c2.say("do you know where I am")
        assertEquals("clarify", ask.intent)
        val yes = c2.say("yes")
        assertEquals(MiniTalk.Kind.COMMAND, yes.kind)
        assertEquals("search", yes.action)
        assertEquals("do you know where I am", yes.arg)
    }

    // ---------- 0.3.11: the conversation keeps its thread ----------

    @Test fun keepsASlidingWindowOfRecentTurns() {
        val t = MiniTalk()
        for (i in 1..12) t.respond("how are you number " + i, "Mini Draven", "Draven", false)
        val h = t.history()
        assertEquals(MiniTalk.MAX_TURNS, h.size)
        assertTrue(MiniTalk.MAX_TURNS in 6..8)
        assertTrue(h.last().startsWith("how are you number 12"))
        assertFalse(h.any { it.startsWith("how are you number 1 ") })
    }

    @Test fun remembersWhatWasReallySaidBack() {
        val t = MiniTalk()
        t.respond("open WhatsApp", "Mini Draven", "Draven", true)
        t.noteReply("There you go.")
        assertEquals("open WhatsApp -> There you go.", t.history().last())
        MiniTalk().noteReply("nothing to attach to")     // no turn yet: harmless
    }
}
