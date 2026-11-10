plugins {
    id("com.android.library") version "9.5.1" apply false
    id("com.android.application") version "9.5.1" apply false
    // Compose compiler for `ui` and `catalog`; matches AGP 9.4's built-in Kotlin.
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}

// `core` and `loop` are pure JVM code (android spec §2): no `android.*`
// imports, so the host-JVM unit tests exercise exactly what ships. `ble` and
// `voice` keep their rules pure the same way and confine the platform glue
// to packages named `android` (`…/ble/android/AndroidBleRadio.kt`), which
// the guard skips. `./gradlew check` fails if an import creeps in elsewhere.
val pureModules = setOf("core", "loop")
val platformModules = setOf("ble", "voice", "listen")

subprojects {
    if (name in pureModules || name in platformModules) {
        val platform = name in platformModules
        val sources = fileTree("src/main") {
            include("**/*.kt", "**/*.java")
            if (platform) exclude("**/android/**")
        }
        val guard = tasks.register("checkNoAndroidImports") {
            group = "verification"
            description = if (platform) {
                "Fails if code outside this module's android/ packages imports android.*"
            } else {
                "Fails if a pure module imports android.*"
            }
            inputs.files(sources)
            doLast {
                val offenders = sources.files.flatMap { file ->
                    file.readLines().withIndex()
                        .filter { (_, line) -> line.trimStart().startsWith("import android.") }
                        .map { (i, line) -> "${file.relativeTo(rootDir)}:${i + 1}: ${line.trim()}" }
                }
                if (offenders.isNotEmpty()) {
                    val where = if (platform) "outside an android/ package" else "in a pure module"
                    throw GradleException("android.* imports $where:\n" + offenders.joinToString("\n"))
                }
            }
        }
        tasks.matching { it.name == "check" }.configureEach { dependsOn(guard) }
    }
}
