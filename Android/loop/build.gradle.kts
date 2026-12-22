// AGP 9 compiles Kotlin itself (built-in Kotlin), so no kotlin-android plugin.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.beprajwal.entercom.loop"
    compileSdk = 35

    defaultConfig {
        minSdk = 33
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
    }
}

dependencies {
    implementation(project(":core"))
    // X25519 and Ed25519 on raw 32-byte keys (android spec §4).
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    testImplementation("junit:junit:4.13.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("com.google.code.gson:gson:2.15.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
