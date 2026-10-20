// AGP 9 compiles Kotlin itself (built-in Kotlin), so no kotlin-android plugin.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.beprajwal.entercom.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.code.gson:gson:2.11.0")
}
