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
//      It does not find the classes that inherit a selected @Nested class from a superclass.
// A scoped line that is repeated after `#helper<TAB>` is there so that Gradle finds another selected test, in a
// @Nested class that this class inherits. No result is expected for the class itself.
// Mixed scoped and plain lines run unfiltered, and so does a task whose test engine Axiom does not
// support: no selection covers its tests. A selection is only a partial run, including its coverage.
//
// A scoped class that no Test task here has fails the build: the selection is stale or misrouted.
// Two other mismatches only warn, because they can be intended:
//   -Daxiom.filter.strict=true      fail when Gradle did not report a selected test
//   -Daxiom.filter.requireAll=true  fail when an owner of the selection ran no Test task here

// ONE BUILD FOR SELECTION AND TESTS: with -Daxiom.select.golden this script also makes the selection. The same
// Gradle build compiles, selects and tests, so nothing has to be configured or checked twice:
//   ./gradlew -I "$(axiomatic path export-init)" -I "$(axiomatic path filter-init)" \
//     -Daxiom.select.golden=/path/to/golden.axb -Daxiom.manifest=/path/to/classpaths.tsv \
//     -Daxiom.export.tasks=test :axiomSelect test
// Name :axiomSelect too. Gradle keeps one configuration cache entry per list of tasks, so without it this build and
// a plain `./gradlew test` replace each other's entry, and each configures the project again.
//   -Daxiom.select.command=<path>   the axiomatic command (default: axiomatic, from the PATH)
//   -Daxiom.select.target=<name>    --target of the baseline
//   -Daxiom.select.early=true       start the tests of a project before the others are compiled (experimental)
// Every Test task then waits for :axiomSelect, which waits until everything the exported Test tasks read is built.
// The selection is handed over in memory, so an old file cannot be mistaken for it. A Test task runs all of its
// tests when it is not in the manifest, and every Test task does when there is no valid selection: no baseline, an
// error, or one of these tasks left out with -x. Included builds run in full. -Daxiom.selected.file is ignored.

// These init scripts are distributed independently, so both hold this class. It reads service
// descriptors without loading project code into Gradle.
class AxiomEngineCheck {
    val noEngine = "has no JUnit Platform engine on its test runtime classpath"
    private val supported = setOf("org.junit.jupiter.engine.JupiterTestEngine", "org.junit.vintage.engine.VintageTestEngine",
        "com.tngtech.archunit.junit.internal.ArchUnitTestEngine", "com.tngtech.archunit.junit.ArchUnitTestEngine")
    // Their tests are selected by class: names of features and cases are generated or move between edits
    private val byClass = mapOf("org.spockframework.runtime.SpockEngine" to "spock",
        "io.kotest.runner.junit.platform.KotestJunitPlatformTestEngine" to "kotest")
    private val suiteEngine = "org.junit.platform.suite.engine.SuiteTestEngine"
    private val service = "META-INF/services/org.junit.platform.engine.TestEngine"
    // Most modules share most of their jars: open each jar once per build
    private val jarEngines = java.util.concurrent.ConcurrentHashMap<File, List<String>>()

    fun framework(test: org.gradle.api.tasks.testing.Test): String = when (val options = test.options) {
        is org.gradle.api.tasks.testing.junit.JUnitOptions -> "junit4"
        is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions -> {
            // Other engines on the class path do not run when the build names the engines it wants
            val others = options.includeEngines - setOf("junit-jupiter", "junit-vintage", "archunit")
            if (options.includeEngines.isEmpty() || !byClass.values.containsAll(others)) "platform"
            else (listOf("junit") + others.sorted()).joinToString("+")
        }
        is org.gradle.api.tasks.testing.testng.TestNGOptions ->
            if (options.suiteXmlFiles.isEmpty() && options.suiteXmlBuilder == null) "TestNG" else "TestNG with suite files"
        else -> options.javaClass.name
    }

    class Result(val unsupported: String? = null, val classEngines: List<String> = emptyList())

    // Use the same service descriptors for the support decision and class selection. Directories
    // can be produced by tasks, so inspect them anew for each Test classpath.
    fun inspect(framework: String, classpath: Iterable<File>, testClasses: Iterable<File>): Result {
        if (framework == "junit4" || framework == "junit") return Result()
        if (framework.startsWith("junit+")) return Result(classEngines = framework.split('+').drop(1))
        if (framework == "TestNG") return Result(coupledTestNg(classpath, testClasses), listOf("testng"))
        val engines = if (framework == "platform") classpath.flatMapTo(java.util.TreeSet()) { enginesOf(it) } else emptySet()
        val others = engines - supported - byClass.keys
        val reason = when {
            engines.isNotEmpty() && others.isEmpty() -> null
            // Convention plugins configure modules that have no tests
            classFiles(testClasses).none() -> null
            framework != "platform" -> "uses the test framework $framework"
            engines.isEmpty() -> noEngine
            others != setOf(suiteEngine) -> "uses the test engines ${others - suiteEngine}"
            // A suite chooses and configures its tests itself. The engine alone, without a suite, does nothing.
            classFiles(testClasses).any {
                String(it.readBytes(), Charsets.ISO_8859_1).contains("org/junit/platform/suite/api/")
            } -> "has JUnit Platform @Suite classes"
            else -> null
        }
        return Result(reason, engines.mapNotNull { byClass[it] }.distinct().sorted())
    }

