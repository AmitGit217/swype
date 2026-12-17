package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 0.3.10: the three bugs from the first real-phone test (Galaxy S23+): no voice, poor hearing, the right icon. */
class VoicePolicyTest {
    // ---------- 1. no voice ----------

    @Test fun loudspeakerNeverCutsTheVoiceJustBecauseSoundStarted() {
        // The bug: on the loudspeaker the mic heard the phone's own voice, VAD fired, and the voice was cut.
        assertFalse(VoicePolicy.cutOnSpeechStart(headphones = false))
        // With headphones the phone can't hear itself: instant barge-in stays.
        assertTrue(VoicePolicy.cutOnSpeechStart(headphones = true))
        // On the loudspeaker the voice is cut by words that are not the reply...
        assertTrue(LiveLoop.isBargeIn("wait open chrome please", "Hi, I'm here."))
        // ...and not by the phone hearing itself.
        assertFalse(LiveLoop.isBargeIn("hi I'm here", "Hi, I'm here."))
    }

    @Test fun piperLevelIsRaisedToAClearPeak() {
        // Piper amy/sharvard peak at ~0.44-0.56 (measured with sherpa-onnx 1.13.8 on the bundled models).
        val s = FloatArray(1000) { (0.5f * kotlin.math.sin(it / 7.0)).toFloat() }
        val g = VoicePolicy.speakerGain(s)
        assertEquals(VoicePolicy.TARGET_PEAK, VoicePolicy.peak(s) * g, 0.01f)
        // Never more than x3, never quieter.
        assertEquals(3f, VoicePolicy.speakerGain(FloatArray(10) { 0.05f }), 0.0001f)
        assertEquals(1f, VoicePolicy.speakerGain(FloatArray(10) { 0.99f }), 0.0001f)
    }

    @Test fun pcm16ConversionClipsAndScales() {
        val pcm = VoicePolicy.toPcm16(floatArrayOf(0f, 0.5f, -0.5f, 1.5f, -2f), 1f)
        assertEquals(0, pcm[0].toInt())
        assertTrue(kotlin.math.abs(pcm[1] - 16384) <= 1)
        assertTrue(kotlin.math.abs(pcm[2] + 16384) <= 1)
        assertEquals(32767, pcm[3].toInt())
        assertEquals(-32767, pcm[4].toInt())
        assertEquals(32767, VoicePolicy.toPcm16(floatArrayOf(0.5f), 2f)[0].toInt())
    }

    @Test fun silentNeuralAudioGoesToAndroidsVoice() {
        assertTrue(VoicePolicy.isSilent(null))
        assertTrue(VoicePolicy.isSilent(FloatArray(0)))
        assertTrue(VoicePolicy.isSilent(FloatArray(22050)))
        assertFalse(VoicePolicy.isSilent(floatArrayOf(0f, 0.2f, -0.1f)))
    }

    @Test fun callVolumeIsRaisedOnTheLoudspeakerOnly() {
        assertEquals(4, VoicePolicy.wantedCallVolume(1, 5, headphones = false))
        assertEquals(11, VoicePolicy.wantedCallVolume(3, 15, headphones = false))
        assertNull(VoicePolicy.wantedCallVolume(12, 15, headphones = false))
        assertNull(VoicePolicy.wantedCallVolume(1, 5, headphones = true))
        assertNull(VoicePolicy.wantedCallVolume(0, 0, headphones = false))
    }

    @Test fun earpieceWithoutHeadphonesIsMovedToTheLoudspeaker() {
        assertTrue(VoicePolicy.needsSpeakerFix(VoicePolicy.DEVICE_EARPIECE, headphones = false))
        assertFalse(VoicePolicy.needsSpeakerFix(VoicePolicy.DEVICE_SPEAKER, headphones = false))
        assertFalse(VoicePolicy.needsSpeakerFix(VoicePolicy.DEVICE_EARPIECE, headphones = true))
        assertFalse(VoicePolicy.needsSpeakerFix(null, headphones = false))
    }

    // ---------- 2. poor hearing ----------

    @Test fun vadCatchesNormalSpeechAndDoesNotCutSentences() {
        assertTrue(VoicePolicy.VAD_THRESHOLD in 0.30f..0.36f)
        assertTrue(VoicePolicy.VAD_MIN_SILENCE in 0.55f..0.65f)
        assertTrue(VoicePolicy.VAD_MIN_SPEECH <= 0.15f)
        assertTrue(VoicePolicy.PRE_ROLL_WINDOWS * 32 >= 300)
    }

    @Test fun micPathMatchesTheOutput() {
        assertEquals(6, VoicePolicy.micSource(headphones = true))   // VOICE_RECOGNITION: clean, unfiltered
        assertEquals(7, VoicePolicy.micSource(headphones = false))  // VOICE_COMMUNICATION: echo canceller
        assertEquals(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION, VoicePolicy.SOURCE_VOICE_RECOGNITION)
        assertEquals(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION, VoicePolicy.SOURCE_VOICE_COMMUNICATION)
    }

