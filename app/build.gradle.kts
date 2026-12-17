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
        versionCode = 5
        versionName = "0.3.2"
        // Wake word engine ships native code; these cover phones (Samsung etc.), not x86 emulators.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    kotlinOptions { jvmTarget = "17" }
    if (snapshots) sourceSets["test"].java.srcDir("src/testSnapshots/java")
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")      // direct live link (WebSocket)
    implementation("com.alphacephei:vosk-android:0.3.47")      // on-device "Draven" wake word
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

// The free offline wake-word model (Vosk small English, Apache 2.0, ~40 MB) is fetched at build time
// instead of living in git. Delete app/src/main/assets/model-en-us to fetch it again.
val wakeModelDir = file("src/main/assets/model-en-us")
val fetchWakeModel by tasks.registering {
    outputs.dir(wakeModelDir)
    onlyIf { !File(wakeModelDir, "uuid").exists() }
    doLast {
        val name = "vosk-model-small-en-us-0.15"
        val zip = File(layout.buildDirectory.get().asFile, "$name.zip")
        zip.parentFile.mkdirs()
        if (!zip.exists()) uri("https://alphacephei.com/vosk/models/$name.zip").toURL().openStream().use { input -> zip.outputStream().use { out -> input.copyTo(out) } }
        val tmp = File(layout.buildDirectory.get().asFile, "wake-model-unzip")
        tmp.deleteRecursively()
        copy { from(zipTree(zip)); into(tmp) }
        wakeModelDir.deleteRecursively()
        File(tmp, name).copyRecursively(wakeModelDir)
        File(wakeModelDir, "uuid").writeText(name + "\n")
    }
}
tasks.named("preBuild") { dependsOn(fetchWakeModel) }
