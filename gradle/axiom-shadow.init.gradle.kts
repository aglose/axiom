// Gradle, independently of the agent, observes the result of each invocation. A killed build
// leaves an unfinished ledger. Write the footer only when Gradle finishes its root test suite.
class AxiomResults(private val file: File, directory: String, task: String) :
    org.gradle.api.tasks.testing.TestListener {
    private fun encode(text: String) = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(text.toByteArray(Charsets.UTF_8))
    private val rows = StringBuilder()
    private var count = 0

    init {
        file.writeText("AXIOM1\t${encode(directory)}\t${encode(task)}\n")
    }

    override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
    override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) {}

    @Synchronized
    override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        rows.append(result.resultType).append('\t').append(encode("${test.className}#${test.name}")).append('\n')
        count++
    }

    @Synchronized
    override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        if (suite.parent != null) return
        check(count.toLong() == result.testCount) { "[axiom] incomplete Gradle test results for $file" }
        file.appendText(rows.append("END\t$count\n").toString())
    }
}

// Read the previous capture, never the current run. If at least half the observed test classes
// inherited witnesses from other classes, separate their workers. Unknown history keeps the
// configured cap. This never drops dependencies from a witness or increases the build's cap.
class AxiomCaptureHistory {
    fun limit(file: File, cap: Long): Long {
        if (!file.isFile || cap <= 1) return cap
        val classes = mutableSetOf<String>()
        val inherited = mutableSetOf<String>()
        val id = Regex(""""test":"([^"#]+)#""")
        val header = Regex(""""H:([^"]+)"""")
        return try {
            file.forEachLine { line ->
                val owner = id.find(line)?.groupValues?.get(1)?.replace('.', '/') ?: return@forEachLine
                if (classes.add(owner) && header.findAll(line).any {
                        val observed = it.groupValues[1]
                        observed != owner && observed in classes
                    }) {
                    inherited.add(owner)
                }
            }
            if (classes.size >= 2 && inherited.size * 2 >= classes.size) 1L else cap
        } catch (e: java.io.IOException) {
            cap
        }
    }
}

gradle.lifecycle.beforeProject {
    val axiomHome = System.getProperty("axiom.home")
        ?: System.getenv("AXIOM_HOME")
        ?: error("Set AXIOM_HOME or pass -Daxiom.home=/path/to/axiom")
    val axiomOut = System.getProperty("axiom.out")
        ?: System.getProperty("axiom.witness.dir")
        ?: System.getenv("AXIOM_OUT")
        ?: "${System.getProperty("java.io.tmpdir")}/axiom-witnesses"
    val axiomPackages = System.getProperty("axiom.packages")
        ?: System.getenv("AXIOM_PACKAGES")
        ?: ""
    // class (default): a new test JVM every few test classes (axiom.classesPerJvm), and every witness keeps what ran before it
    // in that JVM, so a test depends on any value an earlier one left, however it is held.
    // jvm: the build's own forking; witnesses follow only static fields, class initializers and
    // kotlin.Lazy (faster capture, fewer tests selected; check it with `axiom audit`).
    val axiomIsolation = (System.getProperty("axiom.isolation")
        ?: System.getenv("AXIOM_ISOLATION")
        ?: "class").trim().lowercase()
    require(axiomIsolation == "class" || axiomIsolation == "jvm") {
        "axiom.isolation must be class or jvm, not '$axiomIsolation'"
    }
    // Test classes per JVM with isolation=class. Starting one costs seconds of CPU for Robolectric
    // and Compose tests, so a few classes share it: each witness then also holds what the classes
    // before it in that JVM ran, and what keeps one of them unsealed. Lower this cap to reduce over-selection.
    val axiomClassesPerJvm = (System.getProperty("axiom.classesPerJvm")
        ?: System.getenv("AXIOM_CLASSES_PER_JVM")
        ?: "4").trim().toLongOrNull()?.takeIf { it > 0L }
        ?: error("axiom.classesPerJvm must be a positive number")
    val history = System.getProperty("axiom.capture.history") ?: System.getenv("AXIOM_CAPTURE_HISTORY")
    val moduleDir = project.projectDir.absolutePath
    // Lets `axiom snapshot` tell a test task the user asked for by name from one that is only in the build
    val requested = if ((System.getProperty("axiom.export.tasks") ?: System.getenv("AXIOM_EXPORT_TASKS")).isNullOrBlank()) ""
        else "\tREQUESTED"
    val axiomDebug = System.getProperty("axiom.debug")
        ?: System.getenv("AXIOM_DEBUG")
        ?: "false"

    val bootJarPath = listOf(
        "$axiomHome/libexec/axiom-boot.jar",
        "$axiomHome/jvm/axiom-boot/build/libs/axiom-boot.jar"
    ).map { java.io.File(it) }.firstOrNull { it.isFile }?.absolutePath
        ?: java.io.File("$axiomHome/libexec/axiom-boot.jar").absolutePath
    val agentJarPath = listOf(
        "$axiomHome/libexec/axiom-agent-all.jar",
        "$axiomHome/jvm/axiom-agent/build/libs/axiom-agent-all.jar"
    ).map { java.io.File(it) }.firstOrNull { it.isFile }?.absolutePath
        ?: java.io.File("$axiomHome/libexec/axiom-agent-all.jar").absolutePath
    // Where downloaded artifacts are: with isolation=class the agent leaves their methods without
    // probes, because `axiom snapshot --manifest` tracks each of those jars as a whole. Only when this
    // build exports the manifest too; a snapshot of such a capture without it seals no test.
    // -Daxiom.external=probe instruments them like the build's own code (slower, no other effect).
    val axiomExportsManifest = System.getProperty("axiom.manifest") != null
        || System.getProperty("axiom.export.file") != null || System.getenv("AXIOM_MANIFEST") != null
    val axiomExternalRoots = if (axiomIsolation == "class" && axiomExportsManifest
        && System.getProperty("axiom.external") != "probe") {
        listOfNotNull(
            project.gradle.gradleUserHomeDir.resolve("caches").absolutePath,
            System.getenv("GRADLE_RO_DEP_CACHE")?.takeIf { it.isNotBlank() },
            System.getProperty("maven.repo.local") ?: "${System.getProperty("user.home")}/.m2/repository"
        ).joinToString("\n")
    } else {
        ""
    }
    // A JVM that runs a few test classes ends before the optimizing compiler pays off, and with a JVM
    // per core its compiler and collector threads only take CPU from the other tests.
    // -Daxiom.jvm.tuning=false leaves the JVM's defaults.
    val axiomTuning = axiomIsolation == "class" && System.getProperty("axiom.jvm.tuning") != "false"
    val safeModule = project.path.trim(':').replace(':', '_').ifEmpty { "root" }
    val dirHash = java.security.MessageDigest.getInstance("SHA-256")
        .digest(project.projectDir.absolutePath.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val witnessFilePath = java.io.File("$axiomOut/${safeModule}_${dirHash}_${name}.jsonl").absolutePath
        // Record NO-SOURCE separately: Gradle omits doFirst for those tasks. A task with class
        // files but none left by its configured include/exclude rules is explicitly excluded.
        // SKIPPED stays only if another onlyIf of the build keeps the task from starting.
        val identity = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("$moduleDir\n$name".toByteArray(Charsets.UTF_8))
        onlyIf("record Axiom task inventory") {
            val test = it as org.gradle.api.tasks.testing.Test
            val state = when {
                !test.candidateClassFiles.isEmpty -> "SKIPPED"
                test.testClassesDirs.asFileTree.isEmpty -> "NO-SOURCE"
                else -> "EXCLUDED"
            }
            val witness = File(witnessFilePath)
            witness.parentFile.mkdirs()
            witness.delete()
            File("$witnessFilePath.gradle").delete()
            File("$witnessFilePath.expected").writeText("$state\t$identity$requested")
            true
        }
        val bPath = bootJarPath
        val aPath = agentJarPath
        doFirst {
            val wf = java.io.File(witnessFilePath)
            wf.parentFile?.mkdirs()
            File("$witnessFilePath.expected").writeText("EXPECTED\t$identity$requested")
            wf.writeText("")
            (this as org.gradle.api.tasks.testing.Test).addTestListener(
                AxiomResults(File("$witnessFilePath.gradle"), moduleDir, name)
            )
            java.io.File("$witnessFilePath.extjars").delete()
            require(java.io.File(bPath).isFile) { "Missing axiom-boot.jar at $bPath" }
            require(java.io.File(aPath).isFile) { "Missing axiom-agent-all.jar at $aPath" }
        }
        val agentArg = buildString {
            append("boot=").append(bPath)
            append(",out=").append(witnessFilePath)
            if (axiomPackages.isNotBlank()) {
                // The agent options are comma-separated: the prefixes go to it separated by ;
                append(",packages=").append(axiomPackages.split(',', ';', ':').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(";"))
            }
            if (axiomDebug == "true") {
                append(",debug=true")
            }
            append(",isolation=").append(axiomIsolation)
            val taskPayload = "${project.projectDir.absolutePath}\n$name"
            val taskB64 = java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(taskPayload.toByteArray(Charsets.UTF_8))
            append(",taskB64=").append(taskB64)
            if (axiomExternalRoots.isNotEmpty()) {
                append(",extB64=").append(
                    java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(axiomExternalRoots.toByteArray(Charsets.UTF_8))
                )
            }
        }
        if (axiomIsolation == "class") {
            // At execution, so that it wins over the build's own setting, and only while the
            // tests run. The build's value stays readable to axiomExportClasspath, which exports
            // how the build runs tests for `axiom run`.
            // Keyed by project directory: a task path repeats across the builds of a composite
            val buildForkEveryKey = "axiom.buildForkEvery.${project.projectDir.absolutePath}|$name"
            doFirst {
                val test = this as org.gradle.api.tasks.testing.Test
                val own = test.forkEvery
                // JUnit runs the classes of one JVM at the same time if the build says so, and tests that
                // overlap cannot be told apart: one class per JVM then
                val parallelKey = "junit.jupiter.execution.parallel.enabled"
                val parallel = test.systemProperties[parallelKey]?.toString().toBoolean()
                    || test.allJvmArgs.any { it.equals("-D$parallelKey=true", ignoreCase = true) }
                    || test.classpath.files.any { dir ->
                        val config = java.io.File(dir, "junit-platform.properties")
                        config.isFile && config.inputStream().use { java.util.Properties().apply { load(it) } }
                            .getProperty(parallelKey)?.trim().toBoolean()
                    }
                val perJvm = when {
                    parallel -> 1L
                    history.isNullOrBlank() -> axiomClassesPerJvm
                    else -> AxiomCaptureHistory().limit(File(history, File(witnessFilePath).name), axiomClassesPerJvm)
                }
                test.forkEvery = if (own > 0L) minOf(own, perJvm) else perJvm
                System.setProperty(buildForkEveryKey, "$own:${test.forkEvery}")
            }
            doLast {
                val test = this as org.gradle.api.tasks.testing.Test
                System.getProperty(buildForkEveryKey)?.substringBefore(':')?.toLongOrNull()?.let { test.forkEvery = it }
                System.clearProperty(buildForkEveryKey)
            }
        }
        if (axiomTuning) {
            // Also at execution, to see (and leave alone) what the build picks itself. The key tells
            // axiomExportClasspath which arguments are not the build's.
            val captureArgsKey = "axiom.captureJvmArgs.${project.projectDir.absolutePath}|$name"
            doFirst {
                val test = this as org.gradle.api.tasks.testing.Test
                // Two collectors stop the JVM from starting, and it also reads options from the environment,
                // where it takes the quotes off
                val own = test.allJvmArgs + listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
                    .flatMap { test.environment[it]?.toString().orEmpty().replace(Regex("[\"']"), "").split(Regex("\\s+")) }
                val add = ArrayList<String>()
                // A file of options may pick anything: the JVM keeps its defaults then
                if (own.none { it.startsWith("@") || it.startsWith("-XX:Flags=") || it.startsWith("-XX:VMOptionsFile=") }) {
                    if (own.none { it.startsWith("-XX:TieredStopAtLevel") || it.contains("TieredCompilation") || it.startsWith("-XX:CompilationMode") || it == "-Xint" || it == "-Xcomp" || it.contains("CodeHeapSize=") }) {
                        add.add("-XX:TieredStopAtLevel=1")
                        // On its own that flag cuts the code cache from 240 MB to 48 MB
                        if (own.none { it.startsWith("-XX:ReservedCodeCacheSize") || it.startsWith("-Xmaxjitcodesize") }) {
                            add.add("-XX:ReservedCodeCacheSize=240m")
                        }
                    }
                    if (own.none { it.startsWith("-XX:+Use") && it.endsWith("GC") }) add.add("-XX:+UseSerialGC")
                }
                System.setProperty(captureArgsKey, add.joinToString(" "))
                test.jvmArgs(add)
            }
        }
        jvmArgs("-javaagent:$aPath=$agentArg")
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Axiom needs live Gradle results and worker witnesses") { true }
    }
}
