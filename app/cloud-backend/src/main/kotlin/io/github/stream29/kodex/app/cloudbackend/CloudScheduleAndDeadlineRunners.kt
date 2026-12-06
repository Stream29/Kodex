@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl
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
    acpSessions: () -> AcpSessionService?,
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
        val due = schedules.listDue(fireTime)
        if (due.isEmpty()) {
            if (fireTime < wakeTarget) {
                delay(wakeTarget - fireTime + 1.milliseconds)
            }
            return@runRunnerLoop
        }
        var hadDeliveryFailure = false
        for (record in due) {
            ensureOpen()
            if (!admissionOpen()) {
                hadDeliveryFailure = true
                break
            }
            val receiptKey = "${record.scheduleId}:${record.triggerAt.toEpochMilliseconds()}"
            val target = record.target
            val acp = if (target is ScheduleTarget.AcpSession) acpSessions() else null
            val handoffSucceeded = try {
                schedules.withHandoffLock {
                    if (!schedules.existsAt(record.scheduleId, record.triggerAt)) {
                        // Schedule was deleted before durable handoff; deletion wins.
                        return@withHandoffLock false
                    }
                    val targetExists = when (target) {
                        is ScheduleTarget.BuiltInAgent -> {
                            if (sessions.getAgentRecord(target.agentId) == null) {
                                false
                            } else {
                                sessions.turnStore.enqueueScheduleTriggerIfNotRecorded(
                                    agentId = target.agentId,
                                    receiptKey = receiptKey,
                                    control = TurnControl.Steer(
                                        commandId = "schedule:$receiptKey",
                                        targetEpoch = null,
                                        events = listOf(StableScheduleEvent(record.scheduleId, record.description)),
                                    ),
                                )
                                true
                            }
                        }
                        is ScheduleTarget.AcpSession ->
                            checkNotNull(acp) { "ACP session service is not ready." }.deliverSystemEvent(
                                target.acpSessionId, receiptKey, record.scheduleId, record.description,
                            )
                    }
                    if (!targetExists) {
                        runnerLogger.warn {
                            "Dropping orphan schedule ${record.scheduleId} for missing target $target."
                        }
                        schedules.deleteIfAt(record.scheduleId, record.triggerAt)
                    }
                    targetExists
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                runnerLogger.warn(failure) {
                    "Failed durable handoff for schedule ${record.scheduleId} (target $target); will retry."
                }
                hadDeliveryFailure = true
                false
            }
            if (!handoffSucceeded) continue

            // Settle in PG conditionally by (scheduleId, triggerAt) under projectionMutex,
            // then clean up the Redis dedup receipt.
            withContext(NonCancellable) {
                try {
                    val cronExpr = record.cron
                    val nextAt = if (cronExpr == null) {
                        null
                    } else {
                        runCatching { nextCronTriggerAt(cronExpr, maxOf(fireTime, record.triggerAt)) }.getOrNull()
                    }
                    if (nextAt == null) {
                        schedules.deleteIfAt(record.scheduleId, record.triggerAt)
                    } else {
                        schedules.advanceIfAt(record.scheduleId, record.triggerAt, nextAt)
                    }
                    runCatching {
                        when (target) {
                            is ScheduleTarget.BuiltInAgent ->
                                sessions.turnStore.clearScheduleTriggerReceipt(target.agentId, receiptKey)
                            is ScheduleTarget.AcpSession ->
                                checkNotNull(acp).clearSystemEventReceipt(target.acpSessionId, receiptKey)
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (settlementFailure: Exception) {
                    runnerLogger.warn(settlementFailure) {
                        "Failed to settle schedule ${record.scheduleId} in PG after durable handoff; receipt retained for dedup."
                    }
                    hadDeliveryFailure = true
                }
            }
        }
        if (hadDeliveryFailure) {
            delay(100.milliseconds)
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
