// Zero-touch, 100% Gradle Isolated Projects & Configuration Cache compliant init script
// for Axiom Shadow Mode. Reads properties inside `gradle.lifecycle.beforeProject` with zero
// outer-script `this$0` captures so Gradle 9.x Isolated Projects serializes it cleanly.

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
    // class (default): one test JVM per test class, and every witness keeps what ran before it
    // in that JVM, so a test depends on any value an earlier one left, however it is held.
    // jvm: the build's own forking; witnesses follow only static fields, class initializers and
    // kotlin.Lazy (faster capture, fewer tests selected; check it with `axiom audit`).
    val axiomIsolation = (System.getProperty("axiom.isolation")
        ?: System.getenv("AXIOM_ISOLATION")
        ?: "class").trim().lowercase()
    require(axiomIsolation == "class" || axiomIsolation == "jvm") {
        "axiom.isolation must be class or jvm, not '$axiomIsolation'"
    }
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
    val safeModule = project.path.trim(':').replace(':', '_').ifEmpty { "root" }
    val dirHash = java.security.MessageDigest.getInstance("SHA-256")
        .digest(project.projectDir.absolutePath.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val witnessFilePath = java.io.File("$axiomOut/${safeModule}_${dirHash}_${name}.jsonl").absolutePath
        val bPath = bootJarPath
        val aPath = agentJarPath
        doFirst {
            val wf = java.io.File(witnessFilePath)
            wf.parentFile?.mkdirs()
            if (wf.exists()) wf.delete()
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
        }
        if (axiomIsolation == "class") {
            // At execution, so that it wins over the build's own setting, and only while the
            // tests run. The build's value stays readable to axiomExportClasspath, which exports
            // how the build runs tests for `axiom run`. If something still runs two classes in
            // one JVM, the agent keeps every earlier class in later witnesses: still sound,
            // fewer tests skipped.
            // Keyed by project directory: a task path repeats across the builds of a composite
            val buildForkEveryKey = "axiom.buildForkEvery.${project.projectDir.absolutePath}|$name"
            doFirst {
                val test = this as org.gradle.api.tasks.testing.Test
                System.setProperty(buildForkEveryKey, test.forkEvery.toString())
                test.forkEvery = 1
            }
            doLast {
                val test = this as org.gradle.api.tasks.testing.Test
                System.getProperty(buildForkEveryKey)?.toLongOrNull()?.let { test.forkEvery = it }
                System.clearProperty(buildForkEveryKey)
            }
        }
        jvmArgs("-javaagent:$aPath=$agentArg")
        outputs.upToDateWhen { false }
    }
}