    private class ClassFile(val name: String, val parents: List<String>, val runs: Boolean, val strings: Set<String>,
        /** It only has constructors with parameters. */
        val needsArguments: Boolean)

    /**
     * TestNG runs the suite, test and group methods, listeners and group dependencies of one class for the
     * others too. A run without that class would leave them out, and a test could pass or fail for that reason.
     * What every test class inherits from the same base class is always there.
     */
    private fun coupledTestNg(classpath: Iterable<File>, testClasses: Iterable<File>): String? {
        val classes = classFiles(testClasses).map { it.inputStream().use(::read) }.associateByTo(HashMap()) { it.name }
        val testNames = classes.keys.toSet()
        java.net.URLClassLoader(classpath.map { it.toURI().toURL() }.toTypedArray(), null).use { loader ->
            fun hierarchy(name: String, into: MutableMap<String, ClassFile>) {
                if (name.startsWith("java/") || name in into) return
                val known = classes.getOrPut(name) {
                    loader.getResourceAsStream("$name.class")?.use(::read) ?: ClassFile(name, emptyList(), false, emptySet(), false)
                }
                into[name] = known
                known.parents.forEach { hierarchy(it, into) }
            }
            val annotation = "Lorg/testng/annotations/"
            val shared = listOf("BeforeSuite", "AfterSuite", "BeforeTest", "AfterTest", "BeforeGroups", "AfterGroups", "Listeners")
                .map { "$annotation$it;" } + "dependsOnGroups"
            val runnable = testNames.filter { classes.getValue(it).runs }.map { name ->
                sortedMapOf<String, ClassFile>().also { hierarchy(name, it) }
            }.filter { types -> types.values.any { type -> type.strings.any { it.startsWith(annotation) } } }
            if (runnable.size < 2) return null
            for (types in runnable) {
                val made = types.values.firstOrNull { it.name in testNames && it.runs && it.needsArguments
                    && types.values.none { type -> "${annotation}Factory;" in type.strings } } ?: continue
                return "has the TestNG class ${made.name.replace('/', '.')}, which only a factory in another class can create"
            }
            for (types in runnable) for (type in types.values) {
                val others = runnable.filter { type.name !in it }
                if (others.isEmpty()) continue
                val what = shared.firstOrNull { it in type.strings } ?: if ("dependsOnMethods" !in type.strings) null
                    else type.strings.firstOrNull { it.contains('.') && it.substringBeforeLast('.').replace('.', '/').let { owner ->
                        owner in testNames && owner !in types
                    } }
                if (what != null) return "has ${what.removePrefix(annotation).removeSuffix(";")} in the TestNG class" +
                    " ${type.name.replace('/', '.')}, on which its other test classes can depend"
            }
        }
        return null
    }

    /** Name, supertypes, constants and constructors of a class file. */
    private fun read(input: java.io.InputStream): ClassFile {
        val data = java.io.DataInputStream(input.buffered())
        data.skipBytes(8)
        val count = data.readUnsignedShort()
        val strings = HashMap<Int, String>()
        val types = HashMap<Int, Int>()
        var i = 1
        while (i < count) {
            when (val tag = data.readUnsignedByte()) {
                1 -> strings[i] = data.readUTF()
                7 -> types[i] = data.readUnsignedShort()
                8, 16, 19, 20 -> data.skipBytes(2)
                15 -> data.skipBytes(3)
                3, 4, 9, 10, 11, 12, 17, 18 -> data.skipBytes(4)
                5, 6 -> { data.skipBytes(8); i++ }
                else -> error("[axiom] Cannot read a test class: unknown constant $tag")
            }
            i++
        }
        val access = data.readUnsignedShort()
        val typeName = { index: Int -> strings[types[index]] }
        val name = typeName(data.readUnsignedShort())!!
        val parents = listOfNotNull(typeName(data.readUnsignedShort())) +
            List(data.readUnsignedShort()) { typeName(data.readUnsignedShort())!! }
        val constructors = ArrayList<String?>()
        repeat(2) { // fields, then methods
            repeat(data.readUnsignedShort()) {
                data.skipBytes(2)
                val member = strings[data.readUnsignedShort()]
                val type = strings[data.readUnsignedShort()]
                if (member == "<init>") constructors.add(type)
                repeat(data.readUnsignedShort()) {
                    data.skipBytes(2)
                    data.skipNBytes(data.readInt().toLong())
                }
            }
        }
        return ClassFile(name, parents, access and 0x0600 == 0, strings.values.toSet(), // not abstract, no interface
            constructors.isNotEmpty() && "()V" !in constructors)
    }

    private fun classFiles(roots: Iterable<File>): Sequence<File> =
        roots.asSequence().flatMap { it.walkTopDown() }.filter { it.isFile && it.name.endsWith(".class") }

