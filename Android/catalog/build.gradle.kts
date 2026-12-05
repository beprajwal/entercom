// Debug-only catalog of the `ui` design system: every component in every
// state, light and dark, and a static T1 Talk screen for comparing against
// the boards. Never released (no release variant), so release builds still
// produce exactly one APK.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.beprajwal.entercom.catalog"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.beprajwal.entercom.catalog"
        minSdk = 33
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // Board comparison renders (412 × 915 dp, the boards' phone): written, never compared.
                it.systemProperty("roborazzi.test.record", "true")
                it.systemProperty("catalog.shots", layout.buildDirectory.dir("board-shots").get().asFile.absolutePath)
            }
        }
    }

    lint {
        // Versions are pinned by the spec (SDK 35, the fixture toolchain), not by "newest".
        // Version freshness is Dependabot's job; lint must not go red by date (AndroidGradlePluginVersion).
        // targetSdk 35 is the spec's pin too (OldTargetApi).
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
        warningsAsErrors = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.enable = false }
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(project(":ui"))
    implementation("androidx.activity:activity-compose:1.10.1")
    // Real QR modules for the QR pages (the app proper encodes with ZXing too).
    implementation("com.google.zxing:core:3.5.3")

    testImplementation(platform("androidx.compose:compose-bom:2025.06.01"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.15.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.46.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.46.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
