plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Screen renders for design review: gradle -Psnapshots recordPaparazziDebug (off for normal builds).
val snapshots = project.hasProperty("snapshots")
if (snapshots) apply(plugin = "app.cash.paparazzi")

android {
    namespace = "com.draven.phonecontroller"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.draven.phonecontroller"
        minSdk = 26
        targetSdk = 34
        versionCode = 11
        versionName = "0.3.8"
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
    androidResources { noCompress += listOf("litertlm") }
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
