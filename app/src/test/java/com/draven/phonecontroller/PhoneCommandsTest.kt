package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCommandsTest {
    private val mini = "Mini Draven"
    private val bot = "Draven"

    private fun assertLocalSearch(line: String, query: String) {
        val s = PhoneCommands.search(line)
        assertNotNull(line, s)
        assertEquals(line, query, s!!.query)
        val o = MiniTalk().respond(line, mini, bot, false)
        assertEquals(line, MiniTalk.Kind.COMMAND, o.kind)
        assertEquals(line, "search", o.action)
        assertEquals(line, query, o.arg)
        assertTrue(line, o.say.isBlank())
        assertEquals(line, listOf(Step.Search(query, s.chrome)), Planner.plan(line))
    }

    @Test fun screenshotSearchLinesAreLocalSearches() {
        assertLocalSearch("Can you Search en Google Chrome baud penguince", "baud penguince")
        assertLocalSearch("Can you Search en Google home about pingüinds", "pingüinds")
        assertLocalSearch("Search en Google home evalüteens", "evalüteens")
    }

    @Test fun otherSearchPhrasings() {
        assertEquals("penguins", PhoneCommands.search("search on Google for penguins")!!.query)
        assertEquals("penguins", PhoneCommands.search("search Google Chrome penguins")!!.query)
        assertEquals("pingüinos", PhoneCommands.search("busca en Google pingüinos")!!.query)
        assertEquals("penguins", PhoneCommands.search("search in Chrome penguins")!!.query)
        assertEquals("penguins", PhoneCommands.search("could you please search penguins")!!.query)
        assertEquals("penguins", PhoneCommands.search("google penguins")!!.query)
        assertEquals("", PhoneCommands.search("search on Google")!!.query)
        assertTrue(PhoneCommands.search("search Google Chrome penguins")!!.chrome)
    }

    @Test fun talkIsNotASearch() {
        for (q in listOf("how are you", "I'm searching for my keys", "the search was long", "hello")) assertNull(q, PhoneCommands.search(q))
        assertEquals(MiniTalk.Kind.CHAT, MiniTalk().respond("how are you", mini, bot, false).kind)
    }

    @Test fun politeAndMixedCommands() {
        assertEquals(listOf(Step.Open("Chrome")), Planner.plan("can you open Chrome please"))
        assertEquals(listOf(Step.Open("WhatsApp")), Planner.plan("puedes abrir el WhatsApp"))
        assertEquals(listOf(Step.Back), Planner.plan("could you go back"))
        assertEquals(MiniTalk.Kind.COMMAND, MiniTalk().respond("can you open Chrome", mini, bot, false).kind)
        assertEquals(MiniTalk.Kind.COMMAND, MiniTalk().respond("puedes go back", mini, bot, false).kind)
    }

    @Test fun followUpsAfterSearch() {
        val c = MiniTalk()
        c.respond("Search en Google home evalüteens", mini, bot, false)
        val f = c.respond("and now cats", mini, bot, false)
        assertEquals(MiniTalk.Kind.COMMAND, f.kind)
        assertEquals("search", f.action)
        assertEquals("cats", f.arg)
        val again = c.respond("search again", mini, bot, false)
        assertEquals("cats", again.arg)
        val you = c.respond("and you", mini, bot, false)
        assertEquals(MiniTalk.Kind.CHAT, you.kind)
    }
}
