// Gradle 9.x Isolated Projects & Configuration Cache compliant init script that exports, for each
// module's unit Test task, what `AxiomRunner` / `AxiomDaemon` need to run its tests the way Gradle
// does. Task `axiomExportClasspath` appends one TSV row per Test task to the manifest
// (-Daxiom.manifest=..., -Daxiom.export.file=..., env AXIOM_MANIFEST, default
// ${java.io.tmpdir}/axiom-classpaths.tsv):
//
//   1  modPath      Gradle project path (":feature:foo")
//   2  taskName     name of the Test task ("testDebugUnitTest")
//   3  modDir       absolute project directory
//   4  classpath    the task's test runtime classpath, joined with the platform path separator
//   5  sysPropsB64  Base64(UTF-8) of LF-separated "key=value" lines: the task's systemProperties,
//                   sorted by key, without "axiom.*" keys
//   6  maxHeap      the task's max heap ("2g"), or empty when the build sets none
//   7  launchB64    Base64(UTF-8) of LF-separated "key=value" lines that describe how Gradle
//                   launches the task's test JVMs. A key may repeat; readers ignore keys they do
//                   not know and tolerate a missing key (a getter an older Gradle does not have
//                   only omits its key). No value contains a line break.
//                     workingDir=<absolute working directory of the test JVMs>
//                     javaExecutable=<absolute path of the java binary of the task's javaLauncher>
//                     testClassesDir=<absolute path>   one line per test classes directory
//                     forkEvery=<long>                 0 when unset
//                     maxParallelForks=<int>
//                     tmpDir=<absolute path of the task's temporary directory>
//                     jvmArg=<one JVM argument>        one line per argument, in Gradle's order
//                     exclude=<pattern>                one line per Test.exclude pattern (Ant-style,
//                                                      against a class file's path in a test classes
//                                                      directory): Gradle runs no class file it matches
//                     otherTask=<name>                 one line per other Test task of the project,
//                     otherExclude=<name>:<pattern>    with its exclude patterns: a class that this
//                                                      task leaves out may run in one of them
//                     classEngine=<name>               one line per engine whose tests are selected by
//                                                      class: spock, kotest, testng
//                     testngOption=<name>=<value>      how the build configures TestNG
//                   Include patterns and include/exclude specs are not exported: without them axiom
//                   runs more classes than Gradle, never fewer.
//                   jvmArg lines are the task's allJvmArgs (jvmArgs, jvmArgumentProviders and the
//                   arguments Gradle adds itself, such as -ea and -Dfile.encoding=...) WITHOUT:
//                   -Xmx*/-Xms* (column 6), -agentlib:*, -agentpath:*, -javaagent:* of JaCoCo and
//                   of axiom itself (other Java agents, such as Mockito's, are kept), -D<key>[=...]
//                   whose key is one of the task's systemProperties (column 5) or starts with
//                   "axiom.", -cp/-classpath/--class-path with its value (column 4), and any
//                   argument that contains a line break.
//                   The process environment is never exported: it holds CI secrets.
//
// Readers must accept rows with fewer columns (older exports) and ignore columns after the 7th.
//
// Task `axiomPrepareTests` builds every input of those Test tasks without running them: the
// module's own and its dependencies' runtime jars (Android libraries run their main classes from
// runtime_library_classes_jar, not from the compiled class directories), R jars, Java resources and
// Robolectric's config. `axiomExportClasspath` depends on it, so a manifest exported in the same
// invocation as the compile step never points at jars of an older build.
//
// The system properties and launch settings are read inside providers, so Gradle reads them AFTER
// AGP's UnitTestCreationAction finishes configuring each Test task, and only plain Strings reach
// the Configuration Cache. The classpath and the test classes directories are different: they are
// carried as the task's own FileCollections and resolved in the task action, after
// `axiomPrepareTests` has built them: a classpath can hold a value mapped from the output of a task
// that has not run when the configuration cache is stored, such as AGP's
// `transform<Variant>UnitTestClassesWithAsm`, which a plugin that registers a bytecode transform for
// unit tests (`transformClassesWith`) adds, and Gradle refuses to read such a value before that task
// has run. Zero Project/Task captures inside `@TaskAction`.
//
// A Test task whose classpath or test classes directories still cannot be resolved
// FAILS the export with the task and the error: without its row, axiom could not run its tests.
// `-Daxiom.export.allowUnresolved=true` leaves such a task out with a warning instead; `axiom select
// --manifest` and `axiom run` still fail when a test they need is in it.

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

// System.getenv() while configuring makes every variable an input of the configuration cache. CI
// machines differ in variables no build uses, so an entry stored by one job never fit another. This
// copy is not an input. A task that drops inherited variables still reads all of them the tracked way,
// because which ones it drops depends on the machine.
class AxiomHostEnvironment {
    fun compareWith(taskEnv: Map<String, Any?>): Map<String, String> {
        val host = HashMap(ProcessBuilder().environment())
        return if (taskEnv.keys.containsAll(host.keys)) host else System.getenv()
    }
}

// A short name may be present in only one of many projects. Check requests once all the
// exports have run, without reaching into other projects from an isolated project.
abstract class AxiomExportScope : org.gradle.api.services.BuildService<AxiomExportScope.Params>, AutoCloseable {
    interface Params : org.gradle.api.services.BuildServiceParameters {
        val requested: org.gradle.api.provider.SetProperty<String>
    }

