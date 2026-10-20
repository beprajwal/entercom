// AGP 9 compiles Kotlin itself (built-in Kotlin), so no kotlin-android plugin.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.beprajwal.bleprobe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.beprajwal.bleprobe"
        // 33 = the non-deprecated BluetoothGatt write/notify APIs that return a status code.
        minSdk = 33
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
