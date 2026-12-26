plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.freecrane.adrenotest"
    compileSdk = 35
    ndkVersion = "26.1.10909125"    // the one the native code has been built and tested with

    defaultConfig {
        // The build the Actions tab gives you keeps the old id (com.freecrane.adrenotest); the release build passes -PappId=com.freecrane.epinephro
        applicationId = (project.findProperty("appId") as String?) ?: "com.freecrane.adrenotest"
        manifestPlaceholders["appLabel"] = (project.findProperty("appLabel") as String?) ?: "Epinephro Dev"
        minSdk = 29
        targetSdk = 28          // low on purpose: keeps native-library loading permissive
        versionCode = 7
        versionName = "3.1-beta"
        ndk { abiFilters += "arm64-v8a" }
    }

    // Same key on every build, so new APKs install over old ones.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildTypes {
        getByName("debug") {
            // Debuggable apps get Android's strict JNI checker, which kills many games.
            isDebuggable = false
        }
    }

    // libadrenotools hook libs must exist as real files on disk
    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Material 3 for the screens of the app (the games never see it: they load from their own class loader)
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.graphics:graphics-shapes:1.0.1")       // the Material Expressive shapes
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")   // spring motion
    // FusionHUD (the performance overlay) needs these
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
