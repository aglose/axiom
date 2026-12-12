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
//
// Task `axiomPrepareTests` builds every input of those Test tasks without running them: the
// module's own and its dependencies' runtime jars (Android libraries run their main classes from
// runtime_library_classes_jar, not from the compiled class directories), R jars, Java resources and
// Robolectric's config. `axiomExportClasspath` depends on it, so a manifest exported in the same
// invocation as the compile step never points at jars of an older build.
//                     forkEvery=<long>                 0 when unset
//                     maxParallelForks=<int>
//                     tmpDir=<absolute path of the task's temporary directory>
//                     jvmArg=<one JVM argument>        one line per argument, in Gradle's order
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
// Evaluates `t.classpath.files`, `t.systemProperties` and the launch settings inside an
// `@Input ListProperty<String>` provider so Gradle resolves them AFTER AGP's UnitTestCreationAction
// finishes configuring each Test task, then serializes ONLY plain Strings into the Configuration
// Cache (zero Project/Task captures inside `@TaskAction`).

abstract class AxiomExportClasspathTask : org.gradle.api.DefaultTask() {
    @get:org.gradle.api.tasks.Input
    abstract val rows: org.gradle.api.provider.ListProperty<String>

    @get:org.gradle.api.tasks.Internal
    abstract val outFilePath: org.gradle.api.provider.Property<String>

    @org.gradle.api.tasks.TaskAction
    fun writeRows() {
        val list = rows.get()
        if (list.isEmpty()) return
        val outFile = java.io.File(outFilePath.get())
        outFile.parentFile?.mkdirs()
        val payload = list.joinToString("\n") + "\n"
        synchronized(System.out) {
            outFile.appendText(payload)
        }
    }
}

gradle.lifecycle.beforeProject {
    val outPath = System.getProperty("axiom.manifest")
        ?: System.getProperty("axiom.export.file")
        ?: System.getenv("AXIOM_MANIFEST")
        ?: "${System.getProperty("java.io.tmpdir")}/axiom-classpaths.tsv"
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
        outputs.upToDateWhen { false }
        rows.set(
            project.provider {
                val matched = project.tasks
                    .withType(org.gradle.api.tasks.testing.Test::class.java)
                    .matching { it.name in targetTasks || it.name.endsWith("DebugUnitTest") }
                    .toList()
                matched.mapNotNull { t ->
                    val cpFiles = try {
                        t.classpath.files.map { it.absolutePath }
                    } catch (e: Throwable) {
                        // Never silent: without a row, axiom cannot run this task's tests
                        System.err.println("[axiom] axiomExportClasspath: the classpath of ${t.path} could not be resolved"
                            + " (${e.javaClass.name}: ${e.message}); its tests are left out of the manifest")
                        emptyList()
                    }
                    if (cpFiles.isEmpty()) {
                        null
                    } else {
                        val cpStr = cpFiles.joinToString(java.io.File.pathSeparator)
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
                        } catch (_: Throwable) {
                            ""
                        }

                        // Column 7: how Gradle launches this task's test JVMs. Every lookup stands
                        // alone, so a getter that fails or that this Gradle does not have only
                        // omits its own key.
                        val launch = ArrayList<String>()
                        val put = { key: String, value: String? ->
                            if (value != null && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
                                launch.add("$key=$value")
                            }
                        }
                        try {
                            put("workingDir", t.workingDir.absolutePath)
                        } catch (_: Throwable) {
                        }
                        try {
                            put("javaExecutable", t.javaLauncher.orNull?.executablePath?.asFile?.absolutePath)
                        } catch (_: Throwable) {
                        }
                        try {
                            for (dir in t.testClassesDirs.files) put("testClassesDir", dir.absolutePath)
                        } catch (_: Throwable) {
                        }
                        try {
                            // The capture init script (-Daxiom.isolation=class) sets forkEvery = 1
                            // while the task's tests run, and keeps the build's value here
                            val own = System.getProperty("axiom.buildForkEvery.$modDir|${t.name}")?.toLongOrNull()
                            put("forkEvery", (if (own != null && t.forkEvery == 1L) own else t.forkEvery).toString())
                        } catch (_: Throwable) {
                        }
                        try {
                            put("maxParallelForks", t.maxParallelForks.toString())
                        } catch (_: Throwable) {
                        }
                        try {
                            put("tmpDir", t.temporaryDir.absolutePath)
                        } catch (_: Throwable) {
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
                        } catch (_: Throwable) {
                        }
                        val launchB64 = java.util.Base64.getEncoder()
                            .encodeToString(launch.joinToString("\n").toByteArray(Charsets.UTF_8))

                        "$modPath\t${t.name}\t$modDir\t$cpStr\t$propsB64\t$maxHeap\t$launchB64"
                    }
                }
            }
        )
    }
}
