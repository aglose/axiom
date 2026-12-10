// 100% Gradle 9.x Isolated Projects & Configuration Cache compliant init script that applies
// Axiom's method-level test selection directly inside Gradle Test tasks.
//
// Usage:
//   ./gradlew -I "$(axiom path filter-init)" \
//     -Daxiom.selected.file=/path/to/selected-by-module.tsv \
//     testDebugUnitTest
//
// Supports two input formats:
//   1. Module-indexed TSV (recommended, from `axiom select --manifest ... --gradle-filter-out ...`):
//        :feature:foo\tcom.example.FooTest#myMethod
//      Modules with 0 selected tests are disabled (`enabled = false`) at configuration time so
//      Gradle skips spinning up worker JVMs for unaffected modules completely!
//   2. Plain test ID list (from `axiom select --out selected.txt`):
//        com.example.FooTest#myMethod
//      Applies method-level `includeTestsMatching` across Test tasks with failOnNoMatchingTests=false.

gradle.lifecycle.beforeProject {
    val selectedPath = System.getProperty("axiom.selected.file")
        ?: System.getenv("AXIOM_SELECTED_FILE")
        ?: return@beforeProject
    val file = java.io.File(selectedPath)
    if (!file.isFile) return@beforeProject

    // Lines are never trimmed: a Kotlin backtick test name may end in a space, and a trimmed
    // pattern matches nothing, which (with failOnNoMatchingTests=false) silently drops the test.
    val rawLines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }
    val isModuleScoped = rawLines.any { it.contains("\t") }
    val modPath = project.path

    val selectedIds: List<String> = if (isModuleScoped) {
        rawLines.mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab > 0 && line.substring(0, tab) == modPath) line.substring(tab + 1) else null
        }
    } else {
        rawLines
    }

    val patterns = LinkedHashSet<String>()
    for (id in selectedIds) {
        if (id.startsWith("[engine:")) {
            // Extract class name from JUnit Platform unique ID ([runner:...] or [class:...])
            val m = Regex("\\[(?:runner|class):([^\\]]+)\\]").find(id)
            if (m != null) {
                patterns.add(m.groupValues[1])
            }
        } else {
            val hash = id.indexOf('#')
            if (hash > 0 && hash < id.length - 1) {
                val cls = id.substring(0, hash)
                val mtd = id.substring(hash + 1)
                // Parameterized names: keep the method name and wildcard the rest, so the pattern
                // never contains parameter text (`myTest[0]` -> `myTest*`, JUnitParams
                // `adds(1.5, 2) [0]` -> `adds*`). A '.' in parameter text would otherwise be read by
                // Gradle as a package separator and the test would silently not match.
                val cut = mtd.indexOfFirst { it == '[' || it == '(' }
                val cleanMtd = if (cut > 0) mtd.substring(0, cut) + "*" else mtd
                patterns.add("$cls.$cleanMtd")
            } else {
                patterns.add(id)
            }
        }
    }

    val disableUnmatchedModule = isModuleScoped && patterns.isEmpty()
    val forceRerun = System.getProperty("axiom.force.rerun") == "true"

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        if (disableUnmatchedModule) {
            enabled = false
        } else if (patterns.isNotEmpty()) {
            filter {
                isFailOnNoMatchingTests = false
                for (p in patterns) {
                    includeTestsMatching(p)
                }
            }
            if (forceRerun) {
                outputs.upToDateWhen { false }
            }
        }
    }
}
