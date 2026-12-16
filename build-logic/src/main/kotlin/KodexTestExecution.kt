import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

/**
 * Default JVM test fork count across Kodex test tasks.
 *
 * TestBalloon executes all suites in a JVM compilation through a single generated `JvmEntryPoint`
 * class, so raising `maxParallelForks` cannot split TestBalloon leaf tests across JVMs. Parallel
 * execution inside a module should instead use `testSuite(compartment = { TestCompartment.Concurrent })`
 * with a shared `Dispatchers.Default.limitedParallelism(n)` instance or worker-level coroutine
 * `Semaphore` when throttling is required (never custom per-suite compartments).
 */
public const val DEFAULT_JVM_MAX_PARALLEL_FORKS: Int = 1

/** Upper bound for explicit non-single-entry JVM multi-fork opt-ins. */
public const val MAX_EXPLICIT_JVM_PARALLEL_FORKS: Int = 4

private const val SAFE_JVM_EXECUTION_APPLIED_KEY: String = "kodex.safeJvmTestExecutionApplied"
private const val SAFE_NATIVE_EXECUTION_APPLIED_KEY: String = "kodex.safeNativeTestExecutionApplied"
private const val EXPLICIT_PARALLEL_FORKS_KEY: String = "kodex.explicitParallelForks"

/**
 * Pins every JVM [Test] task in this project to `maxParallelForks = 1` unless the task explicitly
 * opted in via [optInMultiClassParallelForks] for a proven multi-class non-single-entry runner.
 */
internal fun Project.configureSafeJvmTestExecution() {
    if (extensions.extraProperties.has(SAFE_JVM_EXECUTION_APPLIED_KEY)) return
    extensions.extraProperties.set(SAFE_JVM_EXECUTION_APPLIED_KEY, true)

    val logTestProgress = providers.gradleProperty("kodexTestProgress")
        .map { it.equals("true", ignoreCase = true) }
        .getOrElse(false)

    tasks.withType(Test::class.java).configureEach {
        val testTask = this
        if (!testTask.extensions.extraProperties.has(EXPLICIT_PARALLEL_FORKS_KEY)) {
            testTask.maxParallelForks = DEFAULT_JVM_MAX_PARALLEL_FORKS
        }
        if (logTestProgress) {
            testTask.testLogging {
                events(TestLogEvent.STARTED, TestLogEvent.FAILED, TestLogEvent.SKIPPED)
                exceptionFormat = TestExceptionFormat.FULL
                showExceptions = true
                showCauses = true
                showStackTraces = true
            }
        }
    }
}

/**
 * Preserves host `TMPDIR` forwarding on every [KotlinNativeTest] task without reading the full
 * task environment (which avoids realizing SwiftPM task-backed providers prematurely).
 */
internal fun Project.configureSafeNativeTestExecution() {
    if (extensions.extraProperties.has(SAFE_NATIVE_EXECUTION_APPLIED_KEY)) return
    extensions.extraProperties.set(SAFE_NATIVE_EXECUTION_APPLIED_KEY, true)

    val tmpDirValue = providers.environmentVariable("TMPDIR").orNull
        ?.takeIf(String::isNotBlank)
        ?: System.getProperty("java.io.tmpdir")

    tasks.withType(KotlinNativeTest::class.java).configureEach {
        if (providers.gradleProperty("kodexTestProgress").orNull.toBoolean()) {
            testLogging.events(TestLogEvent.STARTED, TestLogEvent.PASSED, TestLogEvent.FAILED, TestLogEvent.SKIPPED)
        }
        // Do not read the task environment: SwiftPM contributes task-backed providers.
        environment("TMPDIR", tmpDirValue)
    }
}

/** Applies both JVM and Native safe concurrency defaults for Kotlin Multiplatform modules. */
internal fun Project.configureSafeKmpTestExecution() {
    configureSafeJvmTestExecution()
    configureSafeNativeTestExecution()
}

/**
 * Explicit opt-in for non-single-entry JVM [Test] tasks whose test classes are verified to be
 * independent and discovered across multiple classes. Enforces host CPU and upper-bound quotas.
 */
