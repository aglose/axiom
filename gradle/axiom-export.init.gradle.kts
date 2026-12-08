// Configuration-Cache safe Gradle init script that exports each module's compiled test runtime
// classpath so `AxiomRunner` can execute selected tests directly in a warm / Project Leyden
// AOT-cached JVM without Gradle's Test task overhead.
//
// Usage:
//   AXIOM_MANIFEST=/tmp/axiom-homesafe-all/classpaths.tsv \
//     ./gradlew -I /path/to/axiom/gradle/axiom-export.init.gradle.kts axiomExportClasspath

val manifestOutPath = System.getProperty("axiom.manifest")
    ?: gradle.startParameter.projectProperties["axiom.manifest"]
    ?: System.getenv("AXIOM_MANIFEST")
    ?: "${System.getProperty("java.io.tmpdir")}/axiom-classpaths.tsv"

allprojects {
    val modPath = project.path
    val outPath = manifestOutPath
    tasks.register("axiomExportClasspath") {
        val targetTasks = listOf("testAndroidHostTest", "testDebugUnitTest", "test")
        doFirst {
            // Resolved at execution time only so task registration never triggers ConcurrentModificationException
        }
        val cpProvider = provider {
            project.tasks
                .matching { it is org.gradle.api.tasks.testing.Test && it.name in targetTasks }
                .map { t ->
                    val testTask = t as org.gradle.api.tasks.testing.Test
                    testTask.name to testTask.classpath.files.map { it.absolutePath }
                }
        }
        doLast {
            val rows = cpProvider.get()
            if (rows.isNotEmpty()) {
                val outFile = java.io.File(outPath)
                outFile.parentFile?.mkdirs()
                val text = rows.joinToString("\n") { (tName, files) ->
                    "$modPath\t$tName\t${files.joinToString(java.io.File.pathSeparator)}"
                } + "\n"
                synchronized(System.out) {
                    outFile.appendText(text)
                }
            }
        }
    }
}
