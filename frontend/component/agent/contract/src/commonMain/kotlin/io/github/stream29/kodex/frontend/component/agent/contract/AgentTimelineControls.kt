package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.CompactResultStatus
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val CompactResultRouteId: String = "A71"
private val CompactResultInitialPollDelay: Duration = 250.milliseconds
private val CompactResultMaxPollDelay: Duration = 4.seconds
private val CompactResultBusyMinPollDelay: Duration = 2.seconds

@OptIn(ExperimentalUuidApi::class)
public actual suspend fun <T> observeAgentCommand(
    observations: AgentTurnObservations,
    publishedCore: StateFlow<AgentSnapshotResult?>,
    admit: suspend (commandId: String, before: TimelineHead) -> TurnControlAccepted,
    extraObservation: StateFlow<*>?,
    evaluate: suspend (AgentCommandObservation) -> AgentCommandSettlement<T>,
): T = supervisorScope {
    val commandId = Uuid.random().toString()
    val round = observations.captureObservationRound()
    val before = observations.head.value
    val queueBefore = observations.controls.value.version
    val rejection = CompletableDeferred<TurnError>()
    val tap = launch(start = CoroutineStart.UNDISPATCHED) {
        observations.turnErrors.collect { if (it.commandId == commandId) rejection.complete(it) }
    }
    try {
        round?.ensureCurrent()
        val accepted = admit(commandId, before)
        check(accepted.commandId == commandId) { "Admission returned a different command ID." }
        val graceExpired = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<T>()
        val settlement = launch {
            var seenQueued = false
            var graceJob: Job? = null
            try {
                combine(
                    observations.head,
                    observations.controls,
                    observations.turnState,
                    publishedCore,
                    extraObservation ?: flowOf(null),
                ) { head, queue, turn, snapshot, _ ->
                    val queued = queue.commands.any { it.commandId == commandId }
                    seenQueued = seenQueued || queued
                    // The state flow may conflate enqueue and removal, which each advance the queue version.
                    val left = !queued && (seenQueued || queue.version < queueBefore || queue.version - queueBefore >= 2)
                    if (left && turn == TurnState.NotActive) {
                        if (graceJob == null) {
                            graceJob = launch {
                                // Head, core and errors can arrive independently after idle. Unrelated updates
                                // must not restart the grace period indefinitely.
                                delay(2.seconds)
                                graceExpired.complete(Unit)
                            }
                        }
                    } else {
                        graceJob?.cancel()
                        graceJob = null
                    }
                    AgentCommandObservation(
                        before = before,
                        head = head,
                        turnState = turn,
                        publishedCore = snapshot,
                        leftQueue = left,
                    )
                }.collectLatest { observation ->
                    val result = try {
                        evaluate(observation)
                    } catch (_: RevertClockMismatchException) {
                        AgentCommandSettlement.Pending
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        outcome.completeExceptionally(failure)
                        return@collectLatest
                    }
                    when (result) {
                        AgentCommandSettlement.Pending -> Unit
                        is AgentCommandSettlement.Settled -> outcome.complete(result.value)
                        AgentCommandSettlement.Unknown ->
                            outcome.completeExceptionally(AgentTimelineControlOutcomeUnknown(commandId))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                outcome.completeExceptionally(failure)
            }
        }
        try {
            select<T> {
                rejection.onAwait { throw AgentTimelineControlRejected(it) }
                round?.lost?.onAwait { throw AgentTimelineControlOutcomeUnknown(commandId) }
                outcome.onAwait { it }
                graceExpired.onAwait { throw AgentTimelineControlOutcomeUnknown(commandId) }
            }
        } finally {
            settlement.cancel()
        }
    } finally {
        tap.cancel()
    }
}

public actual fun createAgentTimelineControls(
    owner: CoroutineScope,
    observations: AgentTurnObservations,
    publishedCore: StateFlow<AgentSnapshotResult?>,
    submit: suspend (TurnControl) -> TurnControlAccepted,
    queryCompactResult: suspend (CompactResultQuery) -> CompactResult,
): AgentTimelineControls = ObservedTimelineControls(owner, observations, publishedCore, submit, queryCompactResult)

private class ObservedTimelineControls(
    private val owner: CoroutineScope,
    private val observations: AgentTurnObservations,
    private val publishedCore: StateFlow<AgentSnapshotResult?>,
    private val submit: suspend (TurnControl) -> TurnControlAccepted,
    private val queryCompactResult: suspend (CompactResultQuery) -> CompactResult,
) : AgentTimelineControls {
    private val busy = MutableStateFlow(false)
    override val inProgress: StateFlow<Boolean> = busy.asStateFlow()

    override suspend fun revert(untilExclusive: Long, expectedRevertClock: RevertClock, resume: Boolean) {
        run(ignoreBusy = false) {
            observeAgentCommand(
                observations = observations,
                publishedCore = publishedCore,
                admit = { id, head ->
                    if (head.revertClock != expectedRevertClock) throw RevertClockMismatchException(expectedRevertClock, head.revertClock)
                    require(untilExclusive > 1L && untilExclusive - 1 <= head.headIndex) {
                        "Invalid history boundary: $untilExclusive."
                    }
                    submit(TurnControl.Revert(id, expectedRevertClock, untilExclusive, resume))
                },
            ) { obs ->
                if (obs.leftQueue &&
                    obs.head.revertClock.value > obs.before.revertClock.value &&
                    obs.head.revertClock.value - obs.before.revertClock.value == 1L
                ) {
                    AgentCommandSettlement.Settled(Unit)
                } else {
                    AgentCommandSettlement.Pending
                }
            }
        }
    }

    override suspend fun compact(resume: Boolean?): CompactResult? =
        run(ignoreBusy = true) {
            var issuedCommandId: String? = null
            var targetRevertClock: RevertClock? = null
            var queriedAfterLeftQueue = false
            var lastQueriedHead: TimelineHead? = null
            var pollDelay = CompactResultInitialPollDelay
            val clock = TimeSource.Monotonic
            var nextPollAt = clock.markNow() + CompactResultInitialPollDelay
            observeAgentCommand(
                observations = observations,
                publishedCore = publishedCore,
                admit = { id, head ->
                    issuedCommandId = id
                    targetRevertClock = head.revertClock
                    submit(TurnControl.Compact(id, head.revertClock, resume))
                },
            ) { obs ->
                val commandId = checkNotNull(issuedCommandId) { "Compact command ID was not captured before observation." }
                val targetClock = checkNotNull(targetRevertClock) { "Compact target revert clock was not captured before observation." }
                val query = CompactResultQuery(commandId, targetClock)
                var settled: CompactResult? = null
                while (settled == null) {
                    val currentHead = observations.head.value
                    val leftQueueNow = obs.leftQueue && !queriedAfterLeftQueue
                    val headChangedNow = currentHead != lastQueriedHead && currentHead != obs.before
                    val wait = when {
                        leftQueueNow -> {
                            queriedAfterLeftQueue = true
                            lastQueriedHead = currentHead
                            pollDelay = CompactResultInitialPollDelay
                            Duration.ZERO
                        }
                        headChangedNow -> {
                            lastQueriedHead = currentHead
                            pollDelay = CompactResultInitialPollDelay
                            Duration.ZERO
                        }
                        else -> -nextPollAt.elapsedNow()
                    }
                    if (wait.isPositive()) {
                        delay(wait)
                    }
                    currentCoroutineContext().ensureActive()
                    val currentDelay = pollDelay
                    nextPollAt = clock.markNow() + currentDelay
                    val result = try {
                        queryCompactResult(query)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        if (!failure.isRetryableCompactQuery()) throw failure
                        val retryDelay = if (failure.isBusyCompactQuery()) {
                            maxOf(currentDelay, CompactResultBusyMinPollDelay)
                        } else {
                            currentDelay
                        }
                        nextPollAt = clock.markNow() + retryDelay
                        pollDelay = (retryDelay * 2).coerceAtMost(CompactResultMaxPollDelay)
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    settled = result.toSettledCompactResultOrNull(query)
                    if (settled == null) {
                        nextPollAt = clock.markNow() + currentDelay
                        pollDelay = (currentDelay * 2).coerceAtMost(CompactResultMaxPollDelay)
                    }
                }
                AgentCommandSettlement.Settled(settled)
            }
        }

    private suspend fun <T> run(
        ignoreBusy: Boolean,
        operationBlock: suspend () -> T,
    ): T? {
        currentCoroutineContext().ensureActive()
        if (!busy.compareAndSet(expect = false, update = true)) {
            check(ignoreBusy) { "Wait for the current timeline command before reverting history." }
            return null
        }
        // An admission failure belongs to this caller, not to the Agent's other children.
        val operation = owner.async {
            try {
                Result.success(operationBlock())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        operation.invokeOnCompletion { busy.value = false }
        return operation.await().getOrThrow()
    }
}

private fun CompactResult.toSettledCompactResultOrNull(query: CompactResultQuery): CompactResult? {
    if (commandId != query.commandId) {
        throw BusinessCallException(
            BusinessCallFailure.Unconfirmed,
            CompactResultRouteId,
            "Returned a different command ID",
        )
    }
    if (query.targetRevertClock != null && targetRevertClock != null && targetRevertClock != query.targetRevertClock) {
        throw BusinessCallException(
            BusinessCallFailure.Unconfirmed,
            CompactResultRouteId,
            "Returned a different target revert clock",
        )
    }
    return when (status) {
        CompactResultStatus.Queued,
        CompactResultStatus.Unknown,
        -> null
        CompactResultStatus.Compacted -> {
            val index = checkpointIndex
            if (index == null || index <= 0L) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    CompactResultRouteId,
                    "Compacted result is missing a valid checkpointIndex.",
                )
            }
            this
        }
        CompactResultStatus.Unchanged -> {
            if (reason.isNullOrBlank()) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    CompactResultRouteId,
                    "Unchanged result is missing a reason.",
                )
            }
            this
        }
        CompactResultStatus.Superseded,
        CompactResultStatus.Rejected,
        -> this
    }
}

private fun Throwable.isRetryableCompactQuery(): Boolean {
    val call = this as? BusinessCallException ?: return false
    return when (val failure = call.failure) {
        BusinessCallFailure.Transient -> true
        is BusinessCallFailure.Reported -> when (failure.error.code) {
            BusinessErrorCode.BUSY,
            BusinessErrorCode.UNAVAILABLE,
            BusinessErrorCode.DEADLINE_EXCEEDED,
            -> true
            else -> false
        }
        BusinessCallFailure.NotSent,
        BusinessCallFailure.Unconfirmed,
        -> false
    }
}

private fun Throwable.isBusyCompactQuery(): Boolean =
    ((this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error?.code == BusinessErrorCode.BUSY
