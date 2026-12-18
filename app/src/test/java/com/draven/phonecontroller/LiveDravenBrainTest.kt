package com.draven.phonecontroller

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveDravenBrainTest {

    @Before
    fun setUp() {
        CallSpeechBus.reset()
    }

    // ---------- CallSpeechBus ----------

    @Test
    fun callSpeechBus_deliversInOrderAndDedupes() {
        val got = mutableListOf<CallSpeechBus.Chunk>()
        CallSpeechBus.sink = { got.add(it) }
        CallSpeechBus.beginEscalation("esc-1")

        assertEquals("spoken", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-1", 0, "First part", false, "en")))
        assertEquals("duplicate", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-1", 0, "First part", false, "en")))
        assertEquals("spoken", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-1", 2, "Third part", false, "en")))
        assertEquals("out_of_order", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-1", 1, "Late second", false, "en")))
        assertEquals("spoken", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-1", 3, "Done", true, "en")))

        assertEquals(3, got.size)
        assertEquals(listOf(0, 2, 3), got.map { it.seq })
    }

    @Test
    fun callSpeechBus_dropsStaleAndCancelledAndQueuesWhenNoCall() {
        val got = mutableListOf<CallSpeechBus.Chunk>()
        CallSpeechBus.sink = { got.add(it) }
        CallSpeechBus.beginEscalation("esc-new")

        assertEquals("stale", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-old", 0, "Old reply", true)))
        CallSpeechBus.cancel("esc-new")
        assertEquals("cancelled", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-new", 0, "After barge-in", true)))
        assertEquals("empty", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-x", 0, "   ", true)))
        assertTrue(got.isEmpty())

        CallSpeechBus.sink = null
        CallSpeechBus.beginEscalation("esc-queued")
        assertEquals("queued_no_call", CallSpeechBus.deliver(CallSpeechBus.Chunk("esc-queued", 0, "Queued hello", true, "es")))
        val drained = CallSpeechBus.drainPending()
        assertNotNull(drained)
        assertEquals("Queued hello", drained!!.text)
        assertEquals("es", drained.lang)
        assertNull(CallSpeechBus.drainPending())
    }

    // ---------- EscalationContext & PhoneMemoryState.factsJson ----------

    @Test
    fun escalationContext_capsTurnsScreenBytesAndScrubsSecrets() {
        val mem = PhoneMemoryState(
            apps = listOf(AppEntry("WhatsApp", 12, 100L), AppEntry("Spotify", 5, 90L)),
            contacts = listOf(ContactEntry("mom", "María", "WhatsApp", 9, 100L)),
            shortcuts = listOf(ShortcutEntry("gym", "OPEN Spotify", hits = 5, pinned = true)),
            phrases = listOf(PhraseEntry("On my way", 4, 100L)),
        )
        val screen = (1..60).map { i -> if (i == 3) "Enter your password: secret123" else "[%d] btn Item %d".format(i, i) }
        val turns = (1..12).map { i -> if (i == 10) "OTP verification code 442910" else "You: turn $i -> Mini: ok $i" }

        val payload = EscalationContext.build(
            id = "j123",
            task = "Plan my Sevilla weekend",
            source = "call",
            lang = "es-ES",
            miniName = "Mini Draven",
            app = "com.whatsapp",
            appLabel = "WhatsApp",
            screenLines = screen,
            turns = turns,
            memory = mem,
            created = 1734512345678L,
        )

        assertEquals("j123", payload.getString("escalation_id"))
        assertEquals("j123", payload.getString("id"))
        assertEquals("es", payload.getString("lang"))
        assertEquals("com.whatsapp", payload.getString("app"))
        assertEquals("say", payload.getJSONObject("reply").getString("tool"))

        val outScreen = payload.getJSONArray("screen")
        val outTurns = payload.getJSONArray("turns")
        assertTrue(outScreen.length() <= EscalationContext.MAX_SCREEN_LINES)
        assertTrue(outTurns.length() <= EscalationContext.MAX_TURNS)
        val raw = payload.toString()
        assertTrue(raw.toByteArray(Charsets.UTF_8).size <= EscalationContext.MAX_BYTES)
        assertFalse(raw.contains("secret123"))
        assertFalse(raw.contains("442910"))
        assertTrue(raw.contains("María"))
        assertTrue(raw.contains("WhatsApp"))
    }

    // ---------- BrainPicker ----------

    @Test
    fun brainPicker_guardsRamAndCircuitBreaker() {
        val s23Healthy = MemInfo(totalBytes = 7_600_000_000L, availBytes = 4_100_000_000L, lowMemory = false, thresholdBytes = 300_000_000L)
        val s23Tight = MemInfo(totalBytes = 7_600_000_000L, availBytes = 2_400_000_000L, lowMemory = false, thresholdBytes = 300_000_000L)
        val s23LowFlag = MemInfo(totalBytes = 7_600_000_000L, availBytes = 4_500_000_000L, lowMemory = true, thresholdBytes = 300_000_000L)
        val smallPhone = MemInfo(totalBytes = 5_800_000_000L, availBytes = 4_000_000_000L, lowMemory = false, thresholdBytes = 200_000_000L)
        val now = 1_000_000L

        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = false, fourBReady = true, mem = s23Healthy, failures = 0, blockedUntil = 0L, now = now).brain)
        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = true, fourBReady = false, mem = s23Healthy, failures = 0, blockedUntil = 0L, now = now).brain)
        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = true, fourBReady = true, mem = s23Tight, failures = 0, blockedUntil = 0L, now = now).brain)
        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = true, fourBReady = true, mem = s23LowFlag, failures = 0, blockedUntil = 0L, now = now).brain)
        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = true, fourBReady = true, mem = smallPhone, failures = 0, blockedUntil = 0L, now = now).brain)
        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = true, fourBReady = true, mem = s23Healthy, failures = 2, blockedUntil = 0L, now = now).brain)
        assertEquals(Brain.QWEN_1_7B, BrainPicker.pick(optIn = true, fourBReady = true, mem = s23Healthy, failures = 0, blockedUntil = now + 60_000L, now = now).brain)
        assertEquals(Brain.QWEN_4B, BrainPicker.pick(optIn = true, fourBReady = true, mem = s23Healthy, failures = 0, blockedUntil = 0L, now = now).brain)
    }

    // ---------- ModelPacks & RemoteProtocol ----------

    @Test
    fun modelPacks_qwen4bIsOptionalAndVerified() {
        assertEquals(2_272_935_936L, ModelPacks.QWEN4B.bytes)
        assertEquals("4877b236f09c0b519958612afeb3c6fc6575c7ce56080d0d3a5406150e0ff9ce", ModelPacks.QWEN4B.sha256)
        assertFalse(ModelPacks.ALL.any { it.id == "qwen4b" })
        assertTrue(ModelPacks.OPTIONAL.any { it.id == "qwen4b" })
        assertTrue(ModelPacks.OPTIONAL.any { it.id == "kokoro" })
    }

    @Test
    fun remoteProtocol_acceptsNewDravenBridgeTools() {
        val now = 1_700_000_000_000L
        for (tool in listOf("say", "say_append", "escalations", "mini_profile")) {
            val req = RemoteProtocol.request("id-$tool", tool, JSONObject().put("text", "hi"), ts = now)
            val parsed = RemoteProtocol.parse(req, now = now)
            assertTrue("Expected Request for $tool, got $parsed", parsed is RemoteProtocol.Request)
        }
        val bad = RemoteProtocol.parse(RemoteProtocol.request("id-bad", "not_a_real_tool", ts = now), now = now)
        assertTrue(bad is String && bad.startsWith("unknown tool"))
    }
}