    private fun enginesOf(entry: File): List<String> = when {
        entry.path.endsWith(".jar", ignoreCase = true) && entry.isFile -> jarEngines.computeIfAbsent(entry) {
            try {
                java.util.zip.ZipFile(it).use { zip ->
                    zip.getEntry(service)?.let { e -> zip.getInputStream(e).bufferedReader().readLines() }.orEmpty()
                }
            } catch (_: java.util.zip.ZipException) {
                emptyList() // The JVM ignores such a class path entry too
            }
        }
        entry.isDirectory -> File(entry, service).takeIf { it.isFile }?.readLines().orEmpty()
        else -> emptyList()
    }.map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
}

// Compare what Gradle reported with what was asked. A requested test can be missing for a good
// reason (a tag, an exclude, @Ignore, an assumption, an empty @TestFactory), so this only warns.
class AxiomRequestedResults(private val task: org.gradle.api.Task, patterns: List<String>, private val strict: Boolean) :
    org.gradle.api.tasks.testing.TestListener {
    private val missing = patterns.filterNot { it.endsWith("$*") }.toMutableSet()

    override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
    override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) {}

    @Synchronized
    override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        val cls = test.className ?: return
        missing.remove(cls)
        val bare = "$cls.${test.name}".substringBefore('(').substringBefore('[')
        missing.remove(bare)
        missing.remove("$bare*")
        // A request for a whole class includes its nested classes
        for (i in cls.indices) if (cls[i] == '$') missing.remove(cls.substring(0, i))
    }

    @Synchronized
    override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        if (suite.parent != null || missing.isEmpty()) return
        val message = "[axiom] ${task.path}: Gradle did not report ${missing.size} selected test(s): " +
            "${missing.sorted().take(10)}. They may be disabled or excluded by the build. Check any that should have run."
        // Do not hide the test failures behind this
        check(!strict || result.resultType == org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE) { message }
        task.logger.warn(message)
    }
}

/**
 * What one Test task has to do, read from the selection file when the task is about to execute.
 * The first element is the mode, the rest are the requests, sorted. A request is three columns: the
 * kind of owner its line names (task, project or any), the class, the `includeTestsMatching` pattern. A fourth
 * column marks a helper line (see above).
 *   ["none"]            no selection file, or nothing in it: the task runs unchanged
 *   ["skip"]            module-scoped file without a line for this task: the task is skipped
 *   ["filter", r1, ...] run only the tests that match
 */
class AxiomSelectionLines {
    fun read(allLines: List<String>, projectPath: String, taskPath: String): List<String> {
        val helpers = allLines.filter { it.startsWith("#helper\t") }.map { it.removePrefix("#helper\t") }.toSet()
        val rawLines = allLines.filter { it.isNotBlank() && !it.startsWith("#") }
        val isModuleScoped = rawLines.any { it.contains("\t") }

        val selectedIds: List<Triple<String, String, String>> = if (isModuleScoped) {
            if (rawLines.any { it.indexOf('\t') <= 0 }) return listOf("none")
            rawLines.mapNotNull { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) {
                    null
                } else {
                    val owner = line.substring(0, tab)
                    val helper = if (line in helpers) "\thelper" else ""
                    when (owner) {
                        taskPath -> Triple("task", line.substring(tab + 1), helper)
                        projectPath -> Triple("project", line.substring(tab + 1), helper)
                        else -> null
                    }
                }
            }
        } else {
            rawLines.map { Triple("any", it, "") }
        }

        val requests = java.util.TreeSet<String>()
        // Gradle's pattern for a class does not run its @Nested classes
        fun addClass(owner: String, cls: String, helper: String) {
            requests.add("$owner\t$cls\t$cls$helper")
            requests.add("$owner\t$cls\t$cls$*$helper")
        }
        for ((owner, id, helper) in selectedIds) {
            if (id.startsWith("[engine:")) {
                // Extract class name from JUnit Platform unique ID ([runner:...] or [class:...])
                val cls = Regex("\\[(?:runner|class):([^\\]]+)\\]").find(id)?.groupValues?.get(1) ?: return listOf("none")
                addClass(owner, cls, helper)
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
                    // Keep Outer$Inner: a pattern for Outer alone does not run its nested classes
                    requests.add("$owner\t$cls\t$cls.$cleanMtd$helper")
                } else {
                    val cls = id.removeSuffix("#")
                    if (cls.isBlank()) return listOf("none")
                    addClass(owner, cls, helper)
                }
            }
        }

        return when {
            requests.isNotEmpty() -> listOf("filter") + requests
            rawLines.isEmpty() || isModuleScoped -> listOf("skip")
            else -> listOf("none")
        }
    }
}

// What only the whole build can tell: which owners of the selection had a Test task, and whether
// a class that one task does not have is in another. No sibling project is configured for it.
abstract class AxiomFilterScope : org.gradle.api.services.BuildService<AxiomFilterScope.Params>, AutoCloseable {
    interface Params : org.gradle.api.services.BuildServiceParameters {
        val file: org.gradle.api.provider.Property<String>
        val buildPath: org.gradle.api.provider.Property<String>
        val included: org.gradle.api.provider.ListProperty<String>
    }

