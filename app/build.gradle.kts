plugins {
    id("com.android.application")
}

android {
    namespace = "app.reanotes"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.penable"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    // The real key lives outside the project; tools/release.sh passes it in. Without it
    // (a contributor's build) the release is signed with the debug key and cannot update ours.
    val keyFile = System.getenv("PENABLE_KEY_FILE")
    signingConfigs {
        if (keyFile != null) create("release") {
            storeFile = file(keyFile)
            storePassword = System.getenv("PENABLE_KEY_PASSWORD")
            keyAlias = "penable"
            keyPassword = System.getenv("PENABLE_KEY_PASSWORD")
        }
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
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
