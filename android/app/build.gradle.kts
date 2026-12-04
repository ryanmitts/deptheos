import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The version every platform has (script/version.sh) and the build number
// (script/build-number.sh): the release run's number, which only goes up,
// as Play requires, and which script/android-release.sh insists on; 1
// elsewhere, as Play takes no 0.
fun script(name: String) = providers.exec {
    commandLine("bash", rootDir.parentFile.resolve("script/$name").path)
}.standardOutput.asText.get().trim()

android {
    namespace = "com.deptheos.app"
    // 37.2: what Compose's libraries compile against.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    // The NDK the engine is built with (android/build-engine.sh).
    ndkVersion = providers.gradleProperty("deptheos.ndk").get()

    defaultConfig {
        applicationId = "com.deptheos.app"
        // Android 13: the Photo Picker, HEIC and per-app media access, and
        // SystemCleaner for the bindings (uniffi.toml). ADR-173.
        minSdk = 33
        targetSdk = 37
        versionCode = maxOf(1, script("build-number.sh").toInt())
        versionName = script("version.sh")
        // AndroidJUnitRunner, which also hands an end-to-end run to the app (`E2ERunner`).
        testInstrumentationRunner = "com.deptheos.app.E2ERunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildFeatures {
        compose = true
        // BuildConfig.DEBUG: Crash on Purpose in debug builds only.
        buildConfig = true
    }

    // The engine's samples, unpacked before a copy (`copy_sample`).
    sourceSets["main"].assets.directories.add("../../samples")
    // The license and notices About Deptheos shows (`licenses` below).
    sourceSets["main"].assets.directories.add(layout.buildDirectory.dir("generated/licenses").get().asFile.path)

    // The upload key, kept outside the repository (ADR-175): a properties
    // file with storeFile, storePassword, keyAlias and keyPassword, named
    // by -Pdeptheos.signing or at ~/DeptheosKeys/android-upload.properties.
    // Without it the bundle Play takes is refused and a release APK is built
    // unsigned, with a warning.
    val upload = File(
        providers.gradleProperty("deptheos.signing").orNull
            ?: "${System.getProperty("user.home")}/DeptheosKeys/android-upload.properties",
    )
    if (upload.isFile) {
        val key = Properties().apply { upload.inputStream().use { load(it) } }
        signingConfigs.create("upload") {
            storeFile = upload.parentFile.resolve(key.getProperty("storeFile"))
            storePassword = key.getProperty("storePassword")
            keyAlias = key.getProperty("keyAlias")
            keyPassword = key.getProperty("keyPassword")
        }
    } else {
        val asked = gradle.startParameter.taskNames.map { it.substringAfterLast(':') }
        if ("bundleRelease" in asked) {
            throw GradleException("no upload key at $upload: the bundle would be unsigned (ADR-175)")
        }
        if (asked.any { it.endsWith("Release") }) {
            logger.error("warning: no upload key at $upload: the release is built unsigned (ADR-175)")
        }
    }

    buildTypes {
        // The working build has its own id and name (Deptheos Debug,
        // src/debug/res), so it installs beside the app from Play, which
        // another key signs, and keeps a Library of its own.
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("upload")
        }
        // The release as built, to try on a phone beside the installed app:
        // its own id and the debug key, so it never replaces the app or its Library.
        create("check") {
            initWith(getByName("release"))
            applicationIdSuffix = ".check"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    // libdeptheos_ffi.so is stripped by android/build-engine.sh.
    packaging {
        jniLibs.keepDebugSymbols += "**/libdeptheos_ffi.so"
    }
}

// The engine and its Kotlin bindings, built before the app by
// android/build-engine.sh: in Cargo's dev profile for a debug build (`just
// android-engine`), its release profile for a release.
// `-Pdeptheos.engine=skip` builds the app alone.
fun engine(profile: String) = tasks.registering(Exec::class) {
    description = "Builds libdeptheos_ffi.so ($profile) and the Kotlin bindings"
    val root = rootDir.parentFile
    workingDir = root
    // An IDE started from the Dock has no shell PATH.
    val home = System.getProperty("user.home")
    val path = listOf(
        "$home/.cargo/bin", "/opt/homebrew/bin", "/opt/homebrew/opt/rustup/bin", "/usr/local/bin",
        System.getenv("PATH") ?: "/usr/bin:/bin",
    ).joinToString(":")
    environment("PATH", path)
    environment("PROFILE", profile)
    commandLine("bash", "android/build-engine.sh")
    onlyIf { providers.gradleProperty("deptheos.engine").orNull != "skip" }
}
val buildEngineDebug by engine("dev")
val buildEngineRelease by engine("release")
tasks.matching { it.name == "preDebugBuild" }.configureEach { dependsOn(buildEngineDebug) }
tasks.matching { it.name == "preReleaseBuild" || it.name == "preCheckBuild" }.configureEach { dependsOn(buildEngineRelease) }

// A release or check build packages only a release engine, as the profile
// build-engine.sh writes beside the libraries says, `-Pdeptheos.engine=skip`
// included.
val checkEngineRelease by tasks.registering {
    description = "Checks src/main/jniLibs holds an engine built in Cargo's release profile"
    dependsOn(buildEngineRelease)
    val marker = layout.projectDirectory.file("src/main/jniLibs/engine-profile").asFile
    doLast {
        val profile = if (marker.isFile) marker.readText().trim() else "unknown"
        if (profile != "release") {
            throw GradleException(
                "the engine in src/main/jniLibs is built in Cargo's $profile profile, not release: " +
                    "run android/build-engine.sh, or build without -Pdeptheos.engine=skip",
            )
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" || it.name == "preCheckBuild" }.configureEach { dependsOn(checkEngineRelease) }

// Gradle's connected tests uninstall the app when they end, which deletes
// the phone's Library: script/android-test.sh installs and runs them instead.
tasks.matching { it.name.startsWith("connected") }.configureEach {
    doFirst {
        throw GradleException("$name uninstalls the app when it ends, deleting the phone's Library: run `just android-test`")
    }
}

// The rules the compiler doesn't hold, the same as iOS's (script/check-phone-rules.sh).
val checkRules by tasks.registering(Exec::class) {
    description = "Checks the app's threads and dispatchers (ADR-143, ADR-173)"
    commandLine("bash", rootDir.parentFile.resolve("script/check-phone-rules.sh").path, "android")
}
tasks.named("preBuild") { dependsOn(checkRules) }

// The repository's LICENSE.md and THIRD_PARTY_NOTICES.txt, as assets.
val licenses by tasks.registering(Copy::class) {
    from(rootDir.parentFile.resolve("LICENSE.md"), rootDir.parentFile.resolve("THIRD_PARTY_NOTICES.txt"))
    into(layout.buildDirectory.dir("generated/licenses"))
}
tasks.named("preBuild") { dependsOn(licenses) }

// A release ships only libraries the notices list (script/android-licenses.sh).
val checkLicenses by tasks.registering {
    description = "Checks licenses/android-libraries.txt lists the release build's libraries"
    val listed = rootDir.parentFile.resolve("licenses/android-libraries.txt")
    val shipped = configurations.named("releaseRuntimeClasspath").flatMap { c ->
        c.incoming.resolutionResult.rootComponent.map {
            c.incoming.resolutionResult.allComponents.mapNotNull { component ->
                (component.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)?.let { "${it.group}:${it.module}:${it.version}" }
            }.toSortedSet().toList()
        }
    }
    inputs.file(listed)
    doLast {
        val names = listed.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('\t') }.toSortedSet().toList()
        if (names != shipped.get()) {
            throw GradleException(
                "licenses/android-libraries.txt is out of date: run script/android-licenses.sh, then script/notices.sh\n" +
                    "  not listed: ${shipped.get() - names.toSet()}\n  no longer shipped: ${names - shipped.get().toSet()}",
            )
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkLicenses) }

dependencies {
    // The generated bindings call JNA, coroutines and AndroidX annotations.
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.annotation:annotation:1.11.0")

    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("junit:junit:4.13.2")
    // The end-to-end test drives the app through Compose (`EndToEndTest`).
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.11.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:core:1.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
