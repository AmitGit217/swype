package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    private val screen = (0 until 40).map { "[" + it + "] text \"row " + it + "\"" }

    @Test fun unchangedScreenSendsNothing() {
        assertNull(ScreenDiff.diff("com.whatsapp", screen, "com.whatsapp", screen.toList()))
    }

    @Test fun typingIsASmallDeltaThatAppliesBack() {
        val typed = screen.toMutableList().also { it[12] = "[12] field \"Hola ma\"" }
        val d = ScreenDiff.diff("com.whatsapp", screen, "com.whatsapp", typed)!!
        assertEquals("delta", d.getString("mode"))
        assertEquals(1, d.getJSONObject("changed").length())
        assertEquals(typed, ScreenDiff.apply(screen, d))
    }

    @Test fun shorterAndLongerScreensApplyBack() {
        val shorter = screen.take(35).toMutableList().also { it[3] = "[3] button \"Send\"" }
        assertEquals(shorter, ScreenDiff.apply(screen, ScreenDiff.diff("a", screen, "a", shorter)!!))
        val longer = screen + listOf("[40] text \"new\"", "[41] text \"newer\"")
        assertEquals(longer, ScreenDiff.apply(screen, ScreenDiff.diff("a", screen, "a", longer)!!))
    }

    @Test fun newAppOrBigChangeSendsTheFullScreen() {
        assertEquals("full", ScreenDiff.diff("com.android.launcher", screen, "com.whatsapp", screen)!!.getString("mode"))
        assertEquals("full", ScreenDiff.diff(null, null, "com.whatsapp", screen)!!.getString("mode"))
        val other = screen.map { it + "!" }
        val d = ScreenDiff.diff("a", screen, "a", other)!!
        assertEquals("full", d.getString("mode"))
        assertEquals(other, ScreenDiff.apply(screen, d))
    }

    @Test fun throttleSpacesEventsAndCapsTheDay() {
        val t = EventThrottle(2000, 3)
        val day = 1_000L * 86_400_000L
        assertEquals(0L, t.delayFor(day))
        t.sent(day)
        assertEquals(2000L, t.delayFor(day))
        assertEquals(500L, t.delayFor(day + 1500))
        t.sent(day + 2000); t.sent(day + 4000)
        assertNull(t.delayFor(day + 9000)) // budget used up
        assertEquals(0L, t.delayFor(day + 86_400_000L)) // next day resets
        t.minIntervalMs = 150; t.dailyCap = Int.MAX_VALUE // direct link
        t.sent(day + 86_400_000L)
        assertEquals(150L, t.delayFor(day + 86_400_000L))
    }

    @Test fun actionsAreCheckedBeforeTheyRun() {
        assertTrue(ActSpec.parse(JSONObject().put("action", "tap").put("index", 3)) is ActSpec)
        assertTrue(ActSpec.parse(JSONObject().put("action", "tap").put("x", 10).put("y", 20)) is ActSpec)
        assertTrue(ActSpec.parse(JSONObject().put("action", "tap")) is String)
        assertTrue(ActSpec.parse(JSONObject().put("action", "tap").put("index", -2)) is String)
        assertTrue(ActSpec.parse(JSONObject().put("action", "type")) is String)
        assertTrue(ActSpec.parse(JSONObject().put("action", "open")) is String)
        assertTrue(ActSpec.parse(JSONObject().put("action", "format_phone")) is String)
        val s = ActSpec.parse(JSONObject().put("action", "scroll").put("direction", "up")) as ActSpec
        assertFalse(s.down)
        val w = ActSpec.parse(JSONObject().put("action", "wait").put("ms", 999_999)) as ActSpec
        assertEquals(10_000L, w.ms)
        val batch = ActSpec.parseBatch(JSONObject().put("actions", JSONArray()
            .put(JSONObject().put("action", "open").put("app", "WhatsApp"))
            .put(JSONObject().put("action", "type").put("text", "Hola").put("label", "Search")))) as List<*>
        assertEquals(2, batch.size)
        assertTrue(ActSpec.parseBatch(JSONObject().put("actions", JSONArray().put(JSONObject().put("action", "nope")))) is String)
        val tooMany = JSONArray().also { a -> repeat(11) { a.put(JSONObject().put("action", "back")) } }
        assertTrue(ActSpec.parseBatch(JSONObject().put("actions", tooMany)) is String)
    }

    @Test fun newToolsAreAcceptedAndEventsAreNotCommands() {
        val now = 5_000_000L
        assertTrue(RemoteProtocol.parse(RemoteProtocol.request("w1", "watch", JSONObject().put("seconds", 60), now), now) is RemoteProtocol.Request)
        assertTrue(RemoteProtocol.parse(RemoteProtocol.request("a1", "act", JSONObject().put("action", "back"), now), now) is RemoteProtocol.Request)
        assertEquals(RemoteProtocol.NOT_A_REQUEST, RemoteProtocol.parse("{\"type\":\"event\",\"id\":\"x\",\"ts\":$now,\"tool\":\"act\"}", now))
        assertTrue("act" in RemoteProtocol.SLOW_TOOLS && "stop_task" !in RemoteProtocol.SLOW_TOOLS)
    }

    @Test fun wakeWordIsTheBotsNameWithConfidence() {
        assertTrue(WakeMatcher.isWake("{\"result\":[{\"conf\":0.93,\"word\":\"draven\"}],\"text\":\"draven\"}", "Draven"))
        assertTrue(WakeMatcher.isWake("{\"result\":[{\"conf\":0.9,\"word\":\"hey\"},{\"conf\":0.8,\"word\":\"draven\"}],\"text\":\"hey draven\"}", "draven"))
        assertFalse(WakeMatcher.isWake("{\"result\":[{\"conf\":0.3,\"word\":\"draven\"}],\"text\":\"draven\"}", "Draven"))
        assertFalse(WakeMatcher.isWake("{\"text\":\"[unk]\"}", "Draven"))
        assertTrue(WakeMatcher.isWake("{\"text\":\"draven\"}", "Draven"))
        assertFalse(WakeMatcher.isWake("not json", "Draven"))
        // Another phone paired with another bot listens for that bot, not Draven.
        assertFalse(WakeMatcher.isWake("{\"text\":\"draven\"}", "Jarvis"))
        assertTrue(WakeMatcher.isWake("{\"result\":[{\"conf\":0.9,\"word\":\"jarvis\"}],\"text\":\"jarvis\"}", "Jarvis"))
        assertFalse(WakeMatcher.isWake("{\"text\":\"draven\"}", ""))
        // Two-word names.
        assertTrue(WakeMatcher.isWake("{\"text\":\"hey mister robot\"}", "Mister Robot"))
        assertEquals("[\"draven\",\"hey draven\",\"ok draven\",\"[unk]\"]", WakeMatcher.grammar("  Draven! "))
    }

    @Test fun soundAlikeForNamesOutsideTheDictionary() {
        assertTrue(WakeMatcher.soundsLike("okay drave in please", "Draven"))
        assertTrue(WakeMatcher.soundsLike("zorblax", "Zorblaks"))
        assertFalse(WakeMatcher.soundsLike("what is the weather", "Zorblaks"))
        assertFalse(WakeMatcher.soundsLike("", "Zorblaks"))
    }

    @Test fun pairLinksAreParsedStrictly() {
        val t = "0123456789abcdef0123456789abcdef"
        val p = PairLink.find("Tap to connect Swype: swype://pair?t=$t&b=Draven")!!
        assertEquals(t, p.token); assertEquals("", p.code); assertEquals("draven", p.bot); assertEquals("", p.relay)
        assertEquals("https://relay.example", PairLink.find("swype://pair?t=$t&r=https%3A%2F%2Frelay.example%2F")!!.relay)
        assertEquals(t, PairLink.find("swype://pair?c=$t")!!.code)
        assertNull(PairLink.find("swype://pair?t=xyz"))
        assertNull(PairLink.find("swype://pair?t=$t&r=javascript:alert(1)"))
        assertNull(PairLink.find("open WhatsApp"))
        assertNull(PairLink.find(null))
    }

    @Test fun bothSidesDeriveTheSamePairCode() {
        val token = "00112233445566778899aabbccddeeff"
        val phone = PairBootstrap.newKeys()
        val bot = PairBootstrap.newKeys()
        val a = PairBootstrap.deriveCode(phone, PairBootstrap.pubB64(bot), token)
        val b = PairBootstrap.deriveCode(bot, PairBootstrap.pubB64(phone), token)
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f]{32}")))
        assertTrue(a != PairBootstrap.deriveCode(phone, PairBootstrap.pubB64(bot), "ffffffffffffffffffffffffffffffff"))
        assertEquals("swype-pair-", PairBootstrap.topic(token).take(11))
    }
}
