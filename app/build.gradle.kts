import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Screen renders for design review: gradle -Psnapshots recordPaparazziDebug (off for normal builds).
val snapshots = project.hasProperty("snapshots")
// Default is the slim APK (~25-35 MB) that downloads models once into filesDir.
// Pass -PbundleModels=true to build a full offline APK with models packed inside.
val bundleModels = project.findProperty("bundleModels")?.toString()?.toBoolean() == true
if (snapshots) apply(plugin = "app.cash.paparazzi")

android {
    namespace = "com.draven.phonecontroller"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.draven.phonecontroller"
        minSdk = 26
        targetSdk = 34
        versionCode = 25
        versionName = "0.3.22"
        // Phones are arm64; leaving out x86_64 keeps the LiteRT-LM runtime from doubling the download.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug { isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") }

    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    // Compress the LiteRT-LM native library inside the APK so the download stays smaller.
    packaging { jniLibs { useLegacyPackaging = true } }
    // The bundled Qwen3 model is stored uncompressed so the app can copy it out quickly on first use.
    // The voice models (Whisper, Piper, Silero VAD) are read straight from the APK by sherpa-onnx, so they stay uncompressed too.
    androidResources {
        noCompress += listOf("litertlm", "onnx", "zip")
        if (!bundleModels) {
            ignoreAssetsPattern = "*.litertlm:voice:!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~"
        }
    }
    kotlinOptions {
        jvmTarget = "17"
        // LiteRT-LM 0.21 is built with Kotlin 2.4; its JVM bytecode is standard, only the metadata is newer.
        freeCompilerArgs += listOf("-Xskip-metadata-version-check")
    }
    if (snapshots) sourceSets["test"].java.srcDir("src/testSnapshots/java")
}

dependencies {
    // Keep the app's Kotlin runtime at the compiler's version; LiteRT-LM asks for 2.4.
    constraints {
        implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24") { version { strictly("1.9.24") } }
    }
    implementation("com.squareup.okhttp3:okhttp:4.12.0")      // direct live link (WebSocket)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.0")   // on-device model runtime; the model is bundled in the APK (assets, uncompressed)
    // Offline voice: sherpa-onnx (Apache 2.0) with onnxruntime linked in. Fetched by fetchVoice (kept out of git).
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-1.13.8.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

// ---------- Offline voice (0.3.9) ----------
// Free, open-source models fetched once at build time into app/src/main/assets/voice (kept out of git):
//  - Silero VAD (MIT), Whisper base multilingual int8 (MIT) for speech-to-text in English and Spanish,
//  - Piper voices (VITS, int8): en_US libritts_r (medium, speaker 0: warmer and more expressive than amy,
//    CC BY 4.0 data, 0.3.11) and
//    es_ES sharvard (medium, female speaker),
//  - espeak-ng phoneme data for Piper (GPL-3.0 data files, zipped, copied to app storage on first use),
//  - the sherpa-onnx Android library (Apache 2.0, onnxruntime statically linked) into app/libs.
// Downloads are cached in .voice-cache/ at the repo root.
val sherpaVersion = "1.13.8"
val sherpaAar = "sherpa-onnx-static-link-onnxruntime-$sherpaVersion.aar"
val voiceAssets = file("src/main/assets/voice")
val voiceCache = rootProject.file(".voice-cache")
val releases = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

fun fetchCached(url: String, name: String): File {
    voiceCache.mkdirs()
    val f = File(voiceCache, name)
    if (f.isFile && f.length() > 0) return f
    val part = File(voiceCache, "$name.part")
    logger.lifecycle("Downloading $url")
    URL(url).openStream().use { input -> part.outputStream().use { input.copyTo(it, 1 shl 20) } }
    if (!part.renameTo(f)) throw GradleException("couldn't save $name")
    return f
}

val fetchSherpa by tasks.registering {
    description = "Fetches the sherpa-onnx Android AAR (once) into app/libs."
    outputs.upToDateWhen { file("libs/$sherpaAar").isFile }
    doLast {
        file("libs").mkdirs()
        val aar = file("libs/$sherpaAar")
        if (!aar.isFile) fetchCached("$releases/v$sherpaVersion/$sherpaAar", sherpaAar).copyTo(aar, overwrite = true)
    }
}

val fetchVoice by tasks.registering {
    dependsOn(fetchSherpa)
    description = "Fetches the offline voice models and the sherpa-onnx library (once)."
    val stamp = File(voiceAssets, "VERSION")
    outputs.upToDateWhen { stamp.isFile && file("libs/$sherpaAar").isFile }
    doLast {
        file("libs").mkdirs()
        val aar = file("libs/$sherpaAar")
        if (!aar.isFile) fetchCached("$releases/v$sherpaVersion/$sherpaAar", sherpaAar).copyTo(aar, overwrite = true)
        voiceAssets.deleteRecursively()
        voiceAssets.mkdirs()
        fetchCached("$releases/asr-models/silero_vad.onnx", "silero_vad.onnx").copyTo(File(voiceAssets, "vad/silero_vad.onnx"))
        // Copies the files `pick` names out of a .tar.bz2 (path inside the archive -> destination under assets/voice).
        fun untar(name: String, url: String, pick: (String) -> File?) {
            val tar = fetchCached(url, name)
            project.tarTree(project.resources.bzip2(tar)).visit {
                if (!isDirectory) pick(relativePath.pathString)?.let { dest -> dest.parentFile.mkdirs(); copyTo(dest) }
            }
        }
        untar("sherpa-onnx-whisper-base.tar.bz2", "$releases/asr-models/sherpa-onnx-whisper-base.tar.bz2") { p ->
            when (p.substringAfterLast('/')) {
                "base-encoder.int8.onnx" -> File(voiceAssets, "stt/encoder.int8.onnx")
                "base-decoder.int8.onnx" -> File(voiceAssets, "stt/decoder.int8.onnx")
                "base-tokens.txt" -> File(voiceAssets, "stt/tokens.txt")
                else -> null
            }
        }
        // Both Piper archives carry the same espeak-ng-data; one copy is zipped for the app.
        val espeak = File(temporaryDir, "espeak-ng-data")
        espeak.deleteRecursively()
        for ((lang, voice) in listOf("en" to "en_US-libritts_r-medium", "es" to "es_ES-sharvard-medium")) {
            untar("vits-piper-$voice-int8.tar.bz2", "$releases/tts-models/vits-piper-$voice-int8.tar.bz2") { p ->
                val rel = p.substringAfter('/')
                when {
                    rel == "$voice.onnx" -> File(voiceAssets, "tts-$lang/model.onnx")
                    rel == "tokens.txt" -> File(voiceAssets, "tts-$lang/tokens.txt")
                    rel == "MODEL_CARD" -> File(voiceAssets, "tts-$lang/MODEL_CARD")
                    rel.startsWith("espeak-ng-data/") && lang == "en" -> File(espeak, rel.removePrefix("espeak-ng-data/"))
                    else -> null
                }
            }
        }
        ZipOutputStream(File(voiceAssets, "espeak-ng-data.zip").outputStream().buffered()).use { zip ->
            espeak.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(espeak).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        stamp.writeText("sherpa-onnx $sherpaVersion; whisper-base int8; piper libritts_r/sharvard int8; silero vad\n")
    }
}
tasks.named("preBuild") { dependsOn(if (bundleModels) fetchVoice else fetchSherpa) }
