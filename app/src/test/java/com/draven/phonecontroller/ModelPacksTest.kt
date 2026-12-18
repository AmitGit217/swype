package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ModelPacksTest {
    @Test
    fun packMetadataMatchesModelsV1Release() {
        assertEquals(
            "https://github.com/AmitGit217/swype/releases/download/models-v1/swype-voice-pack-v1.zip",
            ModelPacks.VOICE.url,
        )
        assertEquals(
            "https://github.com/AmitGit217/swype/releases/download/models-v1/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            ModelPacks.QWEN.url,
        )
        assertEquals(135_438_415L, ModelPacks.VOICE.bytes)
        assertEquals(LocalModel.BYTES, ModelPacks.QWEN.bytes)
        assertEquals(64, ModelPacks.VOICE.sha256.length)
        assertEquals(64, ModelPacks.QWEN.sha256.length)
        assertTrue(ModelPacks.VOICE.sha256.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(ModelPacks.QWEN.sha256.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(ModelPacks.VOICE.isZip)
        assertFalse(ModelPacks.QWEN.isZip)
    }

    @Test
    fun qwenPathMatchesLegacyLocalModelPath() {
        val root = Files.createTempDirectory("swype-packs-test").toFile()
        try {
            val expected = File(File(root, "models"), LocalModel.FILE)
            assertEquals(expected.absolutePath, ModelPacks.qwenFile(root).absolutePath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun voiceModelsResolvesDownloadedFilesystemPaths() {
        val root = Files.createTempDirectory("swype-voice-paths").toFile()
        try {
            assertFalse(VoiceModels.hasDownloadedFiles(root))
            val voiceDir = ModelPacks.voiceDir(root)
            for (rel in ModelPacks.VOICE_REQUIRED_FILES) {
                val f = File(voiceDir, rel)
                f.parentFile?.mkdirs()
                f.writeBytes(byteArrayOf(1, 2, 3))
            }
            assertTrue(VoiceModels.hasDownloadedFiles(root))
            val paths = VoiceModels.resolveVoicePaths(voiceDir)
            assertTrue(paths.allModelFilesPresent())
            assertEquals(File(voiceDir, "vad/silero_vad.onnx"), paths.vad)
            assertEquals(File(voiceDir, "stt/encoder.int8.onnx"), paths.sttEncoder)
            assertEquals(File(voiceDir, "stt/decoder.int8.onnx"), paths.sttDecoder)
            assertEquals(File(voiceDir, "stt/tokens.txt"), paths.sttTokens)
            assertEquals(File(voiceDir, "tts-en/model.onnx"), paths.ttsEnModel)
            assertEquals(File(voiceDir, "tts-es/model.onnx"), paths.ttsEsModel)
            assertEquals(File(voiceDir, "espeak-ng-data"), paths.espeakDir)
        } finally {
            root.deleteRecursively()
        }
    }
}