    @Test fun quietSpeechIsRaisedForWhisper() {
        val quiet = FloatArray(1600) { (0.05f * kotlin.math.sin(it / 5.0)).toFloat() }
        val out = VoicePolicy.normalizeForAsr(quiet)
        assertEquals(0.4f, VoicePolicy.peak(out), 0.01f) // x8 at most
        val normal = FloatArray(1600) { (0.3f * kotlin.math.sin(it / 5.0)).toFloat() }
        assertEquals(0.9f, VoicePolicy.peak(VoicePolicy.normalizeForAsr(normal)), 0.01f)
        val loud = floatArrayOf(0.95f, -0.5f)
        assertTrue(loud === VoicePolicy.normalizeForAsr(loud))
        val silence = FloatArray(100)
        assertTrue(silence === VoicePolicy.normalizeForAsr(silence))
    }

    @Test fun deadOrSilencedMicIsDetected() {
        assertTrue(VoicePolicy.isDeadWindow(ShortArray(512), 512))
        assertTrue(VoicePolicy.isDeadWindow(ShortArray(512) { 3 }, -6)) // ERROR_DEAD_OBJECT
        assertFalse(VoicePolicy.isDeadWindow(ShortArray(512).also { it[100] = 1 }, 512))
        assertTrue(VoicePolicy.DEAD_MIC_WINDOWS * 32 in 1800..2500)
    }

    @Test fun echoGuardNeedsLongerSpeech() {
        assertEquals(4, VoicePolicy.announceWindows(false))
        assertEquals(14, VoicePolicy.announceWindows(true))
    }

    @Test fun pcmToFloatIsNormalized() {
        val f = VoiceText.toFloat(shortArrayOf(0, 16384, -32768, 32767))
        assertEquals(0f, f[0], 0f); assertEquals(0.5f, f[1], 1e-4f); assertEquals(-1f, f[2], 0f); assertTrue(f[3] < 1f)
    }

    @Test fun commHeadsetExcludesA2dpAndBleSpeakers() {
        // Connected A2DP speaker (8) or BLE speaker (27) must NOT count as headphones for call audio.
        assertFalse(VoicePolicy.hasCommHeadset(listOf(1, 2, 8)))
        assertFalse(VoicePolicy.hasCommHeadset(listOf(1, 2, 27)))
        assertFalse(VoicePolicy.isCommHeadset(8))
        assertFalse(VoicePolicy.isCommHeadset(27))
        // Real communication headsets DO count.
        for (t in listOf(3, 4, 7, 22, 26)) {
            assertTrue("expected comm headset for type $t", VoicePolicy.isCommHeadset(t))
            assertTrue(VoicePolicy.hasCommHeadset(listOf(1, 2, t)))
        }
    }

    @Test fun hardwareAecOnlyEnabledOnCallPath() {
        assertTrue(VoicePolicy.useHardwareAec(VoicePolicy.SOURCE_VOICE_COMMUNICATION))
        assertFalse(VoicePolicy.useHardwareAec(VoicePolicy.SOURCE_VOICE_RECOGNITION))
    }

    @Test fun echoGuardHoldsThroughEchoTailAfterClearing() {
        assertTrue(VoicePolicy.effectiveEchoGuard(echoGuard = true, echoGuardClearedAtMs = 0L, nowMs = 1000L))
        assertFalse(VoicePolicy.effectiveEchoGuard(echoGuard = false, echoGuardClearedAtMs = 0L, nowMs = 1000L))
        // Inside 250 ms echo tail after clearing: still guarded.
        assertTrue(VoicePolicy.effectiveEchoGuard(echoGuard = false, echoGuardClearedAtMs = 1000L, nowMs = 1000L))
        assertTrue(VoicePolicy.effectiveEchoGuard(echoGuard = false, echoGuardClearedAtMs = 1000L, nowMs = 1249L))
        // Once tail expires: guard drops.
        assertFalse(VoicePolicy.effectiveEchoGuard(echoGuard = false, echoGuardClearedAtMs = 1000L, nowMs = 1250L))
    }

    @Test fun healthyResetWindowsIsAboutOneSecond() {
        assertTrue(VoicePolicy.HEALTHY_RESET_WINDOWS * 32 in 900..1200)
    }

    // ---------- 3. the icon on the right ----------

    private fun res(path: String): String {
        val f = listOf(File("src/main/res/$path"), File("app/src/main/res/$path")).first { it.isFile }
        return f.readText()
    }

    @Test fun callScreenIconsAre24dpCentred() {
        assertEquals(16, CallIcons.padding(CallIcons.SIDE_DP))
        assertEquals(22, CallIcons.padding(CallIcons.END_DP))
        assertTrue(CallIcons.SIDE_DP >= 48)
    }

    @Test fun eyeIconIsBalancedAndOnAWhiteDisc() {
        val eye = res("drawable/ic_eye.xml")
        assertTrue(eye.contains("strokeWidth=\"1.75\""))
        assertFalse(eye.contains("M2,12")) // the old almond touched the edges of the grid
        val disc = res("drawable/btn_round_side.xml")
        assertTrue(disc.contains("@color/card") && disc.contains("<stroke") && disc.contains("<ripple"))
    }

    @Test fun headerGearIsARealGearIn44dp() {
        val gear = res("drawable/ic_gear.xml")
        assertFalse(gear.contains("M12,2.8v2.4")) // the old sun rays
        assertTrue(gear.contains("strokeWidth=\"1.75\""))
        val main = res("layout/activity_main.xml")
        val block = main.substringAfter("@+id/settingsToggle").substringBefore("/>")
        assertTrue(block.contains("android:layout_width=\"44dp\""))
        assertTrue(block.contains("android:padding=\"10dp\"")) // 44 - 2 x 10 = 24dp icon
    }
}
