@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private val runnerLogger = KotlinLogging.logger {}

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("UNUSED_PARAMETER") // The existing persistence composition still passes sessions.
internal fun launchCloudScheduleRunner(
    scope: CoroutineScope,
    schedules: PostgresScheduleRepository,
    sessions: PostgresKodexSessionRepository,
    clock: Clock,
    isStopping: () -> Boolean,
    ensureOpen: () -> Unit,
    admissionOpen: () -> Boolean,
    fatal: CompletableDeferred<Throwable>,
): Job = scope.launchRunner("cloud-schedule", isStopping, fatal) {
    launch(CoroutineName("cloud-schedule-listener")) {
        schedules.listenForChanges()
    }
    runRunnerLoop(isStopping, { error ->
        runnerLogger.error(error) { "Cloud schedule runner failed; will retry." }
    }) {
        schedules.nextTriggerAt.transformLatest { nextTrigger ->
            if (nextTrigger == null) return@transformLatest
            val waitDuration = nextTrigger - clock.now()
            if (waitDuration.isPositive()) delay(waitDuration)
            emit(Unit)
        }.first()

        ensureOpen()
        if (!admissionOpen()) {
            delay(20.milliseconds)
            return@runRunnerLoop
        }
        val now = clock.now()
        if (!schedules.claimAndFireDue(now) && schedules.nextTriggerAt.value?.let { it <= now } == true) {
            // All due rows may be locked by another transaction, which could roll back without notifying.
            delay(50.milliseconds)
        }
    }
}

/** Compatibility with the existing persistence start hook; T11a owns await timeout execution. */
@Suppress("UNUSED_PARAMETER")
internal fun launchCloudAwaitDeadlineRunner(
    scope: CoroutineScope,
    sessions: PostgresKodexSessionRepository,
    eventBus: AgentEventBus,
    clock: Clock,
    isStopping: () -> Boolean,
    ensureAdmission: () -> Unit,
    fatal: CompletableDeferred<Throwable>,
): Job = Job().apply { complete() }

private fun CoroutineScope.launchRunner(
    name: String,
    isStopping: () -> Boolean,
    fatal: CompletableDeferred<Throwable>,
    block: suspend CoroutineScope.() -> Unit,
): Job = async(CoroutineName(name), block = block).also { runner ->
    runner.invokeOnCompletion { cause ->
        if (!isStopping() && cause !is CancellationException) {
            fatal.complete(cause ?: IllegalStateException("The $name runner ended unexpectedly."))
        }
    }
}

private suspend fun runRunnerLoop(
    isStopping: () -> Boolean,
    reportRetry: (Exception) -> Unit,
    iteration: suspend () -> Unit,
) {
    var backoff = 200L
    while (!isStopping()) {
        currentCoroutineContext().ensureActive()
        try {
            iteration()
            backoff = 200L
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (retry: Exception) {
            currentCoroutineContext().ensureActive()
            if (isStopping()) return
            try {
                reportRetry(retry)
            } catch (reportFailure: Throwable) {
                if (reportFailure !== retry) reportFailure.addSuppressed(retry)
                throw reportFailure
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(2_000L)
        }
    }
}
