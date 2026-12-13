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

abstract class AxiomExportClasspathTask : org.gradle.api.DefaultTask() {
    // One entry per exported Test task, in the same order in every list.
    /** Gradle path of each Test task, for messages. */
    @get:org.gradle.api.tasks.Input
    abstract val taskPaths: org.gradle.api.provider.ListProperty<String>

    /** Columns 1-3 of each row, tab-separated. */
    @get:org.gradle.api.tasks.Input
    abstract val heads: org.gradle.api.provider.ListProperty<String>

    /** Columns 5-6 of each row, tab-separated. */
    @get:org.gradle.api.tasks.Input
    abstract val tails: org.gradle.api.provider.ListProperty<String>

    /** The launch lines of column 7 except testClassesDir, LF-separated. */
    @get:org.gradle.api.tasks.Input
    abstract val launches: org.gradle.api.provider.ListProperty<String>

    /** The Test task's classpath, resolved only in the task action. */
    @get:org.gradle.api.tasks.Internal
    abstract val classpaths: org.gradle.api.provider.ListProperty<org.gradle.api.file.FileCollection>

    /** The Test task's test classes directories, resolved only in the task action. */
    @get:org.gradle.api.tasks.Internal
    abstract val testClassesDirs: org.gradle.api.provider.ListProperty<org.gradle.api.file.FileCollection>

    @get:org.gradle.api.tasks.Internal
    abstract val allowUnresolved: org.gradle.api.provider.Property<Boolean>

    @get:org.gradle.api.tasks.Internal
    abstract val outFilePath: org.gradle.api.provider.Property<String>

    @org.gradle.api.tasks.TaskAction
    fun writeRows() {
        val paths = taskPaths.get()
        val heads = heads.get()
        val tails = tails.get()
        val launches = launches.get()
        val classpaths = classpaths.get()
        val testClassesDirs = testClassesDirs.get()
        check(listOf(heads.size, tails.size, launches.size, classpaths.size, testClassesDirs.size).all { it == paths.size }) {
            "[axiom] axiomExportClasspath: internal error, the lists of ${paths.size} test tasks differ in size"
        }
        val out = ArrayList<String>()
        val unresolved = ArrayList<String>()
        for (i in paths.indices) {
            val cpFiles = try {
                classpaths[i].files.map { it.absolutePath }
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
                testClassesDirs[i].files.map { it.absolutePath }
            } catch (e: Throwable) {
                unresolved.add("${paths[i]}: test classes directories: ${e.javaClass.name}: ${e.message}")
                continue
            }
            val launch = StringBuilder(launches[i])
            for (dir in dirs) {
                if (dir.indexOf('\n') >= 0 || dir.indexOf('\r') >= 0) continue
                if (launch.isNotEmpty()) launch.append('\n')
                launch.append("testClassesDir=").append(dir)
            }
            val launchB64 = java.util.Base64.getEncoder()
                .encodeToString(launch.toString().toByteArray(Charsets.UTF_8))
            out.add("${heads[i]}\t${cpFiles.joinToString(java.io.File.pathSeparator)}\t${tails[i]}\t$launchB64")
        }
        if (out.isNotEmpty()) {
            val outFile = java.io.File(outFilePath.get())
            outFile.parentFile?.mkdirs()
            synchronized(System.out) {
                outFile.appendText(out.joinToString("\n") + "\n")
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
                    + " To leave these tasks out instead, pass -Daxiom.export.allowUnresolved=true (axiom select --manifest"
                    + " and axiom run then fail if a test they need is in one).")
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
    val modPath = project.path
    val modDir = project.projectDir.absolutePath
    val targetTasks = setOf("testAndroidHostTest", "testDebugUnitTest", "jvmTest", "test")

    val prepare = tasks.register("axiomPrepareTests") {
        group = "verification"
        description = "Builds everything the unit-test tasks axiom exports read, without running them."
        dependsOn(
            tasks.withType(org.gradle.api.tasks.testing.Test::class.java)
                .matching { it.name in targetTasks || it.name.endsWith("DebugUnitTest") }
                .map { it.inputs.files }
        )
    }

    tasks.register("axiomExportClasspath", AxiomExportClasspathTask::class.java) {
        dependsOn(prepare)
        outFilePath.set(outPath)
        allowUnresolved.set(allowUnresolvedRows)
        outputs.upToDateWhen { false }

        // Read once, when the first of the providers below is queried (after configuration)
        val allTests by lazy { project.tasks.withType(org.gradle.api.tasks.testing.Test::class.java).toList() }
        val matched by lazy { allTests.filter { it.name in targetTasks || it.name.endsWith("DebugUnitTest") } }
        // A lookup that fails for another reason than a getter this Gradle does not have is reported:
        // a row without it runs the tests differently from Gradle
        val warn = { t: org.gradle.api.tasks.testing.Test, what: String, e: Throwable ->
            if (e !is LinkageError) {
                System.err.println("[axiom] axiomExportClasspath: WARNING: ${t.path}: $what could not be read"
                    + " (${e.javaClass.name}: ${e.message}); the row has none")
            }
        }

        taskPaths.set(project.provider { matched.map { it.path } })
        heads.set(project.provider { matched.map { t -> "$modPath\t${t.name}\t$modDir" } })
        classpaths.set(project.provider { matched.map { it.classpath } })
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
                        // The capture init script (-Daxiom.isolation=class) sets forkEvery = 1
                        // while the task's tests run, and keeps the build's value here
                        val own = System.getProperty("axiom.buildForkEvery.$modDir|${t.name}")?.toLongOrNull()
                        put("forkEvery", (if (own != null && t.forkEvery == 1L) own else t.forkEvery).toString())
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
                        // Gradle runs no class file these patterns match. Include patterns and
                        // specs are left out: without them axiom runs more than Gradle, never less.
                        val own = t.excludes.sorted()
                        // Every other test task of the project: a class this one leaves out may run there
                        val others = allTests.filter { it !== t }.map { o -> o.name to o.excludes.sorted() }
                        for (p in own) put("exclude", p)
                        for ((name, patterns) in others) {
                            put("otherTask", name)
                            for (p in patterns) put("otherExclude", "$name:$p")
                        }
                    } catch (e: Throwable) {
                        // Without the patterns, every class file of the task is one it runs
                        launch.removeAll { it.startsWith("exclude=") || it.startsWith("otherTask=") || it.startsWith("otherExclude=") }
                        warn(t, "the exclude patterns", e)
                    }
                    try {
                        val sysPropKeys = HashSet<String>(t.systemProperties.keys)
                        val all = t.allJvmArgs
                        val kept = ArrayList<String>()
                        var i = 0
                        while (i < all.size) {
                            val arg = all[i]
                            i++
                            if (arg == "-cp" || arg == "-classpath" || arg == "--class-path") {
                                i++ // the classpath itself
                                continue
                            }
                            if (arg.startsWith("--class-path=")) continue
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
