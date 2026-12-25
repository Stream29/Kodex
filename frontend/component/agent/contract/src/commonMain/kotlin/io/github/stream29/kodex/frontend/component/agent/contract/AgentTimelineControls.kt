package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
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
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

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
                    } catch (_: CacheNonceMismatch) {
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
): AgentTimelineControls = ObservedTimelineControls(owner, observations, publishedCore, submit)

private class ObservedTimelineControls(
    private val owner: CoroutineScope,
    private val observations: AgentTurnObservations,
    private val publishedCore: StateFlow<AgentSnapshotResult?>,
    private val submit: suspend (TurnControl) -> TurnControlAccepted,
) : AgentTimelineControls {
    private val busy = MutableStateFlow(false)
    override val inProgress: StateFlow<Boolean> = busy.asStateFlow()

    override suspend fun revert(untilExclusive: Long, expectedEpoch: RevertClock, resume: Boolean) {
        run(ignoreBusy = false) {
            observeAgentCommand(
                observations = observations,
                publishedCore = publishedCore,
                admit = { id, head ->
                    if (head.revertClock != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, head.revertClock)
                    require(untilExclusive > 1L && untilExclusive - 1 <= head.headIndex) {
                        "Invalid history boundary: $untilExclusive."
                    }
                    submit(TurnControl.Revert(id, expectedEpoch, untilExclusive, resume))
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

    override suspend fun compact(resume: Boolean): Unit =
        run(ignoreBusy = true) {
            observeAgentCommand(
                observations = observations,
                publishedCore = publishedCore,
                admit = { id, head ->
                    submit(TurnControl.Compact(id, head.revertClock, resume))
                },
            ) { obs ->
                val snapshot = obs.publishedCore
                if (obs.leftQueue &&
                    snapshot != null &&
                    obs.head.revertClock == obs.before.revertClock &&
                    snapshot.head.revertClock == obs.before.revertClock &&
                    snapshot.head.headIndex > obs.before.headIndex &&
                    snapshot.core.lastCompactionIndex?.let { it > obs.before.headIndex } == true
                ) {
                    AgentCommandSettlement.Settled(Unit)
                } else {
                    AgentCommandSettlement.Pending
                }
            }
        }

    private suspend fun run(
        ignoreBusy: Boolean,
        operationBlock: suspend () -> Unit,
    ) {
        currentCoroutineContext().ensureActive()
        if (!busy.compareAndSet(expect = false, update = true)) {
            check(ignoreBusy) { "Wait for the current timeline command before reverting history." }
            return
        }
        // An admission failure belongs to this caller, not to the Agent's other children.
        val operation = owner.async {
            try {
                operationBlock()
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        operation.invokeOnCompletion { busy.value = false }
        operation.await().getOrThrow()
    }
}
