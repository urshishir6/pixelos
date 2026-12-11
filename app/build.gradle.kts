plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pixel.companion"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.pixel.companion"
        // 23 = Android 6.0. Needed for Keystore-backed AES (secure API-key storage),
        // runtime permissions, and Doze-aware alarms.
        minSdk = 23
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the auto-generated debug key so the release APK is directly
            // sideloadable on your own tablet. Do NOT publish this build to a store.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}

dependencies {
    // Keystore-backed encrypted storage for API keys.
    implementation("androidx.security:security-crypto:1.0.0")
    // On-device wake-word engine (needs a free Picovoice AccessKey).
    implementation("ai.picovoice:porcupine-android:3.0.2")
}
