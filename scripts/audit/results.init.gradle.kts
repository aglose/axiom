// Writes what Gradle itself says about every test of a build, without Axiom: one JSON line
// [task, result, class, name, milliseconds, start] per test in $AXIOM_AUDIT_RESULTS. Test tasks never come from a cache.
class AuditListener(private val file: File, private val task: String) : org.gradle.api.tasks.testing.TestListener {
    override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
    override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {}
    override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) {}

    @Synchronized
    override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
        file.appendText(groovy.json.JsonOutput.toJson(listOf(task, result.resultType.name, test.className, test.name, result.endTime - result.startTime, result.startTime)) + "\n")
    }
}

gradle.lifecycle.beforeProject {
    val results = System.getenv("AXIOM_AUDIT_RESULTS") ?: error("Set AXIOM_AUDIT_RESULTS to an existing directory")
    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val taskPath = path
        val file = File(results, taskPath.replace(':', '_') + ".jsonl")
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("the audit needs every result") { true }
        doFirst {
            (this as org.gradle.api.tasks.testing.Test).addTestListener(AuditListener(file, taskPath))
        }
    }
}
