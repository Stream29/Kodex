import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import kotlin.concurrent.withLock
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.process.ExecOperations
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskOperationResult
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult

internal const val PRODUCT_TEST_OUTCOME_SERVICE_NAME: String = "kodexProductTestTaskOutcomes"

internal val FULL_LANE_DISALLOWED_ENV_NAMES: List<String> = listOf(
    "TESTBALLOON_INCLUDE_PATTERNS",
    "TESTBALLOON_EXCLUDE_PATTERNS",
    "TESTBALLOON_REPORTING",
    "TESTBALLOON_REPORTING_PATH_LIMIT",
    "TESTBALLOON_REPORTING_PATH_LIMIT_BELOW_TOP_LEVEL",
    "KODEX_TEST_SEED",
)

public enum class ProductTestTaskOutcome {
    EXECUTED,
    UP_TO_DATE,
    FROM_CACHE,
    SKIPPED,
    NO_SOURCE,
    FAILED,
}

public data class RecordedTaskOutcome(
    public val outcome: ProductTestTaskOutcome,
    public val detail: String,
)

/**
 * Configuration-Cache-safe BuildService subscribed via [BuildEventsListenerRegistry] to record
 * the exact Gradle execution outcome of every completed task in the current build.
 */
public abstract class ProductTestTaskOutcomeService :
    BuildService<BuildServiceParameters.None>,
    OperationCompletionListener {

    private val lock: ReentrantLock = ReentrantLock()
    private val updated: Condition = lock.newCondition()
    private val outcomesByTaskPath: HashMap<String, RecordedTaskOutcome> = HashMap()

    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent) return
        val taskPath = event.descriptor.taskPath
        val recorded = classifyOutcome(event.result)
        lock.withLock {
            outcomesByTaskPath[taskPath] = recorded
            updated.signalAll()
        }
    }

    /**
     * Waits briefly for the asynchronous build-event dispatcher thread to deliver any already-queued
     * completion events for [expectedTaskPaths], returning immediately once all are present.
     */
    public fun awaitOutcomes(
        expectedTaskPaths: Collection<String>,
        timeoutMillis: Long = 2_000L,
    ): Map<String, RecordedTaskOutcome> {
        val expectedSet = expectedTaskPaths.toSet()
        if (expectedSet.isEmpty()) return emptyMap()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        lock.withLock {
            while (!expectedSet.all(outcomesByTaskPath::containsKey)) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) break
                updated.awaitNanos(remainingNanos)
            }
            return expectedSet.mapNotNull { path ->
                outcomesByTaskPath[path]?.let { path to it }
            }.toMap()
        }
    }

    private fun classifyOutcome(result: TaskOperationResult): RecordedTaskOutcome = when (result) {
        is TaskSkippedResult -> {
            val skipMessage = result.skipMessage.orEmpty()
            if (skipMessage == "NO-SOURCE") {
                RecordedTaskOutcome(ProductTestTaskOutcome.NO_SOURCE, skipMessage)
            } else {
                RecordedTaskOutcome(ProductTestTaskOutcome.SKIPPED, skipMessage.ifBlank { "SKIPPED" })
            }
        }
        is TaskFailureResult -> RecordedTaskOutcome(ProductTestTaskOutcome.FAILED, "FAILED")
        is TaskSuccessResult -> when {
            result.isFromCache -> RecordedTaskOutcome(ProductTestTaskOutcome.FROM_CACHE, "FROM-CACHE")
            result.isUpToDate -> RecordedTaskOutcome(ProductTestTaskOutcome.UP_TO_DATE, "UP-TO-DATE")
            else -> RecordedTaskOutcome(ProductTestTaskOutcome.EXECUTED, "EXECUTED")
        }
        else -> RecordedTaskOutcome(ProductTestTaskOutcome.SKIPPED, result.javaClass.simpleName)
    }
}

public open class ProductTestOutcomeTrackingPlugin @Inject constructor(
    private val buildEventsListenerRegistry: BuildEventsListenerRegistry,
) : Plugin<Project> {
    override fun apply(target: Project) {
        val service = target.gradle.sharedServices.registerIfAbsent(
            PRODUCT_TEST_OUTCOME_SERVICE_NAME,
            ProductTestTaskOutcomeService::class.java,
        ) {}
        buildEventsListenerRegistry.onTaskCompletion(service)
    }
}

public abstract class CheckFullLaneEnvironmentTask : DefaultTask() {
    @get:Input
    public abstract val disallowedEnvVars: MapProperty<String, String>

    @TaskAction
    public fun verifyCleanEnvironment() {
        enforceNoLeakedFullLaneEnv(laneDisplayName = "full product test lanes", configuredLeaks = disallowedEnvVars.get())
    }
}

public abstract class ProductTestLane : DefaultTask() {
    @get:Input
    public abstract val laneName: Property<String>

    @get:Input
    public abstract val auditEnabled: Property<Boolean>

    @get:Input
    public abstract val pythonCommand: Property<String>

    @get:Internal
    public abstract val auditScript: RegularFileProperty

    @get:Input
    public abstract val minimumTests: Property<Int>

    @get:Input
    public abstract val reportDirectories: ListProperty<String>

