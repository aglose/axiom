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
// Mixed scoped and plain lines run unfiltered. Selected tasks require a matching Gradle
// result for every pattern. A selection is only a partial run, including its coverage.

// These init scripts are distributed independently. Check service descriptors without loading
// project code into Gradle. A new engine may have no baseline witnesses or JUnit annotations.
class AxiomEngineCheck {
    fun requireSupported(task: String, framework: String, classpath: Iterable<File>) {
        fun unsupported(reason: String): Nothing = throw GradleException(
            "[axiom] $task: $reason. Run this task in Gradle without Axiom selection."
        )
        if (framework == "junit4") return
        if (framework != "platform") unsupported("unsupported test framework $framework")
        val service = "META-INF/services/org.junit.platform.engine.TestEngine"
        val engines = mutableSetOf<String>()
        for (entry in classpath) {
            val providers = when {
                entry.isDirectory -> File(entry, service).takeIf { it.isFile }?.readLines()
                entry.isFile && entry.extension.equals("jar", ignoreCase = true) ->
                    java.util.zip.ZipFile(entry).use { zip ->
                        zip.getEntry(service)?.let { zip.getInputStream(it).bufferedReader().readLines() }
                    }
                else -> null
            }
            providers?.map { it.substringBefore('#').trim() }?.filter { it.isNotEmpty() }?.let { engines.addAll(it) }
        }
        val supported = setOf("org.junit.jupiter.engine.JupiterTestEngine", "org.junit.vintage.engine.VintageTestEngine",
            "com.tngtech.archunit.junit.internal.ArchUnitTestEngine")
        if (engines.size != 1 || !supported.containsAll(engines)) {
            unsupported("unsupported, mixed or unknown JUnit Platform engines $engines")
        }
    }
}