    val engines = AxiomEngineCheck()
    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val found = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val absent = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val unfiltered = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var strict = false
    @Volatile private var requireAll = false

    // Index scoped requests by owner, keeping each #helper marker with its matching request.
    // A plain list applies to all tasks. Mixed or malformed owners must disable filtering for
    // everyone, so parse those files as a whole before dropping any lines.
    private class Requests(val lines: List<String>) {
        private val shared = if (lines.any { it.isNotBlank() && !it.startsWith('#') && it.indexOf('\t') <= 0 })
            AxiomSelectionLines().read(lines, "", "") else null
        private val byOwner = if (shared != null) emptyMap() else
            lines.groupBy { it.removePrefix("#helper\t").substringBefore('\t') }

        fun selection(project: String, task: String): List<String> = shared ?:
            AxiomSelectionLines().read(byOwner[project].orEmpty() + byOwner[task].orEmpty(), project, task)
    }

    // A file can change between tasks. Reuse its index only for identical bytes, even if the
    // writer preserved length and timestamps. Keep trailing spaces in Kotlin backtick names.
    private var lastFile: Pair<ByteArray, Requests>? = null

    @Synchronized
    private fun snapshot(bytes: ByteArray): Requests {
        val last = lastFile
        if (last != null && bytes.contentEquals(last.first)) return last.second
        val requests = Requests(bytes.inputStream().bufferedReader(Charsets.UTF_8).readLines())
        lastFile = bytes to requests
        return requests
    }

    // Gradle asks for a task's selection several times (inputs, onlyIf and the test action).
    private val parsed = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private class Selected(val tasks: Set<String>, val requests: Requests) {
        fun of(project: String, task: String) = if (task in tasks) requests.selection(project, task) else listOf("none")
    }
    @Volatile private var selected: Selected? = null
    @Volatile private var started = false
    private val prepared = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun start(projects: Set<String>) { expected = projects; started = true }
    fun prepared(project: String) = prepared.add(project)

    /** Whether this build itself wrote the manifest's rows of these projects, after it built their classes. */
    fun isFresh(projects: Collection<String>) = started && prepared.containsAll(projects)

    // EARLY SELECTION (-Daxiom.select.early=true). The tests of a project are selected as soon as everything they read
    // is built, while other projects still compile. The selection of the whole build is made as always and is the
    // authority: a task that has not started takes it, and check() compares it with what the other tasks were given.
    @Volatile private var expected = emptySet<String>()
    private val exportedProjects = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val early = HashMap<String, Selected>() // by project
    private val given = HashMap<String, Pair<String, List<String>>>() // task: its project, and what it was told to run
    private val whole = Any()
    private var wholeProblem: String? = null
    @Volatile private var wholeDone = false

    fun exported(project: String) = exportedProjects.add(project)

    /** Projects whose tests can be selected now, or null when the selection of the whole build can be made. */
    fun ready(): Set<String>? = synchronized(early) {
        if (wholeDone || exportedProjects.containsAll(expected)) null else exportedProjects - early.keys
    }

    fun isDecided(project: String) = wholeDone || synchronized(early) { project in early }

    fun selectEarly(projects: Set<String>, tasks: Set<String>, lines: List<String>) = synchronized(early) {
        val answer = Selected(tasks, Requests(lines))
        for (project in projects) early.putIfAbsent(project, answer)
    }

    /** Makes the selection of the whole build once. Whoever comes second waits for it. */
    fun selectWhole(select: () -> Pair<Set<String>, List<String>>?, problem: () -> String): String? = synchronized(whole) {
        if (!wholeDone) {
            val answer = select()
            synchronized(early) {
                if (answer != null) selected = Selected(answer.first, Requests(answer.second)) else wholeProblem = problem()
                wholeDone = true
            }
        }
        wholeProblem
    }

    /** Tasks that were told to run less than the selection of the whole build asks for. */
    fun check(): List<String> = synchronized(early) {
        given.filter { (task, told) ->
            val (project, was) = told
            if (was.first() == "none") return@filter false
            val now = selected?.of(project, task) ?: return@filter true
            when (now.first()) {
                "none" -> true
                "skip" -> false
                else -> now.drop(1).any { request ->
                    val (owner, cls) = request.split('\t')
                    request !in was && "$owner\t$cls\t$cls" !in was
                }
            }
        }.keys.sorted()
    }

    /** "none" runs every test when the selection does not cover the task. */
    fun selection(project: String, task: String, path: String): List<String> {
        if (path.isNotEmpty()) return parsed.computeIfAbsent(task) {
            val file = File(path)
            if (file.isFile) snapshot(file.readBytes()).selection(project, task) else listOf("none")
        }
        return synchronized(early) {
            given.getOrPut(task) {
                project to ((if (wholeDone) selected else early[project])?.of(project, task) ?: listOf("none"))
            }.second
        }
    }

    fun observe(project: String, task: String, strict: Boolean, requireAll: Boolean) {
        seen.add(project)
        seen.add(task)
        this.strict = strict
        this.requireAll = requireAll
    }

    /** [project] is empty for a plain list, which names no owner. */
    fun requested(project: String, cls: String, present: Boolean) {
        (if (present) found else absent).add("$project\t$cls")
    }