    @get:Input
    public abstract val expectedTestTasks: MapProperty<String, String>

    @get:Input
    public abstract val disallowedEnvVars: MapProperty<String, String>

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val expectedCasesFile: RegularFileProperty

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val expectedSuitesFile: RegularFileProperty

    @get:ServiceReference(PRODUCT_TEST_OUTCOME_SERVICE_NAME)
    public abstract val outcomeService: Property<ProductTestTaskOutcomeService>

    @get:Inject
    public abstract val execOperations: ExecOperations

    @TaskAction
    public fun auditReports() {
        val lane = laneName.get()
        enforceNoLeakedFullLaneEnv(laneDisplayName = lane, configuredLeaks = disallowedEnvVars.get())

        val expectedTasks = expectedTestTasks.get()
        if (expectedTasks.isEmpty()) {
            throw GradleException("Product test lane '$lane' has no expected test tasks configured.")
        }

        val observedOutcomes = outcomeService.get().awaitOutcomes(expectedTasks.keys)
        val counts = LinkedHashMap<ProductTestTaskOutcome, Int>()
        for (outcome in ProductTestTaskOutcome.entries) {
            counts[outcome] = 0
        }
        val problems = mutableListOf<String>()

        for ((taskPath, reportDirPath) in expectedTasks.entries.sortedBy { it.key }) {
            val recorded = observedOutcomes[taskPath]
            if (recorded == null) {
                problems.add(
                    "$taskPath: NOT_EXECUTED (no completion event recorded; task may have been excluded via -x)",
                )
                continue
            }
            counts[recorded.outcome] = (counts[recorded.outcome] ?: 0) + 1
            when (recorded.outcome) {
                ProductTestTaskOutcome.SKIPPED,
                ProductTestTaskOutcome.NO_SOURCE,
                ProductTestTaskOutcome.FAILED,
                -> {
                    problems.add(
                        "$taskPath: disallowed task outcome ${recorded.outcome} (${recorded.detail}); " +
                            "refusing to accept potentially stale reports in $reportDirPath",
                    )
                    continue
                }
                ProductTestTaskOutcome.EXECUTED,
                ProductTestTaskOutcome.UP_TO_DATE,
                ProductTestTaskOutcome.FROM_CACHE,
                -> {
                    val reportDir = File(reportDirPath)
                    val xmlFiles = reportDir.listFiles { file ->
                        file.isFile && file.name.startsWith("TEST-") && file.name.endsWith(".xml")
                    }
                    if (!reportDir.isDirectory || xmlFiles.isNullOrEmpty()) {
                        problems.add(
                            "$taskPath (${recorded.outcome}): report directory has no TEST-*.xml files: $reportDirPath",
                        )
                    }
                }
            }
        }

        logger.lifecycle(
            "ProductTestLane '{}' task outcomes ({} tasks): EXECUTED={}, UP-TO-DATE={}, FROM-CACHE={}, SKIPPED={}, NO-SOURCE={}, FAILED={}",
            lane,
            expectedTasks.size,
            counts[ProductTestTaskOutcome.EXECUTED],
            counts[ProductTestTaskOutcome.UP_TO_DATE],
            counts[ProductTestTaskOutcome.FROM_CACHE],
            counts[ProductTestTaskOutcome.SKIPPED],
            counts[ProductTestTaskOutcome.NO_SOURCE],
            counts[ProductTestTaskOutcome.FAILED],
        )

        if (problems.isNotEmpty()) {
            throw GradleException(
                "ProductTestLane '$lane' task-outcome audit failed:\n" +
                    problems.joinToString("\n") { "  - $it" },
            )
        }

        if (!auditEnabled.get()) return

        val command = mutableListOf(
            pythonCommand.get(),
            auditScript.get().asFile.absolutePath,
            "--minimum",
            minimumTests.get().toString(),
            "--no-duplicates",
            "--lane",
            lane,
        )
        if (expectedCasesFile.isPresent) {
            command.add("--expected-cases")
            command.add(expectedCasesFile.get().asFile.absolutePath)
        }
        if (expectedSuitesFile.isPresent) {
            command.add("--expected-suites")
            command.add(expectedSuitesFile.get().asFile.absolutePath)
        }
        command.addAll(reportDirectories.get())

        execOperations.exec {
            commandLine(command)
        }
    }
}

private fun enforceNoLeakedFullLaneEnv(
    laneDisplayName: String,
    configuredLeaks: Map<String, String>,
) {
    val leaked = LinkedHashMap<String, String>()
    for ((key, value) in configuredLeaks) {
        if (value.isNotBlank()) {
            leaked[key] = value
        }
    }
    for ((key, value) in System.getenv()) {
        if ((key.startsWith("TESTBALLOON_") || key == "KODEX_TEST_SEED") && value.isNotBlank()) {
            leaked.putIfAbsent(key, value)
        }
    }
    if (leaked.isNotEmpty()) {
        val summary = leaked.keys.sorted().joinToString("\n") { name -> "  - $name" }
        throw GradleException(
            "Full product test lane '$laneDisplayName' rejects leaked TESTBALLOON_* or KODEX_TEST_SEED " +
                "environment variables (unset them before running a full lane):\n$summary",
        )
    }
}
