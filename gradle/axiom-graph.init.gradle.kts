// 100% Gradle 9.x Isolated Projects & Configuration Cache compliant init script that exports each
// project's exact resolved project-to-project dependency edges for Axiom Stage-1 planning.
//
// Uses a typed DefaultTask with a SetProperty<String> populated at configuration time so ZERO
// Project, Configuration, or script (`this$0`) references are captured into the task action.

abstract class AxiomExportGraphTask : org.gradle.api.DefaultTask() {
    @get:org.gradle.api.tasks.Input
    abstract val modulePath: org.gradle.api.provider.Property<String>

    @get:org.gradle.api.tasks.Input
    abstract val moduleDir: org.gradle.api.provider.Property<String>

    @get:org.gradle.api.tasks.Input
    abstract val projectDeps: org.gradle.api.provider.SetProperty<String>

    @get:org.gradle.api.tasks.Internal
    abstract val outFilePath: org.gradle.api.provider.Property<String>

    @org.gradle.api.tasks.TaskAction
    fun writeGraphRow() {
        val deps = projectDeps.get().sorted()
        val outFile = java.io.File(outFilePath.get())
        outFile.parentFile?.mkdirs()
        val row = "${modulePath.get()}\t${moduleDir.get()}\t${deps.joinToString(",")}\n"
        synchronized(System.out) {
            outFile.appendText(row)
        }
    }
}

gradle.lifecycle.beforeProject {
    val outPath = System.getProperty("axiom.graph.file")
        ?: System.getenv("AXIOM_GRAPH_FILE")
        ?: "${System.getProperty("java.io.tmpdir")}/axiom-module-graph.tsv"
    val modPath = project.path
    val modDir = project.projectDir.absolutePath

    val graphTask = tasks.register("axiomExportGraph", AxiomExportGraphTask::class.java) {
        modulePath.set(modPath)
        moduleDir.set(modDir)
        outFilePath.set(outPath)
        outputs.upToDateWhen { false }
    }

    configurations.configureEach {
        dependencies.withType(org.gradle.api.artifacts.ProjectDependency::class.java).configureEach {
            val depPath = path
            if (depPath != modPath) {
                graphTask.configure {
                    projectDeps.add(depPath)
                }
            }
        }
    }
}
