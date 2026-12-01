@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private val runnerLogger = KotlinLogging.logger {}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun launchCloudScheduleRunner(
    scope: CoroutineScope,
    schedules: PostgresScheduleRepository,
    sessions: PostgresKodexSessionRepository,
    eventBus: AgentEventBus,
    clock: Clock,
    isStopping: () -> Boolean,
    ensureOpen: () -> Unit,
    admissionOpen: () -> Boolean,
    fatal: CompletableDeferred<Throwable>,
): Job = scope.launchRunner("cloud-schedule", isStopping, fatal) {
    runRunnerLoop(isStopping, { error ->
        runnerLogger.error(error) { "Cloud schedule runner failed; will retry." }
    }) {
        val wakeTarget = schedules.nextTriggerAt.transformLatest { nextTrigger ->
            if (nextTrigger == null) return@transformLatest
            val waitDuration = nextTrigger - clock.now()
            if (waitDuration.isPositive()) delay(waitDuration)
            emit(nextTrigger)
        }.first()

        ensureOpen()
        if (!admissionOpen()) {
            delay(20.milliseconds)
            return@runRunnerLoop
        }
        val fireTime = clock.now()
        val claimed = schedules.claimDue(fireTime)
        if (claimed.isEmpty()) {
            if (fireTime < wakeTarget) {
                delay(wakeTarget - fireTime + 1.milliseconds)
            }
            return@runRunnerLoop
        }
        var hadDeliveryFailure = false
        for ((index, record) in claimed.withIndex()) {
            ensureOpen()
            if (!admissionOpen()) {
                withContext(NonCancellable) {
                    for (remaining in claimed.subList(index, claimed.size)) {
                        restoreUnprocessedClaimedSchedule(schedules, remaining)
                    }
                }
                hadDeliveryFailure = true
                break
            }
            val shouldBackoff = withContext(NonCancellable) {
                try {
                    eventBus.submitScheduleTrigger(
                        agentId = record.agentId,
                        scheduleId = record.scheduleId,
                        description = record.description,
                    )
                    false
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (deliveryFailure: Exception) {
                    val targetMissing = try {
                        sessions.getAgentRecord(record.agentId) == null
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        false
                    }
                    if (targetMissing) {
                        runnerLogger.warn(deliveryFailure) {
                            "Dropping orphan schedule ${record.scheduleId} for missing agent ${record.agentId}."
                        }
                        if (record.cron != null) {
                            runCatching { schedules.delete(record.scheduleId) }
                        }
                        false
                    } else {
                        runnerLogger.warn(deliveryFailure) {
                            "Failed to deliver schedule ${record.scheduleId} to agent ${record.agentId}; restoring for retry."
                        }
                        restoreUnprocessedClaimedSchedule(schedules, record)
                        true
                    }
                }
            }
            if (shouldBackoff) hadDeliveryFailure = true
        }
        if (hadDeliveryFailure) {
            delay(100.milliseconds)
        }
    }
}

private suspend fun restoreUnprocessedClaimedSchedule(
    schedules: PostgresScheduleRepository,
    record: ScheduleRecord,
) {
    runCatching {
        if (record.cron == null) {
            schedules.create(
                agentId = record.agentId,
                triggerAt = record.triggerAt,
                cron = null,
                description = record.description,
                createdAt = record.createdAt,
            )
        } else {
            schedules.advance(record.scheduleId, record.triggerAt)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun launchCloudAwaitDeadlineRunner(
    scope: CoroutineScope,
    sessions: PostgresKodexSessionRepository,
    eventBus: AgentEventBus,
    clock: Clock,
    isStopping: () -> Boolean,
    ensureAdmission: () -> Unit,
    fatal: CompletableDeferred<Throwable>,
): Job = scope.launchRunner("cloud-await-event", isStopping, fatal) {
    val runnerScope = this
    val inFlight = MutableStateFlow(emptySet<AgentId>())
    runRunnerLoop(isStopping, { error ->
        runnerLogger.error(error) { "Cloud await deadline runner failed; will retry." }
    }) {
        val candidates = combine(sessions.pendingAwaitDeadlines, inFlight) { deadlines, busy ->
            deadlines.filterKeys { it !in busy }
        }.transformLatest { deadlines ->
            val earliest = deadlines.values.minOfOrNull { it.timeoutAt } ?: return@transformLatest
            val remaining = earliest - clock.now()
            if (remaining.isPositive()) delay(remaining)
            val now = clock.now()
            emit(deadlines.filterValues { it.timeoutAt <= now })
        }.first()
        for ((agentId, expected) in candidates) {
            inFlight.update { it + agentId }
            runnerScope.launch {
                try {
                    ensureAdmission()
                    eventBus.submitAwaitDeadline(agentId, expected)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    if (!isStopping()) {
                        runnerLogger.warn(error) {
                            "Could not check await_event deadline for Agent $agentId; will retry."
                        }
                    }
                } finally {
                    try {
                        if (sessions.pendingAwaitDeadlines.value[agentId] == expected) {
                            delay(200.milliseconds)
                        }
                    } finally {
                        inFlight.update { it - agentId }
                    }
                }
            }
        }
    }
}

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
