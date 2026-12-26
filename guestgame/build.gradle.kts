plugins {
    id("com.android.application")
}

android {
    namespace = "com.freecrane.guestgame"
    compileSdk = 35
    ndkVersion = "26.1.10909125"    // the one the native code has been built and tested with

    defaultConfig {
        applicationId = "com.freecrane.guestgame"
        minSdk = 29
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging { jniLibs { useLegacyPackaging = true } }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