    fun runUnfiltered(task: String) = unfiltered.add(task)
    fun isUnfiltered(task: String) = task in unfiltered

    override fun close() {
        val logger = org.gradle.api.logging.Logging.getLogger("axiom")
        val (plain, scoped) = (absent - found).sorted().partition { it.startsWith("\t") }
        val nowhere = "are in no Test task that ran:"
        val advice = "Compile the tests, run 'axiomatic select' again and run every Test task it names."
        check(scoped.isEmpty()) {
            "[axiom] Selected test classes $nowhere ${scoped.take(10).map { it.replace('\t', ' ') }}. $advice"
        }
        if (plain.isNotEmpty()) {
            val message = "[axiom] Selected test classes $nowhere ${plain.take(10).map { it.trim() }}. $advice"
            check(!strict) { message }
            logger.warn(message)
        }
        val file = parameters.file.orNull?.let { File(it) }
        val lines = selected?.requests?.lines ?: if (file != null && file.isFile) file.readLines() else return
        val prefix = parameters.buildPath.get()
        val included = parameters.included.get()
        val missing = mutableSetOf<String>()
        for (line in lines) {
            if (line.startsWith('#') || '\t' !in line) continue
            val owner = line.substringBefore('\t')
            if ((owner == prefix || owner.startsWith("$prefix:")) && owner !in seen &&
                included.none { owner == it || owner.startsWith("$it:") }) missing.add(owner)
        }
        if (missing.isEmpty()) return
        val message = "[axiom] The selection has tests for ${missing.size} project(s) or task(s) that ran no Test task in this" +
            " build: ${missing.sorted().take(10)}. Run their tests in another job, or add their Test tasks to this build."
        check(!requireAll) { message }
        logger.warn(message)
    }
}

/** `onlyIf`: false for a Test task the module-scoped selection has no tests for. */
class AxiomHasSelectedTests(
    private val scope: org.gradle.api.provider.Provider<AxiomFilterScope>,
    private val projectPath: String,
    private val taskPath: String,
    private val selection: org.gradle.api.provider.Provider<List<String>>,
    private val strict: org.gradle.api.provider.Provider<String>,
    private val requireAll: org.gradle.api.provider.Provider<String>
) : org.gradle.api.specs.Spec<org.gradle.api.Task> {
    override fun isSatisfiedBy(task: org.gradle.api.Task): Boolean {
        val scope = scope.get()
        scope.observe(projectPath, taskPath, strict.orNull == "true", requireAll.orNull == "true")
        val selected = selection.get()
        val mode = selected.first()
        if (mode == "none") return true
        val test = task as org.gradle.api.tasks.testing.Test
        val framework = scope.engines.framework(test)
        val inspection = scope.engines.inspect(framework, test.classpath, test.testClassesDirs)
        val reason = inspection.unsupported
        if (reason != null && !(mode == "skip" && reason == scope.engines.noEngine)) {
            // The exporter leaves such a task out, so no selection can ask for its tests
            task.logger.warn("[axiom] ${task.path} $reason, which Axiomatic does not support. Running all of its tests.")
            scope.runUnfiltered(taskPath)
            return true
        }
        if (mode == "skip") return false
        // Every line of a plain list applies to every task. It cannot say that a new spec is missing from it
        if (inspection.classEngines.isNotEmpty() && selected.any { it.startsWith("any\t") }) {
            task.logger.warn("[axiom] ${task.path} has TestNG, Spock or Kotest tests, which need a selection made with" +
                " 'axiomatic select --manifest ... --gradle-filter-out ...'. Running all of its tests.")
            scope.runUnfiltered(taskPath)
            return true
        }
        val classes = AxiomTestClasses(test)
        val stale = java.util.TreeSet<String>()
        for (request in selected.drop(1)) {
            if (request.endsWith("\thelper")) continue
            val (owner, cls) = request.split('\t')
            val present = classes.has(cls)
            if (owner != "task") scope.requested(if (owner == "any") "" else projectPath, cls, present)
            else if (!present) stale.add(cls)
        }
        if (stale.isNotEmpty()) {
            val message = "[axiom] Cannot filter ${task.path}: it has no test classes ${stale.take(10)}." +
                " The selection belongs to another build or task: run 'axiomatic select' again."
            // Gradle otherwise hides the onlyIf cause unless --stacktrace was passed.
            task.logger.error(message)
            throw GradleException(message)
        }
        return true
    }
}

/** The classes a Test task can run. The build may exclude some of them; those are still its own. */
class AxiomTestClasses(private val test: org.gradle.api.tasks.testing.Test) {
    private val dirs = test.testClassesDirs.files
    private val others by lazy { // class files that are not under a plain directory, such as a zipTree
        val paths = HashSet<String>()
        test.testClassesDirs.asFileTree.visit { if (!isDirectory) paths.add(path) }
        paths
    }

