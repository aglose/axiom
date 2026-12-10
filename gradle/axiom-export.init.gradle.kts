// 100% Gradle 9.x Isolated Projects & Configuration Cache compliant init script that exports each
// module's compiled test runtime classpath, module directory, base64-encoded systemProperties and
// max heap size for `AxiomRunner` / `AxiomDaemon`.
//
// Evaluates `t.classpath.files` and `t.systemProperties` inside an `@Input ListProperty<String>`
// provider so Gradle resolves them AFTER AGP's UnitTestCreationAction finishes configuring each
// Test task, then serializes ONLY plain Strings into the Configuration Cache (zero Project/Task
// captures inside `@TaskAction`).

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

    tasks.register("axiomExportClasspath", AxiomExportClasspathTask::class.java) {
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
                    } catch (_: Throwable) {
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
                        "$modPath\t${t.name}\t$modDir\t$cpStr\t$propsB64\t$maxHeap"
                    }
                }
            }
        )
    }
}
