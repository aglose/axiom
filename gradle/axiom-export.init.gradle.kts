// 100% Gradle Isolated Projects & Configuration Cache compliant init script that exports each
// module's compiled test runtime classpath and module directory for `AxiomRunner` / `AxiomDaemon`.

gradle.lifecycle.beforeProject {
    val outPath = System.getProperty("axiom.manifest")
        ?: System.getProperty("axiom.export.file")
        ?: System.getenv("AXIOM_MANIFEST")
        ?: "${System.getProperty("java.io.tmpdir")}/axiom-classpaths.tsv"
    val modPath = project.path
    val modDir = project.projectDir.absolutePath

    tasks.register("axiomExportClasspath") {
        val targetTasks = listOf("testAndroidHostTest", "testDebugUnitTest", "jvmTest", "test")
        val cpProvider = provider {
            project.tasks
                .matching { it is org.gradle.api.tasks.testing.Test && it.name in targetTasks }
                .map { t ->
                    val testTask = t as org.gradle.api.tasks.testing.Test
                    val propsEncoded = java.util.Base64.getEncoder().encodeToString(
                        testTask.systemProperties.entries
                            .filter { (k, v) -> v != null && !k.startsWith("axiom.") }
                            .sortedBy { it.key }
                            .joinToString("\n") { (k, v) -> "$k=$v" }
                            .toByteArray(Charsets.UTF_8)
                    )
                    Triple(testTask.name, testTask.classpath.files.map { it.absolutePath }, propsEncoded)
                }
        }
        doLast {
            val rows = cpProvider.get()
            if (rows.isNotEmpty()) {
                val outFile = java.io.File(outPath)
                outFile.parentFile?.mkdirs()
                val text = rows.joinToString("\n") { (tName, files, propsB64) ->
                    "$modPath\t$tName\t$modDir\t${files.joinToString(java.io.File.pathSeparator)}\t$propsB64"
                } + "\n"
                synchronized(System.out) {
                    outFile.appendText(text)
                }
            }
        }
    }
}
