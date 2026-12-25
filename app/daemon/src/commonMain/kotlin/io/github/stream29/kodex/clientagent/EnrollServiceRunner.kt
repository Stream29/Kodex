@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.runHandoffLauncher
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.RawProcessCommand
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal val EnrollStageBudget: Duration = 20.seconds

internal sealed interface EnrollStepResult {
    data class Exited(
        val exitCode: Int,
        val output: String?,
        val cleanupIssue: String?,
    ) : EnrollStepResult

    data object TimedOut : EnrollStepResult
    data class Failed(val issue: String) : EnrollStepResult
}

internal data class EnrollStageOutcome<T>(
    val value: T,
    val cleanupIssue: String?,
)

internal class EnrollServiceStage(
    private val client: ShellClient,
    private val deadline: TimeSource.Monotonic.ValueTimeMark,
    private val firstAsyncFailure: AtomicReference<Throwable?>,
) {
    fun hasBudget(): Boolean = !deadline.hasPassedNow()

    private fun remainingBudget(): Duration = -deadline.elapsedNow()

    suspend fun runStep(
        stepName: String,
        command: RawProcessCommand,
        readStdoutLimit: UInt? = null,
    ): EnrollStepResult {
        val remaining = remainingBudget()
        if (!remaining.isPositive()) return EnrollStepResult.TimedOut

        val asyncBefore = firstAsyncFailure.load()
        var session: ProcessSession? = null
        var observedExit: Int? = null
        var observedOutput: String? = null
        var observedInBudget = false
        var timedOut = false
        var stepFailure: Throwable? = null
        var cleanupIssue: String? = null

        fun recordCleanup(stage: String, failure: Throwable) {
            if (cleanupIssue == null) {
                cleanupIssue = "$stage: ${failure.safeTypeName()}"
            }
        }

        try {
            val result = withTimeoutOrNull(remaining) {
                currentCoroutineContext().ensureActive()
                val started = client.start(command)
                session = started
                started.closeStdin()
                val code = started.exitCode.await()
                val text = if (readStdoutLimit != null) {
                    val slice = started.stdout.read(offset = 0uL, limit = readStdoutLimit)
                    if (slice.omittedByteCount == 0uL && slice.totalByteCount <= readStdoutLimit.toULong()) {
                        slice.renderedBytes().decodeToString()
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (!deadline.hasPassedNow()) {
                    observedExit = code
                    observedOutput = text
                    observedInBudget = true
                }
                code
            }
            if (result == null && !observedInBudget) {
                timedOut = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (failure: Throwable) {
            stepFailure = failure
        } finally {
            withContext(NonCancellable) {
                val owned = session
                if (owned != null) {
                    if (!observedInBudget) {
                        try {
                            owned.close()
                        } catch (failure: Throwable) {
                            recordCleanup("$stepName close", failure)
                        }
                    }
                    try {
                        owned.scope.coroutineContext[Job]?.join()
                    } catch (failure: Throwable) {
                        recordCleanup("$stepName join", failure)
                    }
                }
            }
        }

        currentCoroutineContext().ensureActive()

        val asyncAfter = firstAsyncFailure.load()
        if (asyncAfter != null && asyncAfter !== asyncBefore && cleanupIssue == null) {
            cleanupIssue = "$stepName async cleanup: ${asyncAfter.safeTypeName()}"
        }

        return when {
            observedInBudget -> EnrollStepResult.Exited(
                exitCode = checkNotNull(observedExit),
                output = observedOutput,
                cleanupIssue = cleanupIssue,
            )
            timedOut -> EnrollStepResult.TimedOut
            stepFailure != null -> EnrollStepResult.Failed("$stepName: ${stepFailure.safeTypeName()}")
            else -> EnrollStepResult.TimedOut
        }
    }
}

internal suspend fun <T> withEnrollServiceStage(
    stageName: String,
    budget: Duration = EnrollStageBudget,
    block: suspend EnrollServiceStage.() -> T,
): EnrollStageOutcome<T> {
    val caller = currentCoroutineContext()
    val stageJob = SupervisorJob(caller[Job])
    val firstAsyncFailure = AtomicReference<Throwable?>(null)
    val handler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            firstAsyncFailure.compareAndSet(null, throwable)
        }
    }
    val stageScope = CoroutineScope(caller + stageJob + handler)
    val client = try {
        stageScope.ShellClient()
    } catch (failure: Throwable) {
        stageJob.complete()
        throw failure
    }
    val deadline = TimeSource.Monotonic.markNow() + budget
    val stage = EnrollServiceStage(client, deadline, firstAsyncFailure)

    var stageCleanupIssue: String? = null
    fun recordStageCleanup(step: String, failure: Throwable) {
        if (stageCleanupIssue == null) {
            stageCleanupIssue = "$stageName $step: ${failure.safeTypeName()}"
        }
    }

    val value = try {
        stage.block()
    } finally {
        withContext(NonCancellable) {
            try {
                client.close()
            } catch (failure: Throwable) {
                recordStageCleanup("close client", failure)
            }
            try {
                client.coroutineContext.job.join()
            } catch (failure: Throwable) {
                recordStageCleanup("join client", failure)
            }
            stageJob.complete()
            stageJob.join()
        }
    }

    currentCoroutineContext().ensureActive()

    if (stageCleanupIssue == null) {
        firstAsyncFailure.load()?.let { failure ->
            stageCleanupIssue = "$stageName async cleanup: ${failure.safeTypeName()}"
        }
    }
    return EnrollStageOutcome(value = value, cleanupIssue = stageCleanupIssue)
}

internal sealed interface EnrollFallbackOutcome {
    data class Exited(val exitCode: Int) : EnrollFallbackOutcome
    data object TimedOut : EnrollFallbackOutcome
    data class Failed(val issue: String) : EnrollFallbackOutcome
}

internal suspend fun runEnrollFallbackLauncher(
    command: ProcessCommand,
    budget: Duration = EnrollStageBudget,
): EnrollFallbackOutcome {
    val deadline = TimeSource.Monotonic.markNow() + budget
    var observedExit: Int? = null
    var observedInBudget = false
    var timedOut = false
    var launchFailure: Throwable? = null

    try {
        val result = withTimeoutOrNull(budget) {
            currentCoroutineContext().ensureActive()
            val code = runHandoffLauncher(command)
            if (!deadline.hasPassedNow()) {
                observedExit = code
                observedInBudget = true
            }
            code
        }
        if (result == null && !observedInBudget) {
            timedOut = true
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Error) {
        throw error
    } catch (failure: Throwable) {
        launchFailure = failure
    }

    currentCoroutineContext().ensureActive()

    return when {
        observedInBudget -> EnrollFallbackOutcome.Exited(checkNotNull(observedExit))
        timedOut -> EnrollFallbackOutcome.TimedOut
        launchFailure != null -> EnrollFallbackOutcome.Failed(launchFailure.safeTypeName())
        else -> EnrollFallbackOutcome.TimedOut
    }
}

internal fun Throwable.safeTypeName(): String = this::class.simpleName ?: "Throwable"
