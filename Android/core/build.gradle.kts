// AGP 9 compiles Kotlin itself (built-in Kotlin), so no kotlin-android plugin.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.beprajwal.entercom.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 33
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The golden vectors ride along as assets of the instrumentation APK
    // (`PayloadVectorsDeviceTest` reads payloads.json on the device).
    sourceSets {
        named("androidTest") { assets.directories.add(rootProject.file("../fixtures").path) }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Versions are pinned by the spec (SDK 35, the fixture toolchain), not by "newest".
        // Version freshness is Dependabot's job; lint must not go red by date (AndroidGradlePluginVersion).
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
        warningsAsErrors = true
    }

    testOptions {
        unitTests.all {
            // The golden vectors the Swift tests export (android spec §3).
            val fixtures = rootProject.file("../fixtures")
            it.systemProperty("entercom.fixtures", fixtures.absolutePath)
            it.inputs.dir(fixtures)
        }
    }
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
        // The tests drive virtual time (runCurrent, advanceTimeBy) and check
        // closed channels; both APIs carry opt-in markers.
        optIn.addAll("kotlinx.coroutines.ExperimentalCoroutinesApi", "kotlinx.coroutines.DelicateCoroutinesApi")
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    // The mesh simulator seals with the real LoopCipher (`:loop` depends on
    // `:core`'s main sources only, so there is no cycle).
    testImplementation(project(":loop"))
    // The loop-mesh suite forges a loop end with a stranger's Ed25519 key.
    testImplementation("com.google.crypto.tink:tink-android:1.24.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.google.code.gson:gson:2.15.0")
    testImplementation("com.google.code.gson:gson:2.15.0")
}
