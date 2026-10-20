plugins {
    id("com.android.library") version "9.4.1" apply false
    id("com.android.application") version "9.4.1" apply false
    // Compose compiler for `ui` and `catalog`; matches AGP 9.4's built-in Kotlin.
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}

// `core` and `loop` are pure JVM code (android spec §2): no `android.*`
// imports, so the host-JVM unit tests exercise exactly what ships.
// `./gradlew check` fails if one creeps in.
val pureModules = setOf("core", "loop")

subprojects {
    if (name in pureModules) {
        val sources = fileTree("src/main") { include("**/*.kt", "**/*.java") }
        val guard = tasks.register("checkNoAndroidImports") {
            group = "verification"
            description = "Fails if a pure module imports android.*"
            inputs.files(sources)
            doLast {
                val offenders = sources.files.flatMap { file ->
                    file.readLines().withIndex()
                        .filter { (_, line) -> line.trimStart().startsWith("import android.") }
                        .map { (i, line) -> "${file.relativeTo(rootDir)}:${i + 1}: ${line.trim()}" }
                }
                if (offenders.isNotEmpty()) {
                    throw GradleException("android.* imports in a pure module:\n" + offenders.joinToString("\n"))
                }
            }
        }
        tasks.matching { it.name == "check" }.configureEach { dependsOn(guard) }
    }
}