// Compare the IDs Gradle actually reported with each requested method or class. Gradle's
// failOnNoMatchingTests alone only detects the case where *all* patterns missed.
class AxiomRequestedResults(private val task: String, patterns: List<String>) :
    org.gradle.api.tasks.testing.TestListener {
    private val missing = patterns.toMutableSet()

    override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
    override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) {}

    @Synchronized
    override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        // JUnit reports disabled methods as SKIPPED. A class request also covers @Nested.
        val cls = test.className ?: return
        missing.remove(cls)
        missing.remove(cls.substringBefore('$'))
        val name = "$cls.${test.name}"
        missing.remove(name)
        val bare = name.substringBefore('(').substringBefore('[')
        missing.remove(bare)
        missing.remove("$bare*")
    }

    @Synchronized
    override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        if (suite.parent != null) return
        check(missing.isEmpty()) { "[axiom] $task: Gradle did not report requested tests ${missing.take(10)}" }
    }
}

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

        // A Kotlin backtick test name may end in a space.
        val rawLines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }
        val isModuleScoped = rawLines.any { it.contains("\t") }
        val projectPath = parameters.projectPath.get()
        val taskPath = parameters.taskPath.get()

        val selectedIds: List<String> = if (isModuleScoped) {
            if (rawLines.any { it.indexOf('\t') <= 0 }) return listOf("none")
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
                } else return listOf("none")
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
                    // Nested classes may not be discoverable on their own. Run the outer class.
                    if ('$' in cls) patterns.add(cls.substringBefore('$'))
                    else patterns.add("$cls.$cleanMtd")
                } else {
                    if (id.isBlank()) return listOf("none")
                    patterns.add(id.substringBefore('$'))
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

// A task-scoped selection whose owner vanished must not turn into a successful all-skipped run.
// Check the union across projects in this build without configuring any sibling project.
abstract class AxiomFilterScope : org.gradle.api.services.BuildService<AxiomFilterScope.Params>, AutoCloseable {
    interface Params : org.gradle.api.services.BuildServiceParameters {
        val file: org.gradle.api.provider.Property<String>
        val buildPath: org.gradle.api.provider.Property<String>
        val included: org.gradle.api.provider.ListProperty<String>
    }

    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun observe(project: String, task: String) {
        seen.add(project)
        seen.add(task)
    }

    override fun close() {
        val file = File(parameters.file.get())
        if (!file.isFile) return
        val prefix = parameters.buildPath.get()
        val included = parameters.included.get()
        val missing = mutableSetOf<String>()
        file.forEachLine { line ->
            if (line.startsWith('#') || '\t' !in line) return@forEachLine
            val owner = line.substringBefore('\t')
            if ((owner == prefix || owner.startsWith("$prefix:")) && owner !in seen &&
                included.none { owner == it || owner.startsWith("$it:") }) missing.add(owner)
        }
        check(missing.isEmpty()) { "[axiom] No Gradle Test task ran for requested selection owners $missing" }
    }
}

/** `onlyIf`: false for a Test task the module-scoped selection has no tests for. */
class AxiomHasSelectedTests(
    private val scope: org.gradle.api.provider.Provider<AxiomFilterScope>,
    private val projectPath: String,
    private val taskPath: String,
    private val selection: org.gradle.api.provider.Provider<List<String>>
) : org.gradle.api.specs.Spec<org.gradle.api.Task> {
    override fun isSatisfiedBy(task: org.gradle.api.Task): Boolean {
        scope.get().observe(projectPath, taskPath)
        val mode = selection.get().first()
        if (mode == "none") return true
        val test = task as org.gradle.api.tasks.testing.Test
        val framework = when (val options = test.options) {
            is org.gradle.api.tasks.testing.junit.JUnitOptions -> "junit4"
            is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions -> "platform"
            else -> options.javaClass.name
        }
        try {
            AxiomEngineCheck().requireSupported(task.path, framework, test.classpath)
            check(mode != "filter" || !test.candidateClassFiles.isEmpty) {
                "[axiom] ${task.path}: selected tests but no candidate test classes"
            }
        } catch (e: Exception) {
            // Gradle otherwise hides the onlyIf cause unless --stacktrace was passed.
            task.logger.error("[axiom] Cannot filter ${task.path}: ${e.message}")
            throw e
        }
        return mode != "skip"
    }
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
        filter.isFailOnNoMatchingTests = true
        val patterns = selected.drop(1)
        task.logger.lifecycle("[axiom] ${task.path}: partial run, coverage applies only to executed tests")
        task.addTestListener(AxiomRequestedResults(task.path, patterns))
        for (pattern in patterns) {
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

    val projectPath = project.buildTreePath
    val providerFactory = providers
    val buildScope = project.gradle.sharedServices.registerIfAbsent("axiomFilterScope", AxiomFilterScope::class.java) {
        val prefix = projectPath.removeSuffix(project.path)
        parameters.file.set(selectedPath)
        parameters.buildPath.set(prefix)
        parameters.included.set(project.gradle.includedBuilds.map { "$prefix:${it.name}" })
    }
    // Not read while configuring, so switching it on or off keeps the configuration cache.
    val forceRerun = providerFactory.systemProperty("axiom.force.rerun")

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val taskPath = projectPath.removeSuffix(":") + ":" + name
        val selection = providerFactory.of(AxiomSelectionSource::class.java) {
            parameters.selectionFile.set(selectedPath)
            parameters.projectPath.set(projectPath)
            parameters.taskPath.set(taskPath)
        }
        // The filter itself is set when the task executes, after Gradle has fingerprinted the
        // task's inputs. This input is what makes a changed selection run the task again and
        // keeps results of another selection out of the build cache key.
        inputs.property("axiom.selection", selection)
        usesService(buildScope)
        onlyIf("the axiom selection has tests for this task",
            AxiomHasSelectedTests(buildScope, projectPath, taskPath, selection))
        outputs.upToDateWhen(AxiomNotForcedToRerun(selection, forceRerun))
        doFirst("axiomApplySelection", AxiomApplySelection(selection))
    }
}
