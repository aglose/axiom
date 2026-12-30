// Writes when each task of a build ran: path, start and end in milliseconds, one line per task, to $AXIOM_AUDIT_RESULTS/tasks.tsv.
// pr.py turns this into times without names. A listener of the build, not of the tasks, so the configuration cache keeps working.
abstract class AuditTasks : org.gradle.api.services.BuildService<AuditTasks.Params>, org.gradle.tooling.events.OperationCompletionListener {
    interface Params : org.gradle.api.services.BuildServiceParameters {
        val file: org.gradle.api.provider.Property<String>
    }

    @Synchronized
    override fun onFinish(event: org.gradle.tooling.events.FinishEvent) {
        if (event is org.gradle.tooling.events.task.TaskFinishEvent) {
            File(parameters.file.get()).appendText("${event.descriptor.taskPath}\t${event.result.startTime}\t${event.result.endTime}\n")
        }
    }
}

abstract class AuditTasksPlugin @javax.inject.Inject constructor(
    private val events: org.gradle.build.event.BuildEventsListenerRegistry,
) : Plugin<Gradle> {
    override fun apply(gradle: Gradle) {
        val results = System.getenv("AXIOM_AUDIT_RESULTS") ?: error("Set AXIOM_AUDIT_RESULTS to an existing directory")
        events.onTaskCompletion(gradle.sharedServices.registerIfAbsent("axiomAuditTasks", AuditTasks::class.java) {
            parameters.file.set("$results/tasks.tsv")
        })
    }
}

apply<AuditTasksPlugin>()
