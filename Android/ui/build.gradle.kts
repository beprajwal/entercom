// The Field Radio design system (android spec §10): theme tokens, type,
// spacing and the shared components, in Compose. Foundation only: no
// Material visuals anywhere in the product.
// AGP 9 compiles Kotlin itself (built-in Kotlin), so no kotlin-android plugin.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.beprajwal.entercom.ui"
    compileSdk = 35

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    lint {
        // Versions are pinned by the spec (SDK 35, the fixture toolchain), not by "newest".
        // Version freshness is Dependabot's job; lint must not go red by date (AndroidGradlePluginVersion).
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
        warningsAsErrors = true
        checkTestSources = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // Screenshot goldens live in src/test/screenshots. `./gradlew :ui:check`
                // compares against them; -Proborazzi.record=true rewrites them.
                // They are recorded on macOS, and Robolectric's native text
                // rasterisation differs per host OS, so elsewhere (Linux CI) the
                // screenshot tests only render: neither record nor verify runs.
                val record = providers.gradleProperty("roborazzi.record").orNull == "true"
                val mac = System.getProperty("os.name").startsWith("Mac")
                it.systemProperty("roborazzi.test.record", record.toString())
                it.systemProperty("roborazzi.test.verify", (!record && mac).toString())
                it.inputs.dir("src/test/screenshots")
            }
        }
    }
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2026.11.01")
    api(compose)
    api("androidx.compose.foundation:foundation")
    api("androidx.compose.ui:ui")

    testImplementation(compose)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.79.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
