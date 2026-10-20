pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "Entercom"
include(":core", ":loop")
// The BLE transport (A3).
include(":ble")
// The Field Radio design system and its debug-only component catalog (A6).
include(":ui", ":catalog")

// Platform Opus codec and pure signal helpers (A3).
include(":voice")

// The installable Entercom app (A3).
include(":app")

// On-device wake and command recognition.
include(":listen")