    fun has(cls: String): Boolean {
        // JUnit reaches a @Nested class through its outer class
        val names = listOf(cls) + cls.indices.filter { it > 0 && cls[it] == '$' }.map { cls.substring(0, it) }
        val paths = names.map { it.replace('.', '/') + ".class" }
        return paths.any { path -> dirs.any { File(it, path).isFile } } || paths.any { it in others }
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
    private val scope: org.gradle.api.provider.Provider<AxiomFilterScope>,
    private val taskPath: String,
    private val strict: org.gradle.api.provider.Provider<String>,
    private val selection: org.gradle.api.provider.Provider<List<String>>
) : org.gradle.api.Action<org.gradle.api.Task> {
    override fun execute(task: org.gradle.api.Task) {
        val selected = selection.get()
        if (selected.first() != "filter" || scope.get().isUnfiltered(taskPath)) return
        val test = task as org.gradle.api.tasks.testing.Test
        val filter = test.filter
        filter.isFailOnNoMatchingTests = false
        val classes = AxiomTestClasses(test)
        val requests = selected.drop(1).map { it.split('\t') }
        val patterns = requests.map { it[2] }
        val expected = requests.filter { request ->
            val (_, cls, pattern) = request
            if (request.size == 3) classes.has(cls) else pattern != cls && pattern != "$cls$*"
        }
        task.logger.lifecycle("[axiom] ${task.path}: partial run, coverage applies only to executed tests")
        task.addTestListener(AxiomRequestedResults(
            task, expected.map { it[2] }, strict.orNull == "true"))
        for (pattern in patterns) {
            filter.includeTestsMatching(pattern)
        }
    }
}

/** The selection of one Test task. A one-build selection becomes available only after :axiomSelect. */
class AxiomSelectionOfTask(private val projectPath: String, private val taskPath: String, private val file: String) :
    org.gradle.api.Transformer<List<String>, AxiomFilterScope> {
    override fun transform(scope: AxiomFilterScope): List<String> = scope.selection(projectPath, taskPath, file)
}

class AxiomStartSelection(
    private val scope: org.gradle.api.provider.Provider<AxiomFilterScope>, private val files: List<String>,
    private val projects: Set<String>
) : org.gradle.api.Action<org.gradle.api.Task> {
    override fun execute(task: org.gradle.api.Task) {
        // The export appends to the manifest
        for (file in files) java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file))
        scope.get().start(projects)
    }
}

class AxiomPrepared(
    private val scope: org.gradle.api.provider.Provider<AxiomFilterScope>, private val projectPath: String
) : org.gradle.api.Action<org.gradle.api.Task> {
    override fun execute(task: org.gradle.api.Task) { scope.get().prepared(projectPath) }
}

class AxiomExported(
    private val scope: org.gradle.api.provider.Provider<AxiomFilterScope>, private val projectPath: String
) : org.gradle.api.Action<org.gradle.api.Task> {
    override fun execute(task: org.gradle.api.Task) { scope.get().exported(projectPath) }
}

/** One early selection at a time: the projects that get ready meanwhile share the next one. */
abstract class AxiomSelectTurn : org.gradle.api.services.BuildService<org.gradle.api.services.BuildServiceParameters.None>

/** Runs `axiomatic select` on what this build just compiled. Whatever goes wrong here, all tests run. */
abstract class AxiomSelectTask : org.gradle.api.DefaultTask() {
    @get:org.gradle.api.tasks.Internal abstract val scope: org.gradle.api.provider.Property<AxiomFilterScope>
    @get:org.gradle.api.tasks.Internal abstract val command: org.gradle.api.provider.Property<String>
    @get:org.gradle.api.tasks.Internal abstract val repo: org.gradle.api.provider.Property<String>
    @get:org.gradle.api.tasks.Internal abstract val golden: org.gradle.api.provider.Property<String>
    @get:org.gradle.api.tasks.Internal abstract val target: org.gradle.api.provider.Property<String>
    @get:org.gradle.api.tasks.Internal abstract val manifest: org.gradle.api.provider.Property<String>
    @get:org.gradle.api.tasks.Internal abstract val filterFile: org.gradle.api.provider.Property<String>
    @get:org.gradle.api.tasks.Internal abstract val idsFile: org.gradle.api.provider.Property<String>
    /** The project to select for early. Without it, for the whole build. */
    @get:org.gradle.api.tasks.Internal abstract val earlyProject: org.gradle.api.provider.Property<String>
    @get:javax.inject.Inject abstract val exec: org.gradle.process.ExecOperations

    private class Problem(message: String) : Exception(message)

    @org.gradle.api.tasks.TaskAction
    fun select() {
        val scope = scope.get()
        if (earlyProject.isPresent) return selectEarly(scope)
        val problem = selectWhole(scope)
        val short = scope.check()
        if (short.isNotEmpty()) throw GradleException("[axiom] The early selection of ${short.take(10)} left out tests" +
            (if (problem == null) " that the selection of the whole build asks for." else ", and there is no selection of the" +
                " whole build to check it with: $problem.") + " Run the build again without -Daxiom.select.early.")
        if (problem != null) logger.warn("[axiom] WARNING: No selection, so all tests run: $problem")
    }

