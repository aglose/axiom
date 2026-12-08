// 100% Gradle Isolated Projects & Configuration Cache compliant init script that exports each
// project's exact resolved project-to-project dependency edges for Axiom Stage-1 planning.
// Eliminates blind spots from binary/precompiled convention plugins that add hidden
// `implementation(project(...))` dependencies not visible in static `build.gradle(.kts)` files.

gradle.lifecycle.beforeProject {
    val outPath = System.getProperty("axiom.graph.file")
        ?: System.getenv("AXIOM_GRAPH_FILE")
        ?: "${System.getProperty("java.io.tmpdir")}/axiom-module-graph.tsv"
    val modPath = project.path
    val modDir = project.projectDir.absolutePath

    tasks.register("axiomExportGraph") {
        val depsProvider = provider {
            val deps = linkedSetOf<String>()
            project.configurations.forEach { cfg ->
                cfg.dependencies.forEach { dep ->
                    if (dep is org.gradle.api.artifacts.ProjectDependency) {
                        val depPath = dep.path
                        if (depPath != modPath) {
                            deps.add(depPath)
                        }
                    }
                }
            }
            deps.toList().sorted()
        }
        doLast {
            val deps = depsProvider.get()
            val outFile = java.io.File(outPath)
            outFile.parentFile?.mkdirs()
            val row = "$modPath\t$modDir\t${deps.joinToString(",")}\n"
            synchronized(System.out) {
                outFile.appendText(row)
            }
        }
    }
}
