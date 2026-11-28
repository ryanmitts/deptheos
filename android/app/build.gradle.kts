plugins {
    id("com.android.application")
}

android {
    namespace = "com.deptheos.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.deptheos.app"
        // Android 13: the Photo Picker, HEIC and per-app media access, and
        // SystemCleaner for the bindings (uniffi.toml).
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.2.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // The engine's samples, unpacked before a copy (`copy_sample`).
    sourceSets["main"].assets.directories.add("../../samples")

    // libdeptheos_ffi.so is stripped by android/build-engine.sh.
    packaging {
        jniLibs.keepDebugSymbols += "**/libdeptheos_ffi.so"
    }
}

dependencies {
    // The generated bindings call JNA, coroutines and AndroidX annotations.
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.annotation:annotation:1.11.0")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
