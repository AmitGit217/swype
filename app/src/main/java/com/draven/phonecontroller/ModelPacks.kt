package com.draven.phonecontroller

import java.io.File

/**
 * Versioned offline model packs downloaded once into persistent app storage (filesDir/models/).
 * Keeping them out of the APK shrinks every Swype update from ~1.21 GB down to ~22-35 MB.
 */
object ModelPacks {
    const val RELEASE_TAG = "models-v1"
    const val BASE_URL = "https://github.com/AmitGit217/swype/releases/download/$RELEASE_TAG"
    const val KOKORO_RELEASE_TAG = "models-v2"
    const val KOKORO_BASE_URL = "https://github.com/AmitGit217/swype/releases/download/$KOKORO_RELEASE_TAG"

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

    /**
     * Optional upgrade neural voice: Kokoro-82M fp32 multi-lang (Apache-2.0, 24 kHz streaming).
     * EN af_heart (sid 3) + ES ef_dora (sid 28). Piper remains installed for instant cues & fallback.
     */
    val KOKORO = Pack(
        id = "kokoro",
        label = "HD neural voice",
        url = "$KOKORO_BASE_URL/swype-kokoro-fp32-v1.zip",
        fileName = "swype-kokoro-fp32-v1.zip",
        bytes = 328_392_776L,
        sha256 = "deb9d423ae403d40fd740a52239782e2e02ad5e86a1605e81cfaa90fcb9998d7",
        stampName = "kokoro-fp32-v1.ok",
        isZip = true,
    )

    /** Required first-run packs. */
    val ALL = listOf(VOICE, QWEN)

    /**
     * Optional smarter local brain: Qwen3-4B (mixed INT4, Apache-2.0, 2.27 GB).
     * Opt-in only (excluded from [ALL]); protected by [BrainPicker] RAM guard + 1.7B fallback.
     */
    val QWEN4B = Pack(
        id = "qwen4b",
        label = "Smart Brain (Qwen3-4B)",
        url = "https://huggingface.co/litert-community/Qwen3-4B/resolve/main/qwen3_4b_mixed_int4.litertlm",
        fileName = "qwen3_4b_mixed_int4.litertlm",
        bytes = 2_272_935_936L,
        sha256 = "4877b236f09c0b519958612afeb3c6fc6575c7ce56080d0d3a5406150e0ff9ce",
        stampName = "qwen3-4b-v1.ok",
        isZip = false,
    )

    /** Optional upgrade packs downloaded in the background without ever blocking calls. */
    val OPTIONAL = listOf(KOKORO, QWEN4B)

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

    val KOKORO_REQUIRED_FILES = listOf(
        "model.onnx",
        "voices.bin",
        "tokens.txt",
    )

    fun modelsDir(filesDir: File) = File(filesDir, "models")
    fun voiceDir(filesDir: File) = File(modelsDir(filesDir), "voice")
    fun kokoroDir(filesDir: File) = File(modelsDir(filesDir), "kokoro")
    fun qwenFile(filesDir: File) = File(modelsDir(filesDir), QWEN.fileName)
    fun qwen4bFile(filesDir: File) = File(modelsDir(filesDir), QWEN4B.fileName)
    fun stampFile(filesDir: File, pack: Pack) = File(modelsDir(filesDir), pack.stampName)
}
