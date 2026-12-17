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
        versionCode = 8
        versionName = "0.3.5"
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
    kotlinOptions { jvmTarget = "17" }
    if (snapshots) sourceSets["test"].java.srcDir("src/testSnapshots/java")
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")      // direct live link (WebSocket)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
