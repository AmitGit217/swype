package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMemoryTest {
    @Test fun parsesAndAppliesEnglishAndSpanishMemoryCommands() {
        val now = 1_700_000_000_000L
        var state = PhoneMemoryState.EMPTY

        val c1 = PhoneMemory.parseCommand("remember mom is María on WhatsApp")
        assertTrue(c1 is MemoryCommand.SaveContact)
        val (s1, r1) = PhoneMemory.applyCommand(state, c1!!, "en", now)
        state = s1
        assertTrue(r1.contains("María"))
        assertTrue(r1.contains("WhatsApp"))

        val c2 = PhoneMemory.parseCommand("guarda atajo rutina: open Spotify, scroll down")
        assertTrue(c2 is MemoryCommand.SaveShortcut)
        val (s2, r2) = PhoneMemory.applyCommand(state, c2!!, "es", now + 10)
        state = s2
        assertTrue(r2.contains("rutina"))

        val recall = PhoneMemory.parseCommand("what do you remember?")
        assertEquals(MemoryCommand.Recall, recall)
        val (_, summary) = PhoneMemory.applyCommand(state, recall!!, "en", now + 20)
        assertTrue(summary.contains("rutina"))
        assertTrue(summary.contains("María"))

        val forget = PhoneMemory.parseCommand("olvida rutina")
        assertTrue(forget is MemoryCommand.Forget)
        val (s3, r3) = PhoneMemory.applyCommand(state, forget!!, "es", now + 30)
        assertTrue(r3.contains("Olvidé"))
        assertNull(PhoneMemory.matchShortcut(s3, "rutina"))
    }

    @Test fun rejectsSecretsAndNonLocalShortcuts() {
        val now = 1_700_000_000_000L
        val secretCmd = PhoneMemory.parseCommand("remember shortcut pin: type 1234")!!
        val (s1, reply1) = PhoneMemory.applyCommand(PhoneMemoryState.EMPTY, secretCmd, "en", now)
        assertTrue(s1.shortcuts.isEmpty())
        assertTrue(reply1.contains("passwords or codes"))

        val nonLocal = PhoneMemory.parseCommand("save shortcut magic: book a flight to Paris")!!
        val (s2, reply2) = PhoneMemory.applyCommand(PhoneMemoryState.EMPTY, nonLocal, "en", now)
        assertTrue(s2.shortcuts.isEmpty())
        assertTrue(reply2.contains("local phone steps"))
    }

    @Test fun autoLearnsAppsContactsPhrasesAndPromotesRepeatedShortcuts() {
        val now = 1_700_000_000_000L
        var state = PhoneMemoryState.EMPTY
        val script = "open WhatsApp, tap Ana, type \"on my way\""

        // First verified run records app, contact, phrase, and candidate shortcut (not yet active)
        state = PhoneMemory.recordVerifiedTask(state, "tell Ana I'm coming", script, now)
        assertEquals("WhatsApp", state.apps.first().name)
        assertEquals("Ana", state.contacts.first().name)
        assertEquals("on my way", state.phrases.first().text)
        assertNull(PhoneMemory.matchShortcut(state, "tell Ana I'm coming"))

        // Second verified run auto-promotes to a 0ms active personal shortcut
        state = PhoneMemory.recordVerifiedTask(state, "tell Ana I'm coming", script, now + 5000)
        val hit = PhoneMemory.matchShortcut(state, "tell Ana I'm coming")
        assertNotNull(hit)
        assertEquals(script, hit!!.script)
    }

    @Test fun expandsContactAliasesInOfflineScripts() {
        val state = PhoneMemory.saveContact(PhoneMemoryState.EMPTY, "mom", "María", "WhatsApp", 100L)
        assertEquals("open WhatsApp, tap María", PhoneMemory.expandScript(state, "open WhatsApp, tap mom"))
        assertEquals("open Chrome, scroll down", PhoneMemory.expandScript(state, "open Chrome, scroll down"))
    }

    @Test fun roundTripsJsonAndKeepsPromptHintCompact() {
        var state = PhoneMemoryState.EMPTY
        state = PhoneMemory.saveContact(state, "mom", "María", "WhatsApp", 100L)
        state = PhoneMemory.recordApp(state, "WhatsApp", 100L)
        state = PhoneMemory.recordApp(state, "Spotify", 110L)
        state = PhoneMemory.saveShortcut(state, "morning music", "open Spotify, scroll down", pinned = true, now = 120L)

        val restored = PhoneMemoryState.fromJson(state.toJson())
        assertEquals(state, restored)
        assertEquals(PhoneMemoryState.EMPTY, PhoneMemoryState.fromJson("not json"))

        val hint = PhoneMemory.promptHint(restored, "message mom", maxChars = 140)
        assertNotNull(hint)
        assertTrue(hint!!.length <= 140)
        assertTrue(hint.contains("mom=María (WhatsApp)"))
        assertFalse(hint.contains("\n"))
    }

    @Test fun bareDeleteOrRemoveIsNotHijackedAsMemoryForget() {
        var state = PhoneMemoryState.EMPTY
        state = PhoneMemory.saveShortcut(state, "rutina", "open Spotify, scroll down", pinned = true, now = 1L)

        // Everyday phone requests must fall through to normal handling
        for (phrase in listOf("delete that photo", "remove the last message", "borra el mensaje", "delete mom")) {
            val cmd = PhoneMemory.parseCommand(phrase)
            assertTrue(phrase, cmd is MemoryCommand.Forget)
            assertFalse(phrase, PhoneMemory.shouldHandleForget(state, phrase, cmd as MemoryCommand.Forget))
        }

        // Explicit memory wording, or a key that is actually saved, is handled as memory
        val explicit = PhoneMemory.parseCommand("forget shortcut morning music") as MemoryCommand.Forget
        assertTrue(PhoneMemory.shouldHandleForget(state, "forget shortcut morning music", explicit))
        val saved = PhoneMemory.parseCommand("olvida rutina") as MemoryCommand.Forget
        assertTrue(PhoneMemory.shouldHandleForget(state, "olvida rutina", saved))
        val es = PhoneMemory.parseCommand("borra el atajo rutina") as MemoryCommand.Forget
        assertTrue(PhoneMemory.shouldHandleForget(PhoneMemoryState.EMPTY, "borra el atajo rutina", es))
    }
}