    private fun selectWhole(scope: AxiomFilterScope): String? {
        var problem = ""
        return scope.selectWhole({
            try {
                run(File(manifest.get()), filterFile.get(), idsFile.get(), false)
            } catch (e: Exception) {
                problem = if (e is Problem) e.message!! else "${e.javaClass.simpleName}: ${e.message}"
                null
            }
        }, { problem })
    }

    private fun selectEarly(scope: AxiomFilterScope) {
        // A project that still compiles can replace a class file while it is read, and then the selection fails
        repeat(3) {
            if (scope.isDecided(earlyProject.get())) return
            val projects = scope.ready()
            if (projects == null) {
                selectWhole(scope)
                return
            }
            try {
                val part = File(manifest.get() + ".early")
                copyRows(File(manifest.get()), part, projects)
                val (tasks, lines) = if (part.length() == 0L) emptySet<String>() to emptyList() else
                    run(part, "$part.filter", "$part.selected", true)
                scope.selectEarly(projects, tasks, lines)
                return
            } catch (e: Exception) {
                logger.info("[axiom] No early selection: ${e.message}")
            }
        }
        if (!scope.isDecided(earlyProject.get())) {
            logger.warn("[axiom] WARNING: No early selection, so all tests of ${earlyProject.get()} run. See --info for the reason.")
            scope.selectEarly(setOf(earlyProject.get()), emptySet(), emptyList())
        }
    }

    /** Other projects still append to the manifest: only the rows of these are known to be complete. */
    private fun copyRows(from: File, to: File, projects: Set<String>) {
        for (suffix in listOf("", ".env")) {
            val source = File(from.path + suffix)
            val target = java.nio.file.Paths.get(to.path + suffix)
            java.nio.file.Files.deleteIfExists(target)
            if (!source.isFile && suffix.isNotEmpty()) continue
            // The environment of a test task can hold secrets
            try {
                java.nio.file.Files.createFile(target, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))
            } catch (_: UnsupportedOperationException) {
            }
            val rows = if (source.isFile) source.readLines().filter { it.substringBefore('\t') in projects } else emptyList()
            target.toFile().writeText(rows.joinToString("") { it + "\n" })
        }
    }

    /** The exported test tasks and the lines that say what they have to run. */
    private fun run(rows: File, filterFile: String, idsFile: String, partial: Boolean): Pair<Set<String>, List<String>> {
        if (!File(golden.get()).isFile) throw Problem("there is no baseline at ${golden.get()}")
        if (!rows.isFile) throw Problem("no Test task was exported")
        // Columns 1 and 2: project path and task name
        val owners = rows.readLines().filter { it.isNotEmpty() }.map { it.split('\t') }
        val projects = owners.map { it[0] }.toSet()
        val tasks = owners.map { it[0].removeSuffix(":") + ":" + it[1] }.toSet()
        if (!scope.get().isFresh(projects)) throw Problem("axiomStartSelection or axiomPrepareTests did not run")
        val args = mutableListOf(command.get(), "select", "--repo", repo.get(), "--golden", golden.get(),
            "--manifest", rows.path, "--gradle-filter-out", filterFile, "--out", idsFile)
        for (old in listOf(filterFile, idsFile)) java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(old))
        if (partial) args += "--partial-manifest"
        if (target.isPresent) args += listOf("--target", target.get())
        val exit = exec.exec {
            workingDir = File(repo.get())
            commandLine(args)
            isIgnoreExitValue = true
        }.exitValue
        if (exit != 0) throw Problem("axiomatic select ended with exit code $exit")
        val filter = File(filterFile)
        val ids = File(idsFile)
        if (!filter.isFile || !ids.isFile) throw Problem("axiomatic select wrote no selection")
        val lines = filter.readLines()
        var hasRequests = false
        for (line in lines) {
            if (line.isBlank() || line.startsWith("#")) continue
            val owner = line.substringBefore('\t', "")
            if (owner !in projects && owner !in tasks) throw Problem("the selection names no exported Test task in the line '$line'")
            if (line.substringAfter('\t', "").isBlank()) throw Problem("the selection has an empty test ID for '$owner'")
            hasRequests = true
        }
        if (!hasRequests && ids.length() > 0) throw Problem("the selection has tests but no Test task for them")
        return tasks to lines
    }
}