    val engines = AxiomEngineCheck()
    private val matched = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val exported = java.util.concurrent.atomic.AtomicBoolean()
    private val leftOut = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val variants = java.util.concurrent.ConcurrentSkipListSet<String>()
    private val variantProjects = java.util.concurrent.atomic.AtomicInteger()

    fun observe(paths: List<String>, coveredVariants: List<String>) {
        for (path in paths) {
            matched.add(path)
            matched.add(path.substringAfterLast(':'))
        }
        if (coveredVariants.isNotEmpty()) {
            variants.addAll(coveredVariants)
            variantProjects.incrementAndGet()
        }
    }

    fun exported() = exported.set(true)

    /** A task named by its path was asked for; a bare name matches tasks in every project. */
    fun isRequestedByPath(path: String) = path in parameters.requested.get()

    fun leftOut(path: String) = leftOut.add(path)

    private val unreadable = java.util.concurrent.ConcurrentSkipListMap<String, Int>()

    fun unreadable(property: String, type: String) {
        unreadable.merge("'$property' ($type)", 1, Int::plus)
    }

    // Many tasks have the same plugins, whose jars have to be read once
    private val codeDigests = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun codeDigest(path: String): String = codeDigests.computeIfAbsent(path) { AxiomInputDigest().apply { content(File(it)) }.finish() }

    override fun close() {
        val logger = org.gradle.api.logging.Logging.getLogger("axiom")
        if (variants.isNotEmpty()) {
            logger.lifecycle("[axiom] Not exporting ${variants.joinToString()} in ${variantProjects.get()} project(s), because"
                + " the debug unit tests cover the same tests. Name tasks in -Daxiom.export.tasks to export them.")
        }
        for ((property, tasks) in unreadable) {
            logger.warn("[axiom] WARNING: Axiomatic cannot read the input property $property of $tasks test task(s), so it selects"
                + " all of their tests for every change. Use text, numbers, files or lists and maps of them.")
        }
        val requested = parameters.requested.get()
        if (requested.isEmpty()) return
        val missing = requested - matched
        check(missing.size < requested.size) {
            "[axiom] -Daxiom.export.tasks names no enabled Gradle Test task: $missing. Name Test tasks such as" +
                " 'test' or ':app:testDebugUnitTest', not a task that only depends on them."
        }
        check(exported.get() || leftOut.isEmpty()) {
            "[axiom] Axiomatic supports none of the tasks in -Daxiom.export.tasks: ${leftOut.sorted()}. Run them in Gradle."
        }
        if (missing.isNotEmpty()) {
            logger.warn("[axiom] WARNING: -Daxiom.export.tasks: $missing did not match an enabled Gradle Test task, so tests"
                + " that only run through them are not in the manifest. Name their Test tasks to add them.")
        }
    }
}

// Gradle's Test inputs also contain candidate class files and the runtime classpath. Those
// have their own indexes. Extra files (including file trees) are read at execution time,
// after their producers, even on a configuration-cache hit.
class AxiomInputDigest {
    private val digest = java.security.MessageDigest.getInstance("SHA-256")
    private var empty = true

    fun field(value: String) {
        empty = false
        val bytes = value.toByteArray(Charsets.UTF_8)
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }

    fun file(file: File) {
        field(file.absolutePath)
        when {
            file.isFile -> {
                val content = java.security.MessageDigest.getInstance("SHA-256")
                java.security.DigestInputStream(file.inputStream(), content).use {
                    it.transferTo(java.io.OutputStream.nullOutputStream())
                }
                field("file")
                digest.update(content.digest())
            }
            file.isDirectory -> {
                field("directory")
                val children = checkNotNull(file.listFiles()) { "Cannot list test input $file" }
                children.sortedBy { it.name }.forEach { file(it) }
                field("end")
            }
            java.nio.file.Files.notExists(file.toPath()) -> field("absent")
            else -> error("Cannot fingerprint test input $file")
        }
    }

    fun finish(): String = if (empty) "" else java.util.Base64.getEncoder().encodeToString(digest.digest())

    /** An input value that has no text or content we know to stand for all of it. */
    private class Unknown(val type: String) : Exception(null, null, false, false)

    // Where the classes of nested inputs come from
    private val code = java.util.TreeSet<String>()

    private fun nested(value: Any): String {
        val inner = AxiomInputDigest()
        inner.put(value)
        code.addAll(inner.code)
        return inner.finish()
    }

    // Everything that Gradle compares has to be in here, or a changed value would not run the tests
    private fun put(value: Any?) {
        when (value) {
            null -> field("null")
            is String, is Byte, is Short, is Int, is Long, is Float, is Double, is Boolean, is Char,
            is java.math.BigDecimal, is java.math.BigInteger, is java.util.UUID, is java.net.URI, is java.io.File,
            is java.time.Duration, is java.time.Instant, is java.time.LocalDate -> {
                field(value.javaClass.name)
                field(value.toString())
            }
            is Enum<*> -> {
                field(value.javaClass.name)
                field(value.name)
            }
            is List<*> -> sequence("list", value.map { nested(it ?: Absent) })
            is Set<*> -> sequence("set", value.map { nested(it ?: Absent) }.let { if (hasNoOrder(value)) it.sorted() else it })
            is Map<*, *> -> sequence("map", value.map { (k, v) -> nested(k ?: Absent) + nested(v ?: Absent) }
                .let { if (hasNoOrder(value)) it.sorted() else it })
            is Array<*> -> sequence("array", value.map { nested(it ?: Absent) })
            is ByteArray -> sequence("bytes", value.map { it.toString() })
            is IntArray -> sequence("ints", value.map { it.toString() })
            is LongArray -> sequence("longs", value.map { it.toString() })
            Absent -> field("null")
            else -> throw Unknown(value.javaClass.name)
        }
    }

