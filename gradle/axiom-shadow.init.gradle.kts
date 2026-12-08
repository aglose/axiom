// Zero-touch Gradle init script for Axiom Shadow Mode.
// Usage:
//   ./gradlew -I /path/to/axiom/gradle/axiom-shadow.init.gradle.kts \
//     -Paxiom.home=/path/to/axiom \
//     -Paxiom.out=/tmp/axiom-witnesses \
//     -Paxiom.packages=com.meticulouscreations.homesafe:homesafe \
//     :shared:testAndroidHostTest

val axiomHomeProp = System.getProperty("axiom.home")
    ?: gradle.startParameter.projectProperties["axiom.home"]
    ?: System.getenv("AXIOM_HOME")
    ?: error("Pass -Paxiom.home=/path/to/axiom, -Daxiom.home=..., or set AXIOM_HOME")

val axiomOutProp = System.getProperty("axiom.out")
    ?: gradle.startParameter.projectProperties["axiom.out"]
    ?: System.getenv("AXIOM_OUT")
    ?: "${System.getProperty("java.io.tmpdir")}/axiom-witnesses"

val axiomPackagesProp = System.getProperty("axiom.packages")
    ?: gradle.startParameter.projectProperties["axiom.packages"]
    ?: System.getenv("AXIOM_PACKAGES")
    ?: ""

val axiomDebugProp = System.getProperty("axiom.debug")
    ?: gradle.startParameter.projectProperties["axiom.debug"]
    ?: System.getenv("AXIOM_DEBUG")
    ?: "false"

val bootJarPath = java.io.File("$axiomHomeProp/jvm/axiom-boot/build/libs/axiom-boot.jar").absolutePath
val agentJarPath = java.io.File("$axiomHomeProp/jvm/axiom-agent/build/libs/axiom-agent-all.jar").absolutePath

allprojects {
    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val safeModule = project.path.trim(':').replace(':', '_').ifEmpty { "root" }
        val witnessFilePath = java.io.File("$axiomOutProp/${safeModule}_${name}.jsonl").absolutePath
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
            if (axiomPackagesProp.isNotBlank()) {
                append(",packages=").append(axiomPackagesProp)
            }
            if (axiomDebugProp == "true") {
                append(",debug=true")
            }
        }
        jvmArgs("-javaagent:$aPath=$agentArg")
        outputs.upToDateWhen { false }
    }
}