gradle.lifecycle.beforeProject {
    val projectPath = project.buildTreePath
    val golden = System.getProperty("axiom.select.golden").orEmpty()
    val selects = golden.isNotEmpty()
    // The selection covers the build that Gradle was started for, not the ones it includes
    if (selects && projectPath != project.path) return@beforeProject
    // The path is the only thing read while configuring. The file behind it is not touched here.
    val selectedPath = if (selects) "" else System.getProperty("axiom.selected.file")
        ?: System.getenv("AXIOM_SELECTED_FILE")
        ?: return@beforeProject
    if (selectedPath.isEmpty() && !selects) return@beforeProject

    val providerFactory = providers
    val buildScope = project.gradle.sharedServices.registerIfAbsent("axiomFilterScope", AxiomFilterScope::class.java) {
        val prefix = projectPath.removeSuffix(project.path)
        if (!selects) parameters.file.set(selectedPath)
        parameters.buildPath.set(prefix)
        parameters.included.set(project.gradle.includedBuilds.map { "$prefix:${it.name}" })
    }
    // Leaving one of these tasks out with -x must run all tests, so then nothing is selected early
    val early = selects && System.getProperty("axiom.select.early") == "true" &&
        gradle.startParameter.excludedTaskNames.none { it.substringAfterLast(':').startsWith("a") } // Gradle also takes abbreviations
    // Only absolute Test task paths unambiguously name their projects. For bare names, options or
    // unknown paths keep the full graph and let the exporter interpret and validate the request.
    val requested = (System.getProperty("axiom.export.tasks") ?: System.getenv("AXIOM_EXPORT_TASKS")).orEmpty()
        .split(Regex("[,\\s]+")).filter { it.isNotBlank() }
    val owners = if (requested.isNotEmpty() && requested.all { it.startsWith(':') })
        requested.map { it.substringBeforeLast(':') }.toSet() else null
    if (selects) {
        val manifest = System.getProperty("axiom.manifest")
            ?: throw GradleException("[axiom] -Daxiom.select.golden also needs -Daxiom.manifest=<file>, a file of this build alone.")
        // The export script would take a relative path from another directory
        if (!File(manifest).isAbsolute || !File(golden).isAbsolute) {
            throw GradleException("[axiom] -Daxiom.select.golden and -Daxiom.manifest must be absolute paths.")
        }
        if (project.path == ":") {
            // Only the paths of the other projects: isolated projects may not look any further
            val projects = project.allprojects.map { it.path.removeSuffix(":") }.toSet()
            val exports = if (owners != null && projects.containsAll(owners)) owners else projects
            val start = tasks.register("axiomStartSelection") {
                usesService(buildScope)
                doLast(AxiomStartSelection(buildScope, listOf("", ".env", ".filter", ".selected").map { manifest + it },
                    exports.map { it.ifEmpty { ":" } }.toSet()))
            }
            tasks.register("axiomSelect", AxiomSelectTask::class.java) {
                group = "verification"
                description = "Selects the tests that the changes since the axiomatic baseline can affect."
                dependsOn(start)
                dependsOn(exports.map { "$it:axiomExportClasspath" })
            }
        }
        if (early) {
            val turn = gradle.sharedServices.registerIfAbsent("axiomSelectTurn", AxiomSelectTurn::class.java) {
                maxParallelUsages.set(1)
            }
            tasks.register("axiomSelectEarly", AxiomSelectTask::class.java) {
                description = "Selects the tests of this project while other projects may still compile."
                dependsOn("axiomExportClasspath")
                finalizedBy(":axiomSelect")
                usesService(turn)
                earlyProject.set(projectPath)
            }
        }
        val rootDir = project.rootDir.path
        tasks.withType(AxiomSelectTask::class.java).configureEach {
            usesService(buildScope)
            scope.set(buildScope)
            command.set(System.getProperty("axiom.select.command") ?: "axiomatic")
            repo.set(rootDir)
            this.golden.set(golden)
            System.getProperty("axiom.select.target")?.let { target.set(it) }
            this.manifest.set(manifest)
            filterFile.set("$manifest.filter")
            idsFile.set("$manifest.selected")
        }
        tasks.configureEach {
            if (name == "axiomExportClasspath") {
                dependsOn(":axiomStartSelection")
                usesService(buildScope)
                doLast(AxiomExported(buildScope, projectPath))
            }
            if (name == "axiomPrepareTests") {
                usesService(buildScope)
                doLast(AxiomPrepared(buildScope, projectPath))
            }
        }
    }
    // Not read while configuring, so switching it on or off keeps the configuration cache.
    val forceRerun = providerFactory.systemProperty("axiom.force.rerun")
    val strict = providerFactory.systemProperty("axiom.filter.strict")
    val requireAll = providerFactory.systemProperty("axiom.filter.requireAll")

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val taskPath = projectPath.removeSuffix(":") + ":" + name
        // A project that exports nothing of its own waits like before: its tests are not selected
        if (selects) dependsOn(if (early && (owners == null || projectPath.removeSuffix(":") in owners)) "axiomSelectEarly" else ":axiomSelect")
        val selection = buildScope.map(AxiomSelectionOfTask(projectPath, taskPath, selectedPath))
        // The filter itself is set when the task executes, after Gradle has fingerprinted the
        // task's inputs. This input is what makes a changed selection run the task again and
        // keeps results of another selection out of the build cache key.
        // A non-strict result cannot satisfy a strict run. Keep this in the same input so the exporter
        // excludes both from the fingerprint of what tests read, including with older export scripts.
        inputs.property("axiom.selection", selection.zip(strict.orElse("false")) { requests, flag ->
            if (flag == "true") listOf("strict") + requests else requests
        })
        usesService(buildScope)
        onlyIf("the axiom selection has tests for this task",
            AxiomHasSelectedTests(buildScope, projectPath, taskPath, selection, strict, requireAll))
        outputs.upToDateWhen(AxiomNotForcedToRerun(selection, forceRerun))
        doFirst("axiomApplySelection", AxiomApplySelection(buildScope, taskPath, strict, selection))
    }
}
