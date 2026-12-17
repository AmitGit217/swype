package com.draven.phonecontroller

import android.content.Context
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
 * The offline voice models bundled in the APK (assets/voice, fetched at build time by the fetchVoice task),
 * run by sherpa-onnx on the phone's CPU. Nothing is downloaded at run time and no cloud service is used:
 *  - Silero VAD: hears when speech starts and stops (barge-in, end of turn),
 *  - Whisper base (multilingual, int8): speech to text in English and Spanish, language detected per turn,
 *  - Piper voices (VITS, int8): en_US "libritts_r" speaker 0 (0.3.11, replaces the flatter "amy") and es_ES "sharvard"
 *    (female speaker) for the spoken replies, with livelier prosody ([VoicePolicy.TTS_NOISE] / [VoicePolicy.TTS_NOISE_W]).
 * Piper needs the espeak-ng phoneme data as real files, so that zip is unpacked once into app storage.
 * Engines are created once per process and shared by the call screen and the wake-name service.
 */
object VoiceModels {
    const val RATE = 16000
    private const val DIR = "voice"
    private const val ESPEAK_STAMP = "espeak-1.13.8"
    private val lock = Any()
    private var recognizer: OfflineRecognizer? = null
    private val tts = HashMap<String, OfflineTts>()
    @Volatile var error = ""
        private set

    /** The models are inside this APK (false only for a build made without the fetchVoice task). */
    fun bundled(c: Context): Boolean = try {
        c.assets.list("$DIR/stt")?.contains("encoder.int8.onnx") == true
    } catch (_: Exception) { false }

    /** A new voice-activity detector (each listener owns one; they are small). */
    fun newVad(c: Context, minSilence: Float = VoicePolicy.VAD_MIN_SILENCE): Vad = Vad(
        c.assets,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "$DIR/vad/silero_vad.onnx", threshold = VoicePolicy.VAD_THRESHOLD, minSilenceDuration = minSilence,
                minSpeechDuration = VoicePolicy.VAD_MIN_SPEECH, windowSize = 512, maxSpeechDuration = 14f,
            ),
            sampleRate = RATE, numThreads = 1, provider = "cpu",
        ),
    )

    /** Whisper, created on first use (a second or two). Null if it can't load. */
    fun recognizer(c: Context): OfflineRecognizer? = synchronized(lock) {
        recognizer?.let { return it }
        try {
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = "$DIR/stt/encoder.int8.onnx", decoder = "$DIR/stt/decoder.int8.onnx",
                        language = "", task = "transcribe", tailPaddings = 1000,
                    ),
                    tokens = "$DIR/stt/tokens.txt", numThreads = threads(), modelType = "whisper", provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            )
            OfflineRecognizer(c.assets, cfg).also { recognizer = it; error = "" }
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
                // Auto-detect picked another language on a short clip: decode again as English / Spanish.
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
        try {
            val data = espeakDir(c) ?: return null
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = "$DIR/tts-$l/model.onnx", tokens = "$DIR/tts-$l/tokens.txt", dataDir = data.absolutePath,
                        noiseScale = VoicePolicy.TTS_NOISE, noiseScaleW = VoicePolicy.TTS_NOISE_W, lengthScale = 1.0f,
                    ),
                    numThreads = threads(), debug = false, provider = "cpu",
                ),
                maxNumSentences = 1,
            )
            OfflineTts(c.assets, cfg).also { tts[l] = it; error = "" }
        } catch (t: Throwable) { error = "voice: " + (t.message ?: t.javaClass.simpleName).take(60); null }
    }

    /** Piper speaker id: the Spanish model has two speakers, 1 is the female voice that matches the English one. */
    fun speaker(lang: String) = if (lang == "es") 1 else 0

    private fun threads() = Runtime.getRuntime().availableProcessors().let { if (it >= 8) 4 else 2 }

    /** Unpacks espeak-ng-data once into files/voice/espeak-ng-data. */
    private fun espeakDir(c: Context): File? {
        val root = File(c.filesDir, DIR)
        val dir = File(root, "espeak-ng-data")
        val stamp = File(root, ESPEAK_STAMP)
        if (stamp.isFile && dir.isDirectory) return dir
        return try {
            root.mkdirs()
            dir.deleteRecursively()
            ZipInputStream(c.assets.open("$DIR/espeak-ng-data.zip").buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val out = File(dir, e.name)
                    if (!out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                    if (e.isDirectory) { out.mkdirs(); continue }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
            stamp.writeText("ok")
            dir
        } catch (t: Throwable) { error = "voice data: " + (t.message ?: "").take(60); null }
    }

    /** Loads everything in the background so the first turn is fast. */
    fun warm(c: Context) {
        val app = c.applicationContext
        Thread({
            // The voice first (the greeting needs it), then Whisper, then the other language's voice.
            val first = if (java.util.Locale.getDefault().language == "es") "es" else "en"
            voice(app, first); recognizer(app); voice(app, if (first == "es") "en" else "es")
        }, "voice-warm").apply { priority = Thread.MIN_PRIORITY }.start()
    }
}
