// Configuration Cache compliant init script that records whether a Gradle build succeeded, so that
// `axiom select` and `axiom run` can refuse to work on classes a failed compile left stale.
//
// Why: when a compile task fails (a KSP flake, a real compile error), the class directories still
// hold the classes of the previous build. `axiom select` then compares the golden store with old
// bytecode, sees no change in the module that was edited, and skips the tests that should run.
// A PR job has to fail closed in that case. This script writes a small "stamp" file at the end of
// the build, and `axiom select --build-status <file>` / `axiom run --build-status <file>` exit with
// code 3 when the stamp is missing, unreadable, or says the build failed.
//
// Usage (on the invocation that COMPILES the classes axiom will read):
//   rm -f /tmp/axiom/build-status.txt
//   ./gradlew -I "$(axiom path build-status-init)" \
//     -Daxiom.buildStatus=/tmp/axiom/build-status.txt \
//     :app:compileDebugUnitTestKotlin ...
//   axiom select ... --build-status /tmp/axiom/build-status.txt
//
// The path comes from -Daxiom.buildStatus=<file> or, if that is not set, from the environment
// variable AXIOM_BUILD_STATUS. A relative path is taken relative to the directory Gradle was
// started from. Without a path the script does nothing at all.
//
// Delete the stamp BEFORE running Gradle. A Gradle that crashes, runs out of memory or is killed
// never writes the stamp, and neither does a build that fails before this script is applied (a
// broken command line, an init script that fails earlier), so a stamp left over from an earlier
// successful build would otherwise let axiom proceed on stale classes. A build whose settings or
// project configuration fails after this script was applied does write outcome=failure.
//
// Stamp format (UTF-8, one entry per line, written to a temporary file and moved into place so a
// reader never sees half of it):
//   axiom-build-status 1
//   outcome=success | outcome=failure
//   failedTask=<task path>     zero or more, sorted; one per task whose action failed
//   finishedAtMs=<epoch millis>
//   gradleVersion=<version of the Gradle that ran the build>
// outcome is failure whenever the build's work failed and whenever a task failed. It describes the
// work graph (FlowProviders.buildWorkResult): a failure reported after all work has run, such as
// "Configuration cache problems found" when the cache entry is stored, is not recorded, and the
// classes are compiled in that case. Check Gradle's exit code as well; action.yml's pr mode does.
// outcome=failure without any failedTask line means the build failed outside a task, for example
// a project failed to configure or a requested task does not exist. Task paths of
// included builds carry the included build's name (":included:lib:compileJava").
//
// Configuration cache: the failed tasks are collected by a shared build service that listens to
// task completion events (BuildEventsListenerRegistry), and the stamp is written by a dataflow
// action that runs once the build's work is done (FlowScope.always), with the build result from
// FlowProviders.buildWorkResult. Both are stored in the configuration cache and run again when the
// cached configuration is reused, so every run writes its own stamp, including a run that reuses
// the configuration and then fails in a task. The only configuration input of this script is the
// stamp path. Requires Gradle 8.1 or newer (FlowScope / FlowProviders).
//
// In a composite build (includeBuild) the script acts only in the root build: the root build's
// listener sees the tasks of every included build, and the root build's result is the result of
// the whole invocation.

/**
 * Collects the paths of the tasks that failed during this build. Lives for one build; the
 * dataflow action reads it when the build is done.
 */
abstract class AxiomBuildStatusCollector :
    org.gradle.api.services.BuildService<org.gradle.api.services.BuildServiceParameters.None>,
    org.gradle.tooling.events.OperationCompletionListener,
    java.util.function.Supplier<List<String>> {

    private val failed = java.util.concurrent.ConcurrentSkipListSet<String>()

    override fun onFinish(event: org.gradle.tooling.events.FinishEvent) {
        if (event is org.gradle.tooling.events.task.TaskFinishEvent &&
            event.result is org.gradle.tooling.events.task.TaskFailureResult
        ) {
            failed.add(event.descriptor.taskPath)
        }
    }

    /** The failed task paths, sorted. */
    override fun get(): List<String> = failed.toList()
}

