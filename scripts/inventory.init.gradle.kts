// Discover the same tests Gradle would run, with fresh, isolated reports per task.
gradle.lifecycle.beforeProject {
    val destination = providers.environmentVariable("AXIOM_DISCOVERY_DIR").get()
    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        if (providers.environmentVariable("AXIOM_LIST_ONLY").orNull == "true") dryRun.set(true)
        val taskId = java.util.UUID.nameUUIDFromBytes(
            (project.projectDir.absolutePath + "\n" + name).toByteArray()
        )
        reports.junitXml.required.set(true)
        reports.junitXml.outputLocation.set(file("$destination/$taskId"))
        reports.html.required.set(false)
        outputs.upToDateWhen { false }
    }
}