    private object Absent

    private fun sequence(kind: String, items: List<String>) {
        field(kind)
        field(items.size.toString())
        items.forEach { field(it) }
    }

    /** These iterate in an order that can differ between two JVMs. The order of any other set or map can matter. */
    private fun hasNoOrder(value: Any) = value.javaClass.name.let {
        it == "java.util.HashSet" || it == "java.util.HashMap" || it.startsWith("java.util.ImmutableCollections$")
    }

    /**
     * An object whose own inputs Gradle lists as properties of their own, such as a plugin's
     * jvmArgumentProvider. What is left is its class: the name, and the content of the jar or
     * directory it was loaded from, which the task action reads.
     */
    private fun implementation(key: String, value: Any) {
        val type = value.javaClass.getMethod("getImplementationClassIdentifier").invoke(value) as String
        val bean = value.javaClass.getMethod("getValue").invoke(value)
        field("implementation")
        if (bean == null || bean is groovy.lang.Closure<*> || "\$\$Lambda" in bean.javaClass.name) {
            // Holds values that Gradle does not list. The arguments of a provider are in the manifest
            // themselves, except one with a line break.
            val provider = bean as? org.gradle.process.CommandLineArgumentProvider
            if (provider == null || !key.startsWith("jvmArgumentProviders.") || provider.asArguments().any { '\n' in it || '\r' in it }) {
                throw Unknown(type)
            }
            field("lambda")
            return
        }
        field(type)
        val source = bean.javaClass.protectionDomain?.codeSource?.location
        if (source?.protocol != "file") throw Unknown(type)
        code.add(File(source.toURI()).path)
    }

    /** The content of a jar or class directory, wherever it is. */
    fun content(file: File, name: String = "") {
        field(name)
        if (file.isDirectory) {
            checkNotNull(file.listFiles()) { "Cannot list $file" }.sortedBy { it.name }.forEach { content(it, "$name/${it.name}") }
        } else {
            val content = java.security.MessageDigest.getInstance("SHA-256")
            java.security.DigestInputStream(file.inputStream(), content).use {
                it.transferTo(java.io.OutputStream.nullOutputStream())
            }
            field(java.util.Base64.getEncoder().encodeToString(content.digest()))
        }
    }

    // Do not put property values (which may be secrets) in the manifest. The launch
    // fields below already cover the JVM, engine and discovery options.
    // A digest and the places of the code to add to it, one per line; or "opaque", the property and its type.
    fun properties(task: org.gradle.api.tasks.testing.Test): String {
        val standard = setOf("filter", "reports", "javaLauncher", "debugOptions", "testFrameworkProperty",
            "systemProperties", "modularity", "minHeapSize", "options", "defaultCharacterEncoding",
            "scanForTestClasses", "enableAssertions", "dryRun", "javaVersion", "jvmArgs", "maxHeapSize",
            "testLogging", "debug")
        for ((key, value) in task.inputs.properties.toSortedMap()) {
            if (key.substringBefore('.') in standard) continue
            // What axiom-filter.init.gradle.kts selects is no part of what the tests read
            if (key == "axiom.selection") continue
            field(key)
            // Gradle can snapshot custom types whose toString() need not identify their value.
            // Force a fresh task fingerprint when we cannot represent the value ourselves.
            try {
                if (value != null && value.javaClass.name == "org.gradle.internal.snapshot.impl.ImplementationValue") implementation(key, value)
                else put(value)
            } catch (e: Unknown) {
                return "opaque\n$key\n${e.type}"
            } catch (e: ReflectiveOperationException) {
                return "opaque\n$key\n${value?.javaClass?.name}"
            }
        }
        val digest = finish()
        return if (digest.isEmpty()) "" else (listOf(digest) + code).joinToString("\n")
    }
}

abstract class AxiomExportClasspathTask : org.gradle.api.DefaultTask() {
    // One entry per exported Test task, in the same order in every list.
    /** Gradle path of each Test task, for messages. */
    @get:org.gradle.api.tasks.Input
    abstract val taskPaths: org.gradle.api.provider.ListProperty<String>

    @get:org.gradle.api.tasks.Internal
    abstract val scope: org.gradle.api.provider.Property<AxiomExportScope>

    @get:org.gradle.api.tasks.Input
    abstract val frameworks: org.gradle.api.provider.ListProperty<String>

    /** Android unit-test tasks left out because the debug variant runs the same tests. */
    @get:org.gradle.api.tasks.Input
    abstract val coveredVariants: org.gradle.api.provider.ListProperty<String>

    /** Columns 1-3 of each row, tab-separated. */
    @get:org.gradle.api.tasks.Input
    abstract val heads: org.gradle.api.provider.ListProperty<String>

    /** Columns 5-6 of each row, tab-separated. */
    @get:org.gradle.api.tasks.Input
    abstract val tails: org.gradle.api.provider.ListProperty<String>

    /** The launch lines of column 7 except testClassesDir, LF-separated. */
    @get:org.gradle.api.tasks.Input
    abstract val launches: org.gradle.api.provider.ListProperty<String>

    /** Optional sidecar lines (empty string if a task has no custom environment overrides). */
    @get:org.gradle.api.tasks.Input
    abstract val envOverrideLines: org.gradle.api.provider.ListProperty<String>

