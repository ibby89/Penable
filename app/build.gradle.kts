plugins {
    id("com.android.application")
}

android {
    namespace = "app.reanotes"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.reanotes.dev" // temporary until the name is final
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        // Automated tests run against this separate app, never against real notes.
        create("bench") {
            initWith(getByName("debug"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".bench"
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug") // local testing only
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // 1.0.0 stable draws corrupt triangles on the OPPO Pad Mini (Android 17); alpha13 does not.
    val ink = "1.1.0-alpha13"
    implementation("androidx.ink:ink-authoring:$ink")
    implementation("androidx.ink:ink-brush:$ink")
    implementation("androidx.ink:ink-geometry:$ink")
    implementation("androidx.ink:ink-rendering:$ink")
    implementation("androidx.ink:ink-strokes:$ink")
    implementation("androidx.input:input-motionprediction:1.0.1")
    testImplementation("junit:junit:4.13.2")
}
