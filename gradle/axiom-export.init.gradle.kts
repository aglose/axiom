// 100% Gradle 9.x Isolated Projects & Configuration Cache compliant init script that exports each
// module's compiled test runtime classpath, module directory, and base64-encoded systemProperties
// for `AxiomRunner` / `AxiomDaemon`.
//
// Uses a typed DefaultTask with a ListProperty<String> populated at configuration time so ZERO
// Project, Task, or script (`this$0`) references are captured into the task execution action.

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

    val exportTask = tasks.register("axiomExportClasspath", AxiomExportClasspathTask::class.java) {
        outFilePath.set(outPath)
        outputs.upToDateWhen { false }
    }

    // Use `.all` (not `configureEach` or `afterEvaluate`) so lazily-registered AGP / KMP Test tasks
    // (registered inside AGP's own afterEvaluate) are realized and wired into rows during configuration.
    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).all {
        val tName = name
        if (tName in targetTasks || tName.endsWith("DebugUnitTest")) {
            val cpElements = classpath.elements
            val propsSnapshot = systemProperties.entries
                .filter { (k, v) -> v != null && !k.startsWith("axiom.") }
                .sortedBy { it.key }
                .joinToString("\n") { (k, v) -> "$k=$v" }
            val propsB64 = java.util.Base64.getEncoder().encodeToString(propsSnapshot.toByteArray(Charsets.UTF_8))
            val rowProvider = cpElements.map { locs ->
                val cpStr = locs.joinToString(java.io.File.pathSeparator) { it.asFile.absolutePath }
                "$modPath\t$tName\t$modDir\t$cpStr\t$propsB64"
            }
            exportTask.configure {
                rows.add(rowProvider)
            }
        }
    }
}