    /** The Test task's classpath, resolved only in the task action. */
    @get:org.gradle.api.tasks.Internal
    abstract val classpaths: org.gradle.api.provider.ListProperty<org.gradle.api.file.FileCollection>

    @get:org.gradle.api.tasks.Internal
    abstract val inputFiles: org.gradle.api.provider.ListProperty<org.gradle.api.file.FileCollection>

    @get:org.gradle.api.tasks.Input
    abstract val inputProperties: org.gradle.api.provider.ListProperty<String>

    /** The Test task's test classes directories, resolved only in the task action. */
    @get:org.gradle.api.tasks.Internal
    abstract val testClassesDirs: org.gradle.api.provider.ListProperty<org.gradle.api.file.FileCollection>

    @get:org.gradle.api.tasks.Internal
    abstract val allowUnresolved: org.gradle.api.provider.Property<Boolean>

    /** The Gradle installation, for the JUnit Platform launcher that it lends to a build that has none. */
    @get:org.gradle.api.tasks.Internal
    abstract val gradleHome: org.gradle.api.provider.Property<String>

    @get:org.gradle.api.tasks.Internal
    abstract val outFilePath: org.gradle.api.provider.Property<String>

    @org.gradle.api.tasks.TaskAction
    fun writeRows() {
        val paths = taskPaths.get()
        val scope = scope.get()
        scope.observe(paths, coveredVariants.get())
        val frameworks = frameworks.get()
        val heads = heads.get()
        val tails = tails.get()
        val launches = launches.get()
        val envLines = envOverrideLines.get()
        val inputFiles = inputFiles.get()
        val inputProperties = inputProperties.get()
        val classpaths = classpaths.get()
        val testClassesDirs = testClassesDirs.get()
        check(listOf(heads.size, tails.size, launches.size, envLines.size, classpaths.size, inputFiles.size, inputProperties.size, testClassesDirs.size).all { it == paths.size }) {
            "[axiom] axiomExportClasspath: internal error, the lists of ${paths.size} test tasks differ in size"
        }
        val out = ArrayList<String>()
        val envOut = ArrayList<String>()
        val unresolved = ArrayList<String>()
        val refused = ArrayList<String>()
        for (i in paths.indices) {
            val cpFiles = try {
                classpaths[i].files.map { if (it.isAbsolute) it else it.absoluteFile }
            } catch (e: Throwable) {
                unresolved.add("${paths[i]}: classpath: ${e.javaClass.name}: ${e.message}")
                continue
            }
            if (cpFiles.isEmpty()) {
                // Nothing on it, so no test of it can run: there is nothing to export
                System.err.println("[axiom] axiomExportClasspath: ${paths[i]} has an empty classpath; it has no row")
                continue
            }
            val dirs = try {
                testClassesDirs[i].files.map { if (it.isAbsolute) it else it.absoluteFile }
            } catch (e: Throwable) {
                unresolved.add("${paths[i]}: test classes directories: ${e.javaClass.name}: ${e.message}")
                continue
            }
            val inspection = scope.engines.inspect(frameworks[i], cpFiles, dirs)
            val reason = inspection.unsupported
            if (reason != null) {
                scope.leftOut(paths[i])
                if (scope.isRequestedByPath(paths[i])) {
                    refused.add("${paths[i]} $reason")
                } else {
                    logger.warn("[axiom] WARNING: ${paths[i]} $reason, which Axiomatic does not support. Axiomatic does not select its"
                        + " tests and the manifest leaves them out: run this task in Gradle for every change.")
                }
                continue
            }
            // Gradle 8 runs a build that names no junit-platform-launcher with its own. Without it axiom run
            // could only call plain @Test methods: no @BeforeAll, no parameters and no extensions.
            val launcher = if (frameworks[i] != "platform" || cpFiles.any { it.name.startsWith("junit-platform-launcher") }) null
                else File(gradleHome.getOrElse(""), "lib/plugins").listFiles()?.firstOrNull { it.name.startsWith("junit-platform-launcher-") }
            val launch = StringBuilder(launches[i])
            // Record a local toolchain release fingerprint (ignored by older readers and TaskEnvironments)
            // so verified manifest reuse detects in-place JDK upgrades even at the same binary path.
            val javaExecLine = launches[i].lineSequence().firstOrNull { it.startsWith("javaExecutable=") }
            val javaHomeDir = if (javaExecLine != null) {
                java.io.File(javaExecLine.removePrefix("javaExecutable=")).parentFile?.parentFile
            } else {
                System.getProperty("java.home")?.let { java.io.File(it) }
            }
            val releaseFile = javaHomeDir?.let { java.io.File(it, "release") }
            if (releaseFile != null && releaseFile.isFile) {
                try {
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    val digest = java.util.HexFormat.of().formatHex(md.digest(releaseFile.readBytes()), 0, 16)
                    if (launch.isNotEmpty()) launch.append('\n')
                    launch.append("javaRelease=").append(digest)
                } catch (_: Throwable) {
                    // Best effort; ManifestReusePlanner also checks javaExecutable directly
                }
            }
            for (engine in inspection.classEngines) {
                if (launch.isNotEmpty()) launch.append('\n')
                launch.append("classEngine=").append(engine)
            }
            val dirPaths = dirs.map { it.path }
            for (dir in dirPaths) {
                if (dir.indexOf('\n') >= 0 || dir.indexOf('\r') >= 0) continue
                if (launch.isNotEmpty()) launch.append('\n')
                launch.append("testClassesDir=").append(dir)
            }
            val declared = AxiomInputDigest()
            // Generate the nonce here. Configuration-cache reuse would freeze a configuration-time UUID.
            val properties = inputProperties[i]
            if (properties.isNotEmpty()) {
                val lines = properties.split('\n')
                if (lines[0] == "opaque") {
                    declared.field(java.util.UUID.randomUUID().toString())
                    scope.unreadable(lines[1], lines[2])
                } else {
                    declared.field(lines[0])
                    lines.drop(1).map { scope.codeDigest(it) }.sorted().forEach { declared.field(it) }
                }
            }
            val cpPaths = cpFiles.map { it.path }
            val covered = cpPaths.toHashSet()
            covered.addAll(dirPaths)
            val roots = dirs.map { it.toPath() }
            inputFiles[i].files.asSequence().filterNot { file ->
                file.absolutePath in covered ||
                    (file.extension == "class" && roots.any { file.toPath().startsWith(it) })
            }.sortedBy { it.absolutePath }.forEach { declared.file(it) }
            val fingerprint = declared.finish()
            if (fingerprint.isNotEmpty()) launch.append("\ndeclaredInputs=").append(fingerprint)
            val launchB64 = java.util.Base64.getEncoder()
                .encodeToString(launch.toString().toByteArray(Charsets.UTF_8))
            out.add("${heads[i]}\t${(cpPaths + listOfNotNull(launcher?.absolutePath)).joinToString(java.io.File.pathSeparator)}\t${tails[i]}\t$launchB64")
            if (envLines[i].isNotEmpty()) {
                envOut.add(envLines[i])
            }
        }
        if (refused.isNotEmpty()) {
            throw org.gradle.api.GradleException("[axiom] Axiomatic cannot select the tests of ${refused.joinToString("; ")}."
                + " Remove these tasks from -Daxiom.export.tasks and run them in Gradle without Axiomatic selection.")
        }
        if (out.isNotEmpty()) {
            scope.exported()
            val outFile = java.io.File(outFilePath.get())
            outFile.parentFile?.mkdirs()
            synchronized(System.out) {
                outFile.appendText(out.joinToString("\n") + "\n")
                if (envOut.isNotEmpty()) {
                    val envFile = java.io.File(outFile.path + ".env")
                    val envPath = envFile.toPath()
                    // Enforce owner-only 0600 permissions BEFORE writing payload, including on pre-existing files
                    try {
                        val perms = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
                        if (!java.nio.file.Files.exists(envPath)) {
                            java.nio.file.Files.createFile(
                                envPath,
                                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(perms)
                            )
                        } else {
                            java.nio.file.Files.setPosixFilePermissions(envPath, perms)
                        }
                    } catch (_: Throwable) {
                        if (!envFile.exists()) envFile.createNewFile()
                        envFile.setReadable(false, false)
                        envFile.setWritable(false, false)
                        envFile.setReadable(true, true)
                        envFile.setWritable(true, true)
                    }
                    envFile.appendText(envOut.joinToString("\n") + "\n")
                }
            }
        }
        if (unresolved.isNotEmpty()) {
            val what = unresolved.joinToString("\n  ", prefix = "\n  ")
            if (allowUnresolved.getOrElse(false)) {
                System.err.println("[axiom] WARNING: axiomExportClasspath left ${unresolved.size} test task(s) out of the"
                    + " manifest (-Daxiom.export.allowUnresolved=true); axiom cannot run their tests:$what")
            } else {
                throw org.gradle.api.GradleException("[axiom] axiomExportClasspath could not resolve ${unresolved.size} test"
                    + " task(s); without a row axiom cannot run their tests:$what\nThe error comes from the named"
                    + " task's classpath or test classes directories, after everything they depend on was built: check the"
                    + " build script or plugin that configures them (and that axiomPrepareTests was not excluded with -x)."
                    + " To leave these tasks out instead, pass -Daxiom.export.allowUnresolved=true (axiomatic select --manifest"
                    + " and axiomatic run then fail if a test they need is in one).")
            }
        }
    }
}