public fun Test.optInMultiClassParallelForks(
    requestedForks: Int,
    justification: String,
) {
    if (justification.isBlank()) {
        throw GradleException("Task $path must provide a non-blank justification for optInMultiClassParallelForks.")
    }
    if (requestedForks !in 1..MAX_EXPLICIT_JVM_PARALLEL_FORKS) {
        throw GradleException(
            "Task $path requested maxParallelForks=$requestedForks outside allowed range 1..$MAX_EXPLICIT_JVM_PARALLEL_FORKS.",
        )
    }
    val hostCap = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val effectiveForks = minOf(requestedForks, hostCap)
    extensions.extraProperties.set(EXPLICIT_PARALLEL_FORKS_KEY, justification)
    maxParallelForks = effectiveForks
}

internal fun TaskProvider<Task>.checkMissingStorageEnvOnExecute(missingEnvNames: List<String>) {
    val missingSnapshot = missingEnvNames.toList()
    configure {
        doFirst(
            object : Action<Task> {
                override fun execute(task: Task) {
                    if (missingSnapshot.isNotEmpty()) {
                        throw GradleException(
                            "testStorageIntegration requires PostgreSQL 17, Redis 7, and the native CLI. Missing environment variables:\n" +
                                missingSnapshot.joinToString("\n") { "  $it" },
                        )
                    }
                }
            },
        )
    }
}

internal fun TaskProvider<ProductTestLane>.configureNativeLaneGuards(
    nativeTarget: String?,
    hostOs: String,
    hostArch: String,
    fixtureSmoke: Boolean,
) {
    configure {
        doFirst(
            object : Action<Task> {
                override fun execute(task: Task) {
                    if (nativeTarget == null) throw GradleException("No Native test target supports $hostOs/$hostArch.")
                    if (fixtureSmoke) throw GradleException("Use testLiveProbes for FHP smoke tests.")
                }
            },
        )
    }
}

internal fun TaskProvider<ProductTestLane>.configureWebLaneGuards(
    fixtureSmoke: Boolean,
) {
    configure {
        doFirst(
            object : Action<Task> {
                override fun execute(task: Task) {
                    if (fixtureSmoke) throw GradleException("Use testLiveProbes for FHP smoke tests.")
                }
            },
        )
    }
}

internal fun TaskProvider<ProductTestLane>.configureLiveLaneGuards(
    nativeTarget: String?,
    fixtureSmoke: Boolean,
) {
    configure {
        doFirst(
            object : Action<Task> {
                override fun execute(task: Task) {
                    if (fixtureSmoke && nativeTarget != "linuxX64") {
                        throw GradleException("The FHP smoke tests require a Linux x64 host.")
                    }
                }
            },
        )
    }
}

internal fun TaskProvider<ProductTestLane>.attachShardedWasmTestTask(
    project: Project,
    shardedTask: TaskProvider<WasmJsBrowserShardedTestTask>,
) {
    val taskPath = if (project.path == ":") ":$WASM_SHARDED_TEST_TASK_NAME" else "${project.path}:$WASM_SHARDED_TEST_TASK_NAME"
    val reportDir = shardedTask.map { it.junitXmlOutputDir.get().asFile.absolutePath }
    configure {
        dependsOn(shardedTask)
        reportDirectories.add(reportDir)
        expectedTestTasks.put(taskPath, reportDir)
    }
}

internal fun TaskProvider<ProductTestLane>.attachAbstractTestTask(
    project: Project,
    taskName: String,
) {
    val test = project.tasks.named(taskName, AbstractTestTask::class.java)
    test.configure {
        cleanJunitXmlReportOnExecute()
    }
    val taskPath = if (project.path == ":") ":$taskName" else "${project.path}:$taskName"
    val reportDir = test.map { it.reports.junitXml.outputLocation.get().asFile.absolutePath }
    configure {
        dependsOn(test)
        reportDirectories.add(reportDir)
        expectedTestTasks.put(taskPath, reportDir)
    }
}
