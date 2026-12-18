package com.draven.phonecontroller

import java.io.File

/**
 * Versioned offline model packs downloaded once into persistent app storage (filesDir/models/).
 * Keeping them out of the APK shrinks every Swype update from ~1.21 GB down to ~25-35 MB.
 */
object ModelPacks {
    const val RELEASE_TAG = "models-v1"
    const val BASE_URL = "https://github.com/AmitGit217/swype/releases/download/$RELEASE_TAG"

    data class Pack(
        val id: String,
        val label: String,
        val url: String,
        val fileName: String,
        val bytes: Long,
        val sha256: String,
        val stampName: String,
        val isZip: Boolean,
    )

    val VOICE = Pack(
        id = "voice",
        label = "voice",
        url = "$BASE_URL/swype-voice-pack-v1.zip",
        fileName = "swype-voice-pack-v1.zip",
        bytes = 135_438_415L,
        sha256 = "939ff19e38b2fa0948fd5175523430ea8ec3985386b34697dd19c108ce3a9a97",
        stampName = "voice-pack-v1.ok",
        isZip = true,
    )

    val QWEN = Pack(
        id = "qwen",
        label = "AI brain",
        url = "$BASE_URL/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
        fileName = LocalModel.FILE,
        bytes = LocalModel.BYTES,
        sha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
        stampName = "qwen3-1.7b-v1.ok",
        isZip = false,
    )

    val ALL = listOf(VOICE, QWEN)

    val VOICE_REQUIRED_FILES = listOf(
        "vad/silero_vad.onnx",
        "stt/encoder.int8.onnx",
        "stt/decoder.int8.onnx",
        "stt/tokens.txt",
        "tts-en/model.onnx",
        "tts-en/tokens.txt",
        "tts-es/model.onnx",
        "tts-es/tokens.txt",
    )

    fun modelsDir(filesDir: File) = File(filesDir, "models")
    fun voiceDir(filesDir: File) = File(modelsDir(filesDir), "voice")
    fun qwenFile(filesDir: File) = File(modelsDir(filesDir), QWEN.fileName)
    fun stampFile(filesDir: File, pack: Pack) = File(modelsDir(filesDir), pack.stampName)
}