/** Writes the stamp once the build's work is finished, whether it succeeded or not. */
abstract class AxiomWriteBuildStatus :
    org.gradle.api.flow.FlowAction<AxiomWriteBuildStatus.Params> {

    interface Params : org.gradle.api.flow.FlowParameters {
        @get:org.gradle.api.tasks.Input
        val statusFile: org.gradle.api.provider.Property<String>

        @get:org.gradle.api.tasks.Input
        val gradleVersion: org.gradle.api.provider.Property<String>

        /** True when the build failed, for any reason. */
        @get:org.gradle.api.tasks.Input
        val buildFailed: org.gradle.api.provider.Property<Boolean>

        /**
         * The collector's provider. Deliberately typed Any, not AxiomBuildStatusCollector: an init
         * script is applied to every build of a composite, each with its own class loader for the
         * script's classes, and once a daemon has run such a composite, the configuration cache
         * can restore this action with the collector class from a different loader than the one
         * that registered the service. Gradle then refuses the value ("Cannot set the value of a
         * property of type AxiomBuildStatusCollector ... using a provider of type
         * AxiomBuildStatusCollector"); seen with Gradle 8.14.2. Neither @ServiceReference (it
         * needs the collector class) nor @Internal (not allowed on flow parameters) avoids that.
         */
        @get:org.gradle.api.tasks.Input
        val collector: org.gradle.api.provider.Property<Any>
    }

    override fun execute(parameters: Params) {
        // Read through a JDK interface, which every class loader shares, for the same reason.
        @Suppress("UNCHECKED_CAST")
        val failedTasks = (parameters.collector.get() as java.util.function.Supplier<List<String>>).get()
        // A failed task always fails the build; checking both keeps the stamp fail-closed even if
        // one of the two signals were lost.
        val failure = parameters.buildFailed.get() || failedTasks.isNotEmpty()
        val text = buildString {
            append("axiom-build-status 1\n")
            append(if (failure) "outcome=failure\n" else "outcome=success\n")
            for (path in failedTasks) append("failedTask=").append(path).append('\n')
            append("finishedAtMs=").append(System.currentTimeMillis()).append('\n')
            append("gradleVersion=").append(parameters.gradleVersion.get()).append('\n')
        }
        val target = java.nio.file.Paths.get(parameters.statusFile.get()).toAbsolutePath()
        val dir = target.parent
        java.nio.file.Files.createDirectories(dir)
        val tmp = java.nio.file.Files.createTempFile(dir, ".axiom-build-status", ".tmp")
        try {
            java.nio.file.Files.write(tmp, text.toByteArray(Charsets.UTF_8))
            try {
                java.nio.file.Files.move(
                    tmp, target,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            java.nio.file.Files.deleteIfExists(tmp)
        }
        println("[axiom] build status ${if (failure) "failure" else "success"} written to $target")
    }
}

/** Registers the collector and the dataflow action on the root build. */
abstract class AxiomBuildStatusPlugin @javax.inject.Inject constructor(
    private val listeners: org.gradle.build.event.BuildEventsListenerRegistry,
    private val flowScope: org.gradle.api.flow.FlowScope,
    private val flowProviders: org.gradle.api.flow.FlowProviders,
    private val providers: org.gradle.api.provider.ProviderFactory,
) : org.gradle.api.Plugin<org.gradle.api.invocation.Gradle> {

    override fun apply(gradle: org.gradle.api.invocation.Gradle) {
        if (gradle.parent != null) return
        val raw = providers.systemProperty("axiom.buildStatus")
            .orElse(providers.environmentVariable("AXIOM_BUILD_STATUS"))
            .orNull
            ?.takeIf { it.isNotBlank() }
            ?: return
        val statusPath = gradle.startParameter.currentDir.toPath().resolve(raw).normalize().toString()

        val collector = gradle.sharedServices.registerIfAbsent(
            "axiomBuildStatusCollector",
            AxiomBuildStatusCollector::class.java
        ) {}
        listeners.onTaskCompletion(collector)

        val version = gradle.gradleVersion
        flowScope.always(AxiomWriteBuildStatus::class.java) {
            parameters.statusFile.set(statusPath)
            parameters.gradleVersion.set(version)
            parameters.collector.set(collector)
            parameters.buildFailed.set(flowProviders.buildWorkResult.map { it.failure.isPresent })
        }
    }
}

apply<AxiomBuildStatusPlugin>()
