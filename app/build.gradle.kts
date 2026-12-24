plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tz.lc200.carcomputer"
    compileSdk = 34

    defaultConfig {
        applicationId = "tz.lc200.carcomputer"
        minSdk = 26
        targetSdk = 34
        // Each GitHub build gets a higher number, so the app can tell when an update is newer.
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt() + 100
        versionName = "1." + ((System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt() + 100)
        // The S10e is a 64-bit ARM phone: leaving out other chips makes the app (and updates) much smaller.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // One permanent signing key (kept as a GitHub secret), so updates install over the old app.
    val keystore = rootProject.file("lc200.keystore")
    signingConfigs {
        create("fixed") {
            if (keystore.exists()) {
                storeFile = keystore
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "lc200"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("debug") {
            if (keystore.exists()) signingConfig = signingConfigs.getByName("fixed")
        }
    }

    // Car models are already compressed; storing them as-is lets the app read them faster.
    androidResources { noCompress += "glb" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Google's Filament engine draws the 3D car (and loads .glb car models)
    implementation("com.google.android.filament:filament-android:1.69.4")
    implementation("com.google.android.filament:gltfio-android:1.69.4")
    implementation("com.google.android.filament:filament-utils-android:1.69.4")
    // Lets the app hand a downloaded update to Android's installer
    implementation("androidx.core:core:1.12.0")
}
