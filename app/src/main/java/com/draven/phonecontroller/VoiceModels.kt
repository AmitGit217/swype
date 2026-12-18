package com.draven.phonecontroller

import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Offline voice models run by sherpa-onnx on the phone's CPU (no cloud service):
 *  - Silero VAD: hears when speech starts and stops (barge-in, end of turn),
 *  - Whisper base (multilingual, int8): speech to text in English and Spanish, language detected per turn,
 *  - Piper voices (VITS, int8): en_US "libritts_r" speaker 0 and es_ES "sharvard" (female speaker).
 *
 * Since 0.3.13, slim APKs download these models once into filesDir/models/voice/ via [ModelDownloader].
 * Optional full builds (-PbundleModels=true) still load straight from APK assets/voice/.
 */
object VoiceModels {
    const val RATE = 16000
    private const val DIR = "voice"
    internal const val ESPEAK_STAMP = "espeak-1.13.8"
    private val lock = Any()
    private var recognizer: OfflineRecognizer? = null
    private val tts = HashMap<String, OfflineTts>()
    @Volatile var error = ""
        private set

    data class Source(val assets: AssetManager?, val root: String)

    data class VoicePaths(
        val vad: File,
        val sttEncoder: File,
        val sttDecoder: File,
        val sttTokens: File,
        val ttsEnModel: File,
        val ttsEnTokens: File,
        val ttsEsModel: File,
        val ttsEsTokens: File,
        val espeakDir: File,
    ) {
        fun allModelFilesPresent(): Boolean = listOf(
            vad, sttEncoder, sttDecoder, sttTokens,
            ttsEnModel, ttsEnTokens, ttsEsModel, ttsEsTokens,
        ).all { it.isFile && it.length() > 0 }
    }

    /** Pure-JVM path layout for a downloaded voice directory (filesDir/models/voice). */
    fun resolveVoicePaths(voiceDir: File) = VoicePaths(
        vad = File(voiceDir, "vad/silero_vad.onnx"),
        sttEncoder = File(voiceDir, "stt/encoder.int8.onnx"),
        sttDecoder = File(voiceDir, "stt/decoder.int8.onnx"),
        sttTokens = File(voiceDir, "stt/tokens.txt"),
        ttsEnModel = File(voiceDir, "tts-en/model.onnx"),
        ttsEnTokens = File(voiceDir, "tts-en/tokens.txt"),
        ttsEsModel = File(voiceDir, "tts-es/model.onnx"),
        ttsEsTokens = File(voiceDir, "tts-es/tokens.txt"),
        espeakDir = File(voiceDir, "espeak-ng-data"),
    )

    fun hasBundledAssets(c: Context): Boolean = try {
        c.assets.list("$DIR/stt")?.contains("encoder.int8.onnx") == true
    } catch (_: Exception) { false }

    fun hasDownloadedFiles(filesDir: File): Boolean =
        resolveVoicePaths(ModelPacks.voiceDir(filesDir)).allModelFilesPresent()

    /** Resolves APK assets (bundled build) first, then downloaded files in filesDir/models/voice/. */
    fun resolveSource(c: Context): Source? = when {
        hasBundledAssets(c) -> Source(c.assets, DIR)
        hasDownloadedFiles(c.filesDir) -> Source(null, ModelPacks.voiceDir(c.filesDir).absolutePath)
        else -> null
    }

    /** Voice models are ready on this phone (either downloaded once or bundled in the APK). */
    fun ready(c: Context): Boolean = resolveSource(c) != null

    /** Backward-compatible alias for [ready]. */
    fun bundled(c: Context): Boolean = ready(c)