gradle.lifecycle.beforeProject {
    val outPath = System.getProperty("axiom.manifest")
        ?: System.getProperty("axiom.export.file")
        ?: System.getenv("AXIOM_MANIFEST")
        ?: "${System.getProperty("java.io.tmpdir")}/axiom-classpaths.tsv"
    val allowUnresolvedRows = System.getProperty("axiom.export.allowUnresolved")?.toBoolean() ?: false
    val modPath = project.buildTreePath
    val modDir = project.projectDir.absolutePath
    // A Test task may have any name. Accept a comma/space separated list of task names or
    // absolute build-tree task paths to avoid resolving unrelated Android/KMP variants.
    // CI passes the words of its Gradle command here: ignore options, and the value of those that take one.
    val words = (System.getProperty("axiom.export.tasks") ?: System.getenv("AXIOM_EXPORT_TASKS")).orEmpty()
        .split(Regex("[,\\s]+")).filter { it.isNotBlank() }
    val withValue = setOf("-x", "--exclude-task", "--tests", "--max-workers", "-p", "--project-dir", "-I", "--init-script")
    val requested = words.filterIndexed { i, it -> !it.startsWith('-') && words.getOrNull(i - 1) !in withValue }.map {
        if (':' in it && !it.startsWith(':')) ":$it" else it
    }.toSet()
    val prefix = modPath.removeSuffix(":")
    // Android has the same unit tests once per build type. Unless asked, take the debug ones, as long
    // as the same flavor has them. A name can split into flavor and build type in several ways:
    // leave a task out only when debug covers every reading of its name.
    val android by lazy { project.plugins.hasPlugin("com.android.base") }
    val buildTypes by lazy {
        val types = try {
            val extension = project.extensions.findByName("android")
            (extension?.javaClass?.getMethod("getBuildTypes")?.invoke(extension) as? NamedDomainObjectCollection<*>)?.names
        } catch (_: ReflectiveOperationException) {
            null
        }
        (types ?: setOf("release")).map { it.replaceFirstChar(Char::uppercaseChar) }.filter { it != "Debug" }
    }
    val coveredByDebug = { name: String ->
        if (requested.isNotEmpty() || !android || !name.startsWith("test") || !name.endsWith("UnitTest") ||
            name.endsWith("DebugUnitTest")) false
        else {
            val variant = name.removePrefix("test").removeSuffix("UnitTest")
            val flavors = buildTypes.filter { variant.endsWith(it) }.map { variant.removeSuffix(it) }
            flavors.isNotEmpty() && flavors.all { "test${it}DebugUnitTest" in project.tasks.names }
        }
    }
    val inScope = { t: org.gradle.api.tasks.testing.Test ->
        t.enabled && !coveredByDebug(t.name) && (requested.isEmpty() || t.name in requested || "$prefix:${t.name}" in requested)
    }
    val exportScope = project.gradle.sharedServices.registerIfAbsent("axiomExportScope", AxiomExportScope::class.java) {
        // Each included build owns its own service. Validate absolute requests only in
        // the build that owns that path, using the same prefix written to the manifest.
        val buildPath = modPath.removeSuffix(project.path)
        val included = project.gradle.includedBuilds.map { "$buildPath:${it.name}:" }
        parameters.requested.set(requested.filter { request ->
            !request.startsWith(':') || request.startsWith("$buildPath:") && included.none { request.startsWith(it) }
        })
    }

    val prepare = tasks.register("axiomPrepareTests") {
        group = "verification"
        description = "Builds everything the unit-test tasks axiom exports read, without running them."
        dependsOn(
            tasks.withType(org.gradle.api.tasks.testing.Test::class.java)
                .matching { inScope(it) }
                .map { it.inputs.files }
        )
    }

    // Also refresh this module's outgoing runtime JAR/classes artifacts when axiomPrepareTests runs
    // so downstream unaffected modules reusing their manifest rows read fresh jars on disk.
    // A build that also selects and runs the tests reuses no rows, and needs no jar that no test reads.
    val reusesRows = System.getProperty("axiom.select.golden").isNullOrEmpty()
    configurations.matching {
        reusesRows && it.isCanBeConsumed && (it.name == "runtimeElements" || it.name == "jvmRuntimeElements")
    }.configureEach {
        val outFiles = outgoing.artifacts.files
        prepare.configure { dependsOn(outFiles) }
    }
    configurations.matching {
        reusesRows && it.isCanBeConsumed && it.name == "debugRuntimeElements"
    }.configureEach {
        outgoing.variants.matching { v -> v.name == "classes" }.configureEach {
            val outFiles = artifacts.files
            prepare.configure { dependsOn(outFiles) }
        }
    }

    tasks.register("axiomExportClasspath", AxiomExportClasspathTask::class.java) {
        dependsOn(prepare)
        outFilePath.set(outPath)
        allowUnresolved.set(allowUnresolvedRows)
        outputs.upToDateWhen { false }

        // Read once, when the first of the providers below is queried (after configuration)
        val allTests by lazy { project.tasks.withType(org.gradle.api.tasks.testing.Test::class.java).toList() }
        val matched by lazy { allTests.filter(inScope) }
        usesService(exportScope)
        scope.set(exportScope)
        frameworks.set(project.provider { matched.map { AxiomEngineCheck().framework(it) } })
        coveredVariants.set(project.provider { allTests.filter { it.enabled && coveredByDebug(it.name) }.map { it.name } })
        // A lookup that fails for another reason than a getter this Gradle does not have is reported:
        // a row without it runs the tests differently from Gradle
        val warn = { t: org.gradle.api.tasks.testing.Test, what: String, e: Throwable ->
            if (e !is LinkageError) {
                System.err.println("[axiom] axiomExportClasspath: WARNING: ${t.path}: $what could not be read"
                    + " (${e.javaClass.name}: ${e.message}); the row has none")
            }
        }

        taskPaths.set(project.provider { matched.map { "$prefix:${it.name}" } })
        heads.set(project.provider { matched.map { t -> "$modPath\t${t.name}\t$modDir" } })
        envOverrideLines.set(
            project.provider {
                val enc = java.util.Base64.getEncoder()
                matched.map { t ->
                    try {
                        val taskEnv = t.environment
                        val hostEnv = AxiomHostEnvironment().compareWith(taskEnv)
                        val overrides = java.util.TreeMap<String, String?>()
                        for ((k, v) in taskEnv) {
                            val vs = v?.toString() ?: ""
                            if (vs != hostEnv[k]) {
                                overrides[k] = vs
                            }
                        }
                        for (k in hostEnv.keys) {
                            if (!taskEnv.containsKey(k)) {
                                overrides[k] = null
                            }
                        }
                        if (overrides.isEmpty()) {
                            ""
                        } else {
                            val md = java.security.MessageDigest.getInstance("SHA-256")
                            val rows = ArrayList<String>(overrides.size)
                            for ((k, v) in overrides) {
                                val encVal = if (v != null) "SET:$v" else "UNSET"
                                val kb = k.toByteArray(Charsets.UTF_8)
                                val vb = encVal.toByteArray(Charsets.UTF_8)
                                md.update(kb.size.toString().toByteArray(Charsets.UTF_8))
                                md.update(':'.code.toByte())
                                md.update(kb)
                                md.update('='.code.toByte())
                                md.update(vb.size.toString().toByteArray(Charsets.UTF_8))
                                md.update(':'.code.toByte())
                                md.update(vb)
                                md.update('\n'.code.toByte())
                                val kB64 = enc.encodeToString(kb)
                                if (v != null) {
                                    rows.add("SET\t$kB64\t${enc.encodeToString(v.toByteArray(Charsets.UTF_8))}")
                                } else {
                                    rows.add("UNSET\t$kB64")
                                }
                            }
                            val digest = java.util.HexFormat.of().formatHex(md.digest(), 0, 16)
                            val payloadB64 = enc.encodeToString(rows.joinToString("\n").toByteArray(Charsets.UTF_8))
                            "$modPath\t${t.name}\t$modDir\t$digest\t$payloadB64"
                        }
                    } catch (_: Throwable) {
                        ""
                    }
                }
            }
        )
        inputFiles.set(project.provider { matched.map { it.inputs.files } })
        inputProperties.set(project.provider { matched.map { AxiomInputDigest().properties(it) } })
        classpaths.set(project.provider { matched.map { it.classpath } })
        project.gradle.gradleHomeDir?.let { gradleHome.set(it.absolutePath) }
        testClassesDirs.set(project.provider { matched.map { it.testClassesDirs } })
        tails.set(
            project.provider {
                matched.map { t ->
                    val propsSnapshot = t.systemProperties.entries
                        .filter { (k, v) -> v != null && !k.startsWith("axiom.") }
                        .sortedBy { it.key }
                        .joinToString("\n") { (k, v) -> "$k=$v" }
                    val propsB64 = java.util.Base64.getEncoder()
                        .encodeToString(propsSnapshot.toByteArray(Charsets.UTF_8))
                    // The heap Gradle gives this task's test JVMs, if the build sets one: axiom
                    // gives at least as much to a class that needs more than a normal worker has.
                    val maxHeap = try {
                        t.maxHeapSize
                            ?: t.jvmArgs?.lastOrNull { it.startsWith("-Xmx") }?.removePrefix("-Xmx")
                            ?: ""
                    } catch (e: Throwable) {
                        warn(t, "maxHeapSize", e)
                        ""
                    }
                    "$propsB64\t$maxHeap"
                }
            }
        )
        // Column 7 without testClassesDir: how Gradle launches this task's test JVMs. Every lookup
        // stands alone, so a getter that fails or that this Gradle does not have only omits its own key.
        launches.set(
            project.provider {
                matched.map { t ->
                    val launch = ArrayList<String>()
                    val put = { key: String, value: String? ->
                        if (value != null && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
                            launch.add("$key=$value")
                        }
                    }
                    try {
                        put("workingDir", t.workingDir.absolutePath)
                    } catch (e: Throwable) {
                        warn(t, "workingDir", e)
                    }
                    try {
                        put("javaExecutable", t.javaLauncher.orNull?.executablePath?.asFile?.absolutePath)
                    } catch (e: Throwable) {
                        warn(t, "javaLauncher", e)
                    }
                    try {
                        // The capture init script (-Daxiom.isolation=class) lowers forkEvery
                        // while the task's tests run, and keeps the build's value here
                        val (own, capture) = System.getProperty("axiom.buildForkEvery.$modDir|${t.name}")
                            .orEmpty().split(':').let { it[0] to it.getOrNull(1) }
                        put("forkEvery", if (t.forkEvery.toString() == capture) own else t.forkEvery.toString())
                    } catch (e: Throwable) {
                        warn(t, "forkEvery", e)
                    }
                    try {
                        put("maxParallelForks", t.maxParallelForks.toString())
                    } catch (e: Throwable) {
                        warn(t, "maxParallelForks", e)
                    }
                    try {
                        put("tmpDir", t.temporaryDir.absolutePath)
                    } catch (e: Throwable) {
                        warn(t, "temporaryDir", e)
                    }
                    try {
                        val fw = t.testFramework
                        put("testFramework", fw?.javaClass?.name)
                        val opts = fw?.options
                        if (opts is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions) {
                            for (tag in opts.includeTags.sorted()) put("includeTag", tag)
                            for (tag in opts.excludeTags.sorted()) put("excludeTag", tag)
                            for (eng in opts.includeEngines.sorted()) put("includeEngine", eng)
                            for (eng in opts.excludeEngines.sorted()) put("excludeEngine", eng)
                        } else if (opts is org.gradle.api.tasks.testing.junit.JUnitOptions) {
                            for (cat in opts.includeCategories.sorted()) put("includeCategory", cat)
                            for (cat in opts.excludeCategories.sorted()) put("excludeCategory", cat)
                        } else if (opts is org.gradle.api.tasks.testing.testng.TestNGOptions) {
                            for (grp in opts.includeGroups.sorted()) put("includeGroup", grp)
                            for (grp in opts.excludeGroups.sorted()) put("excludeGroup", grp)
                            put("testngOption", "parallel=${opts.parallel}")
                            put("testngOption", "threadCount=${opts.threadCount}")
                            put("testngOption", "configFailurePolicy=${opts.configFailurePolicy}")
                            put("testngOption", "preserveOrder=${opts.preserveOrder}")
                            put("testngOption", "groupByInstances=${opts.groupByInstances}")
                            for (listener in opts.listeners.sorted()) put("testngOption", "listener=$listener")
                        }
                    } catch (e: Throwable) {
                        put("incomplete", "testFramework")
                        warn(t, "testFramework", e)
                    }
                    try {
                        val f = t.filter
                        for (p in f.includePatterns.sorted()) put("filterInclude", p)
                        for (p in f.excludePatterns.sorted()) put("filterExclude", p)
                        put("filterFailOnNoMatching", f.isFailOnNoMatchingTests.toString())
                    } catch (e: Throwable) {
                        launch.removeAll {
                            it.startsWith("filterInclude=") ||
                                it.startsWith("filterExclude=") ||
                                it.startsWith("filterFailOnNoMatching=")
                        }
                        put("incomplete", "filter")
                        warn(t, "test filter", e)
                    }
                    try {
                        // Hash only task-configured environment overrides (diff vs process env)
                        // using an opaque SHA-256 digest so CI secrets are never written to the manifest.
                        val taskEnv = t.environment
                        val hostEnv = AxiomHostEnvironment().compareWith(taskEnv)
                        val overrides = java.util.TreeMap<String, String>()
                        for ((k, v) in taskEnv) {
                            val vs = v?.toString()
                            if (vs != hostEnv[k]) {
                                overrides[k] = "SET:${vs ?: ""}"
                            }
                        }
                        for (k in hostEnv.keys) {
                            if (!taskEnv.containsKey(k)) {
                                overrides[k] = "UNSET"
                            }
                        }
                        if (overrides.isNotEmpty()) {
                            val md = java.security.MessageDigest.getInstance("SHA-256")
                            for ((k, v) in overrides) {
                                val kb = k.toByteArray(Charsets.UTF_8)
                                val vb = v.toByteArray(Charsets.UTF_8)
                                md.update(kb.size.toString().toByteArray(Charsets.UTF_8))
                                md.update(':'.code.toByte())
                                md.update(kb)
                                md.update('='.code.toByte())
                                md.update(vb.size.toString().toByteArray(Charsets.UTF_8))
                                md.update(':'.code.toByte())
                                md.update(vb)
                                md.update('\n'.code.toByte())
                            }
                            val digest = java.util.HexFormat.of().formatHex(md.digest(), 0, 16)
                            put("envOverridesHash", digest)
                        }
                    } catch (e: Throwable) {
                        put("incomplete", "environment")
                        warn(t, "environment", e)
                    }
                    try {
                        // Gradle runs no class file these patterns match. Include patterns are
                        // exported for task environment fingerprinting; runner filtering stays on excludes.
                        val ownIncludes = t.includes.sorted()
                        val own = t.excludes.sorted()
                        // Every other test task of the project: a class this one leaves out may run there
                        val others = allTests.filter { it !== t }.map { o -> o.name to o.excludes.sorted() }
                        for (p in ownIncludes) put("include", p)
                        for (p in own) put("exclude", p)
                        for ((name, patterns) in others) {
                            put("otherTask", name)
                            for (p in patterns) put("otherExclude", "$name:$p")
                        }
                    } catch (e: Throwable) {
                        // Without the patterns, every class file of the task is one it runs
                        launch.removeAll { it.startsWith("include=") || it.startsWith("exclude=") || it.startsWith("otherTask=") || it.startsWith("otherExclude=") }
                        put("incomplete", "patterns")
                        warn(t, "the exclude patterns", e)
                    }
                    try {
                        val sysPropKeys = HashSet<String>(t.systemProperties.keys)
                        val all = t.allJvmArgs
                        val kept = ArrayList<String>()
                        // What the capture init script adds while the task's tests run
                        val captureArgs = System.getProperty("axiom.captureJvmArgs.$modDir|${t.name}").orEmpty().split(' ')
                        var i = 0
                        while (i < all.size) {
                            val arg = all[i]
                            i++
                            if (arg == "-cp" || arg == "-classpath" || arg == "--class-path") {
                                i++ // the classpath itself
                                continue
                            }
                            if (arg.startsWith("--class-path=")) continue
                            if (arg.isNotEmpty() && arg in captureArgs) continue
                            if (arg.startsWith("-Xmx") || arg.startsWith("-Xms")) continue
                            if (arg.startsWith("-agentlib:") || arg.startsWith("-agentpath:")) continue
                            // A Java agent the tests need (Mockito's inline mock maker) is kept;
                            // coverage and axiom's own recording agent are not part of a plain run.
                            if (arg.startsWith("-javaagent:") &&
                                (arg.contains("jacoco", ignoreCase = true) || arg.contains("axiom-agent"))
                            ) {
                                continue
                            }
                            if (arg.startsWith("-D")) {
                                val eq = arg.indexOf('=')
                                val key = if (eq >= 0) arg.substring(2, eq) else arg.substring(2)
                                if (key in sysPropKeys || key.startsWith("axiom.")) continue
                            }
                            kept.add(arg)
                        }
                        // Added only when the whole list was read, so a failure cannot leave
                        // half of the arguments behind.
                        for (arg in kept) put("jvmArg", arg)
                    } catch (e: Throwable) {
                        warn(t, "the JVM arguments", e)
                    }
                    launch.joinToString("\n")
                }
            }
        )
    }
}
