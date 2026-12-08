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

    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val witnessFilePath = java.io.File("$axiomOut/${safeModule}_${name}.jsonl").absolutePath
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
                append(",packages=").append(axiomPackages)
            }
            if (axiomDebug == "true") {
                append(",debug=true")
            }
        }
        jvmArgs("-javaagent:$aPath=$agentArg")
        outputs.upToDateWhen { false }
    }
}
