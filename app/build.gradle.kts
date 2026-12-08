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
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

val mapsforge = "0.21.0"

dependencies {
    // Offline map rendering (no internet needed)
    implementation("org.mapsforge:mapsforge-core:$mapsforge")
    implementation("org.mapsforge:mapsforge-map:$mapsforge")
    implementation("org.mapsforge:mapsforge-map-reader:$mapsforge")
    implementation("org.mapsforge:mapsforge-map-android:$mapsforge")
    implementation("org.mapsforge:mapsforge-themes:$mapsforge")
    implementation("com.caverock:androidsvg:1.4")
}