    /** A new voice-activity detector (each listener owns one; they are small). */
    fun newVad(c: Context, minSilence: Float = VoicePolicy.VAD_MIN_SILENCE): Vad {
        val src = resolveSource(c) ?: throw IllegalStateException("voice models not downloaded yet")
        return Vad(
            src.assets,
            VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "${src.root}/vad/silero_vad.onnx", threshold = VoicePolicy.VAD_THRESHOLD, minSilenceDuration = minSilence,
                    minSpeechDuration = VoicePolicy.VAD_MIN_SPEECH, windowSize = 512, maxSpeechDuration = 14f,
                ),
                sampleRate = RATE, numThreads = 1, provider = "cpu",
            ),
        )
    }

    /** Whisper, created on first use (a second or two). Null if it can't load. */
    fun recognizer(c: Context): OfflineRecognizer? = synchronized(lock) {
        recognizer?.let { return it }
        val src = resolveSource(c) ?: run { error = "voice models not downloaded"; return null }
        try {
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = "${src.root}/stt/encoder.int8.onnx", decoder = "${src.root}/stt/decoder.int8.onnx",
                        language = "", task = "transcribe", tailPaddings = 1000,
                    ),
                    tokens = "${src.root}/stt/tokens.txt", numThreads = threads(), modelType = "whisper", provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            )
            OfflineRecognizer(src.assets, cfg).also { recognizer = it; error = "" }
        } catch (t: Throwable) { error = "speech model: " + (t.message ?: t.javaClass.simpleName).take(60); null }
    }

    private val decodeLock = Any()

    /** What Whisper heard and its language ("en" / "es"). Null if the model can't load. Thread-safe. */
    data class Heard(val text: String, val lang: String)

    fun transcribe(c: Context, samples: FloatArray, fallbackLang: String = "en"): Heard? {
        val r = recognizer(c) ?: return null
        synchronized(decodeLock) {
            fun run(): Pair<String, String> {
                val s = r.createStream()
                try {
                    s.acceptWaveform(samples, RATE)
                    r.decode(s)
                    val res = r.getResult(s)
                    return res.text.trim() to VoiceText.lang(res.lang)
                } finally { s.release() }
            }
            var (text, lang) = try { run() } catch (t: Throwable) { error = "speech: " + (t.message ?: "").take(60); return null }
            if (lang.isEmpty() && text.isNotBlank()) {
                setLanguage(r, if (fallbackLang == "es") "es" else "en")
                try { text = run().first; lang = if (fallbackLang == "es") "es" else "en" } catch (_: Throwable) { }
                finally { setLanguage(r, "") }
            }
            return Heard(VoiceText.clean(text), lang.ifEmpty { fallbackLang })
        }
    }

    private fun setLanguage(r: OfflineRecognizer, lang: String) {
        try {
            val cfg = r.config
            cfg.modelConfig.whisper.language = lang
            r.setConfig(cfg)
        } catch (_: Throwable) { }
    }

    /** Piper voice for "en" or "es". Null if it can't load (the caller then uses Android's TTS). */
    fun voice(c: Context, lang: String): OfflineTts? = synchronized(lock) {
        val l = if (lang == "es") "es" else "en"
        tts[l]?.let { return it }
        val src = resolveSource(c) ?: run { error = "voice models not downloaded"; return null }
        try {
            val data = espeakDir(c) ?: return null
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = "${src.root}/tts-$l/model.onnx", tokens = "${src.root}/tts-$l/tokens.txt", dataDir = data.absolutePath,
                        noiseScale = VoicePolicy.TTS_NOISE, noiseScaleW = VoicePolicy.TTS_NOISE_W, lengthScale = 1.0f,
                    ),
                    numThreads = threads(), debug = false, provider = "cpu",
                ),
                maxNumSentences = 1,
            )
            OfflineTts(src.assets, cfg).also { tts[l] = it; error = "" }
        } catch (t: Throwable) { error = "voice: " + (t.message ?: t.javaClass.simpleName).take(60); null }
    }

    /** Piper speaker id: the Spanish model has two speakers, 1 is the female voice that matches the English one. */
    fun speaker(lang: String) = if (lang == "es") 1 else 0

    private fun threads() = Runtime.getRuntime().availableProcessors().let { if (it >= 8) 4 else 2 }

    /** Resolves or unpacks espeak-ng-data from downloaded voice dir, legacy files/voice, or APK assets. */
    private fun espeakDir(c: Context): File? {
        val downloadedRoot = ModelPacks.voiceDir(c.filesDir)
        val downloadedDir = File(downloadedRoot, "espeak-ng-data")
        if (File(downloadedRoot, ESPEAK_STAMP).isFile && downloadedDir.isDirectory) return downloadedDir

        val legacyRoot = File(c.filesDir, DIR)
        val legacyDir = File(legacyRoot, "espeak-ng-data")
        if (File(legacyRoot, ESPEAK_STAMP).isFile && legacyDir.isDirectory) return legacyDir

        val downloadedZip = File(downloadedRoot, "espeak-ng-data.zip")
        if (downloadedZip.isFile) {
            return try {
                downloadedDir.deleteRecursively()
                downloadedDir.mkdirs()
                ModelPackEngine.unzipSafe(downloadedZip, downloadedDir)
                File(downloadedRoot, ESPEAK_STAMP).writeText("ok")
                downloadedDir
            } catch (t: Throwable) { error = "voice data: " + (t.message ?: "").take(60); null }
        }

        return try {
            legacyRoot.mkdirs()
            legacyDir.deleteRecursively()
            ZipInputStream(c.assets.open("$DIR/espeak-ng-data.zip").buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val out = File(legacyDir, e.name)
                    if (!out.canonicalPath.startsWith(legacyDir.canonicalPath + File.separator)) continue
                    if (e.isDirectory) { out.mkdirs(); continue }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
            File(legacyRoot, ESPEAK_STAMP).writeText("ok")
            legacyDir
        } catch (t: Throwable) { error = "voice data: " + (t.message ?: "").take(60); null }
    }

    /** Loads everything in the background so the first turn is fast. */
    fun warm(c: Context) {
        val app = c.applicationContext
        if (!ready(app)) return
        Thread({
            val first = if (java.util.Locale.getDefault().language == "es") "es" else "en"
            voice(app, first); recognizer(app); voice(app, if (first == "es") "en" else "es")
        }, "voice-warm").apply { priority = Thread.MIN_PRIORITY }.start()
    }
}
