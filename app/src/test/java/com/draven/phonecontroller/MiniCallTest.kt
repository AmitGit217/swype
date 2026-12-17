package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniCallTest {
    @Test fun hangup() {
        assertTrue(MiniCall.isHangup("bye"))
        assertTrue(MiniCall.isHangup("Hang up."))
        assertTrue(MiniCall.isHangup("adiós"))
        assertFalse(MiniCall.isHangup("open chrome"))
    }

    @Test fun nameAndRequest() {
        assertTrue(MiniCall.heardName("Hey Draven", "Draven"))
        assertTrue(MiniCall.heardName("hey draven open chrome", "draven"))
        assertFalse(MiniCall.heardName("what is the weather", "Draven"))
        assertEquals("", MiniCall.requestAfterName("Hey Draven", "Draven"))
        assertEquals("open chrome", MiniCall.requestAfterName("Hey Draven, open Chrome", "Draven"))
        assertEquals("draven", MiniCall.requestAfterName("hey draven", "Jarvis"))
    }

    @Test fun smallTalkStaysLocal() {
        assertEquals("Hey! I'm here.", MiniCall.smallTalk("hello", "Mini Jarvis", "Jarvis"))
        assertTrue(MiniCall.smallTalk("who are you", "Mini Jarvis", "Jarvis")!!.contains("Mini Jarvis"))
        assertNull(MiniCall.smallTalk("open chrome", "Mini Jarvis", "Jarvis"))
    }

    @Test fun replies() {
        assertEquals("Done.", MiniCall.reply("running", "✓ Done", "Jarvis", true))
        assertTrue(MiniCall.reply("for_bot", "", "Jarvis", true).contains("sent it to Jarvis"))
        assertTrue(MiniCall.reply("for_bot", "", "Jarvis", false).contains("when Jarvis connects"))
    }
}
