// For action.yml: writes the Gradle path of the Test tasks that a dry run would run to AXIOM_TASK_LIST. With
// AXIOM_TASK_LIST_ALL=true writes every enabled Test task of the build instead.
gradle.taskGraph.whenReady {
    val found = if (System.getenv("AXIOM_TASK_LIST_ALL") == "true") {
        gradle.rootProject.allprojects.flatMap { it.tasks.withType(org.gradle.api.tasks.testing.Test::class.java) }
    } else {
        allTasks.filterIsInstance<org.gradle.api.tasks.testing.Test>()
    }
    java.io.File(System.getenv("AXIOM_TASK_LIST")).appendText(
        found.filter { it.enabled }.joinToString("") { it.project.buildTreePath.removeSuffix(":") + ":" + it.name + "\n" })
}
