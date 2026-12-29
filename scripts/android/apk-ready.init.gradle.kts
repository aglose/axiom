// Keep APK publication independent of the console format. A success event includes
// UP-TO-DATE and FROM-CACHE. Skipped tasks and failed tasks never publish.
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSuccessResult

abstract class AxiomApkEvents : BuildService<AxiomApkEvents.Params>, OperationCompletionListener {
    interface Params : BuildServiceParameters {
        val directory: Property<String>
        val outputs: MapProperty<String, String>
    }

    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent || event.result !is TaskSuccessResult) return
        val taskPath = event.descriptor.taskPath
        val outputs = parameters.outputs.get()[taskPath] ?: return
        val folder = File(parameters.directory.get())
        val tmp = File.createTempFile("apk", ".tmp", folder)
        tmp.writeText(taskPath + "\n" + outputs)
        java.nio.file.Files.move(tmp.toPath(), File(folder, tmp.name + ".ready").toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }
}

abstract class AxiomApkPlugin @javax.inject.Inject constructor(
    private val events: BuildEventsListenerRegistry,
    private val providers: ProviderFactory,
    private val objects: ObjectFactory
) : Plugin<Gradle> {
    override fun apply(gradle: Gradle) {
        // A shared directory holds Gradle task outputs only. Each checkout keeps its own
        // execution history, configuration cache and output directories.
        val cache = providers.systemProperty("axiom.apk.buildCache").orNull
        if (cache != null) gradle.settingsEvaluated {
            buildCache.remote?.isEnabled = false
            buildCache.local.directory = File(cache)
            buildCache.local.isEnabled = true
            buildCache.local.isPush = true
        }
        if (gradle.parent != null) return
        val tasksToWatch = providers.systemProperty("axiom.apk.tasks").orNull?.split(",")?.toSet() ?: return
        val outputs = objects.mapProperty(String::class.java, String::class.java)
        gradle.beforeProject {
            tasks.configureEach {
                if (path in tasksToWatch) {
                    val declared = this.outputs.files
                    outputs.put(path, providers.provider {
                        declared.files.joinToString("\n") { it.absolutePath }
                    })
                }
            }
        }
        val service = gradle.sharedServices.registerIfAbsent("axiomApkEvents", AxiomApkEvents::class.java) {
            parameters.directory.set(providers.environmentVariable("AXIOM_APK_EVENTS"))
            parameters.outputs.set(outputs)
        }
        events.onTaskCompletion(service)
    }
}

apply<AxiomApkPlugin>()
