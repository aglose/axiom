// Gradle 9.x Isolated Projects & Configuration Cache compliant init script that applies Axiom's
// method-level test selection directly inside Gradle Test tasks.
//
// Usage:
//   ./gradlew -I "$(axiom path filter-init)" \
//     -Daxiom.selected.file=/path/to/selected-by-module.tsv \
//     testDebugUnitTest
//
// Configuration cache: the selection file is read only while tasks EXECUTE, never while the build
// is configured. The only configuration inputs of this script are the PATH of the selection file
// (-Daxiom.selected.file, or the AXIOM_SELECTED_FILE environment variable) and the script itself,
// so a new selection written to the same path reuses the configuration cache. Use an absolute
// path. Without a path the script does nothing at all; with a path whose file does not exist,
// every Test task runs as it would without the script.
//
// Supports two input formats (lines are never trimmed; blank lines and lines starting with '#'
// are skipped):
//   1. Module-scoped TSV (recommended, from `axiom select --manifest ... --gradle-filter-out ...`):
//        :feature:foo\tcom.example.FooTest#myMethod
//        :feature:foo:testDebugUnitTest\tcom.example.FooTest#myMethod
//      The first column is a Gradle project path or a Gradle task path. A Test task takes the
//      lines that name its project or the task itself. A Test task that gets no line is skipped
//      (`onlyIf`), so Gradle starts no test JVM for it.
//   2. Plain test ID list (from `axiom select --out selected.txt`):
//        com.example.FooTest#myMethod
//      Applies method-level `includeTestsMatching` to every Test task.
// A file is module-scoped as soon as one of its lines contains a tab; lines without a tab are
// then ignored.
//
// In both formats `failOnNoMatchingTests` is false for a filtered task. The patterns a task gets
// are one of its inputs: a task whose patterns changed runs again, a task whose patterns are the
// same may be up-to-date. -Daxiom.force.rerun=true runs filtered tasks even when up-to-date.

/**
 * What one Test task has to do, read from the selection file when the task is about to execute.
 * The first element is the mode, the rest are the patterns for `includeTestsMatching`, sorted:
 *   ["none"]            no selection file, or nothing in it: the task runs unchanged
 *   ["skip"]            module-scoped file without a line for this task: the task is skipped
 *   ["filter", p1, ...] run only the tests that match
 */
abstract class AxiomSelectionSource :
    org.gradle.api.provider.ValueSource<List<String>, AxiomSelectionSource.Params> {

    interface Params : org.gradle.api.provider.ValueSourceParameters {
        val selectionFile: org.gradle.api.provider.Property<String>
        val projectPath: org.gradle.api.provider.Property<String>
        val taskPath: org.gradle.api.provider.Property<String>
    }

    override fun obtain(): List<String> {
        val file = java.io.File(parameters.selectionFile.get())
        if (!file.isFile) return listOf("none")

        // Lines are never trimmed: a Kotlin backtick test name may end in a space, and a trimmed
        // pattern matches nothing, which (with failOnNoMatchingTests=false) silently drops the test.
        val rawLines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }
        val isModuleScoped = rawLines.any { it.contains("\t") }
        val projectPath = parameters.projectPath.get()
        val taskPath = parameters.taskPath.get()

        val selectedIds: List<String> = if (isModuleScoped) {
            rawLines.mapNotNull { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) {
                    null
                } else {
                    val owner = line.substring(0, tab)
                    if (owner == projectPath || owner == taskPath) line.substring(tab + 1) else null
                }
            }
        } else {
            rawLines
        }

        val patterns = java.util.TreeSet<String>()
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

        return when {
            patterns.isNotEmpty() -> listOf("filter") + patterns
            rawLines.isEmpty() || isModuleScoped -> listOf("skip")
            else -> listOf("none")
        }
    }
}

/** `onlyIf`: false for a Test task the module-scoped selection has no tests for. */
class AxiomHasSelectedTests(
    private val selection: org.gradle.api.provider.Provider<List<String>>
) : org.gradle.api.specs.Spec<org.gradle.api.Task> {
    override fun isSatisfiedBy(task: org.gradle.api.Task): Boolean = selection.get().first() != "skip"
}

/** `upToDateWhen`: false for a filtered Test task when -Daxiom.force.rerun=true. */
class AxiomNotForcedToRerun(
    private val selection: org.gradle.api.provider.Provider<List<String>>,
    private val forceRerun: org.gradle.api.provider.Provider<String>
) : org.gradle.api.specs.Spec<org.gradle.api.Task> {
    override fun isSatisfiedBy(task: org.gradle.api.Task): Boolean =
        !(forceRerun.orNull == "true" && selection.get().first() == "filter")
}

/** Runs before the tests of a Test task: narrows its filter to the selected tests. */
class AxiomApplySelection(
    private val selection: org.gradle.api.provider.Provider<List<String>>
) : org.gradle.api.Action<org.gradle.api.Task> {
    override fun execute(task: org.gradle.api.Task) {
        val selected = selection.get()
        if (selected.first() != "filter") return
        val filter = (task as org.gradle.api.tasks.testing.Test).filter
        filter.isFailOnNoMatchingTests = false
        for (pattern in selected.subList(1, selected.size)) {
            filter.includeTestsMatching(pattern)
        }
    }
}

gradle.lifecycle.beforeProject {
    // The path is the only thing read while configuring. The file behind it is not touched here.
    val selectedPath = System.getProperty("axiom.selected.file")
        ?: System.getenv("AXIOM_SELECTED_FILE")
        ?: return@beforeProject
    if (selectedPath.isEmpty()) return@beforeProject

    val projectPath = path
    val providerFactory = providers
    // Not read while configuring, so switching it on or off keeps the configuration cache.
    val forceRerun = providerFactory.systemProperty("axiom.force.rerun")

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val taskPath = path
        val selection = providerFactory.of(AxiomSelectionSource::class.java) {
            parameters.selectionFile.set(selectedPath)
            parameters.projectPath.set(projectPath)
            parameters.taskPath.set(taskPath)
        }
        // The filter itself is set when the task executes, after Gradle has fingerprinted the
        // task's inputs. This input is what makes a changed selection run the task again and
        // keeps results of another selection out of the build cache key.
        inputs.property("axiom.selection", selection)
        onlyIf("the axiom selection has tests for this task", AxiomHasSelectedTests(selection))
        outputs.upToDateWhen(AxiomNotForcedToRerun(selection, forceRerun))
        doFirst("axiomApplySelection", AxiomApplySelection(selection))
    }
}
