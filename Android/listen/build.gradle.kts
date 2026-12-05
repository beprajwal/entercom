plugins { id("com.android.library") }
android {
    namespace = "com.beprajwal.entercom.listen"
    compileSdk = 35
    defaultConfig { minSdk = 33; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    sourceSets { named("androidTest") { assets.directories.add(rootProject.file("../fixtures").path) } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    // Version freshness is Dependabot's job; a lint result must not depend on the date.
    lint { disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion"); warningsAsErrors = true }
    testOptions { unitTests.all {
        val fixtures = rootProject.file("../fixtures")
        it.systemProperty("entercom.fixtures", fixtures.absolutePath)
        it.inputs.dir(fixtures)
    } }
}
kotlin { compilerOptions { allWarningsAsErrors.set(true) } }
dependencies {
    api(project(":voice"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.code.gson:gson:2.11.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
