package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public actual fun createAgentTimelineControls(
    owner: CoroutineScope,
    observations: AgentTurnObservations,
    storage: KodexAgentStorage,
    submit: suspend (TurnControl) -> TurnControlAccepted,
): AgentTimelineControls = ObservedTimelineControls(owner, observations, storage, submit)

private class ObservedTimelineControls(
    private val owner: CoroutineScope,
    private val observations: AgentTurnObservations,
    private val storage: KodexAgentStorage,
    private val submit: suspend (TurnControl) -> TurnControlAccepted,
) : AgentTimelineControls {
    private val settlement = Mutex()
    private val mutableFeedback = MutableStateFlow<AgentTimelineControlFeedback?>(null)
    override val feedback: StateFlow<AgentTimelineControlFeedback?> = mutableFeedback.asStateFlow()

    override suspend fun revert(untilExclusive: Int, expectedEpoch: RevertClock) {
        val (commandId, outcome) = run(AgentTimelineControlKind.Revert) { id, head ->
            if (head.revertClock != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, head.revertClock)
            require(untilExclusive > 0 && untilExclusive.toLong() <= head.headIndex.toLong() + 1) {
                "Invalid history boundary: $untilExclusive."
            }
            TurnControl.Revert(id, expectedEpoch, untilExclusive)
        }
        when (outcome) {
            is AgentTimelineControlOutcome.Applied -> Unit
            is AgentTimelineControlOutcome.Rejected -> throw AgentTimelineControlRejected(outcome.error)
            AgentTimelineControlOutcome.Unknown -> throw AgentTimelineControlOutcomeUnknown(commandId)
        }
    }

    override suspend fun clearPending(): AgentTimelineControlOutcome =
        run(AgentTimelineControlKind.ClearPending) { id, head -> TurnControl.ClearPending(id, head.revertClock) }.second

    override suspend fun compact(): AgentTimelineControlOutcome =
        run(AgentTimelineControlKind.Compact) { id, head -> TurnControl.Compact(id, head.revertClock) }.second

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun run(
        kind: AgentTimelineControlKind,
        createCommand: (String, TimelineHead) -> TurnControl,
    ): Pair<String, AgentTimelineControlOutcome> {
        currentCoroutineContext().ensureActive()
        // An admission failure belongs to this caller, not to the Agent's other children.
        val result = CompletableDeferred<Pair<String, AgentTimelineControlOutcome>>()
        val operation = owner.launch {
            if (!settlement.tryLock()) {
                result.completeExceptionally(IllegalStateException("A timeline command is already pending."))
                return@launch
            }
            val settled = try {
                mutableFeedback.value = null
                val before = observations.head.value
                val command = createCommand(Uuid.random().toString(), before)
                val outcome = observe(command, before, kind)
                mutableFeedback.value = AgentTimelineControlFeedback.Settled(kind, command.commandId, outcome)
                Result.success(command.commandId to outcome)
            } catch (failure: Exception) {
                Result.failure(failure)
            } finally {
                settlement.unlock()
            }
            result.completeWith(settled)
        }
        operation.invokeOnCompletion { cause -> if (cause != null) result.completeExceptionally(cause) }
        return result.await()
    }

    private suspend fun observe(
        command: TurnControl,
        before: TimelineHead,
        kind: AgentTimelineControlKind,
    ): AgentTimelineControlOutcome = supervisorScope {
        val rejection = CompletableDeferred<TurnError>()
        val errors = launch(start = CoroutineStart.UNDISPATCHED) {
            observations.turnErrors.collect { if (it.commandId == command.commandId) rejection.complete(it) }
        }
        val queueBefore = observations.controls.value.version
        try {
            val admission = submit(command)
            check(admission.commandId == command.commandId) { "Timeline admission ID did not match the request." }
            mutableFeedback.value = AgentTimelineControlFeedback.Accepted(kind, command.commandId)
            val effect = async { awaitEffect(command, before, queueBefore) }
            try {
                select {
                    rejection.onAwait { AgentTimelineControlOutcome.Rejected(it) }
                    effect.onAwait { it }
                }
            } finally {
                effect.cancel()
            }
        } finally {
            errors.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitEffect(
        command: TurnControl,
        before: TimelineHead,
        queueBefore: Long,
    ): AgentTimelineControlOutcome {
        var seenQueued = false
        return combine(observations.head, observations.controls, observations.turnState) { head, queue, turn ->
            val queued = queue.commands.any { it.commandId == command.commandId }
            seenQueued = seenQueued || queued
            // The state flow may conflate enqueue + claim, which each advance the queue version.
            val removed = !queued && (seenQueued || queue.version < queueBefore || queue.version - queueBefore >= 2)
            val idle = turn == TurnState.NotActive
            if (removed && (command is TurnControl.Revert || idle)) head to idle else null
        }.distinctUntilChanged().transformLatest { snapshot ->
            val (head, idle) = snapshot ?: return@transformLatest
            if (hasEffect(command, before, head)) {
                emit(AgentTimelineControlOutcome.Applied(head))
            } else if (idle) {
                // Queue claim precedes execution. Head and errors can also arrive after the idle
                // snapshot on independent streams. Unknown is deliberately not a failure receipt.
                delay(2.seconds)
                emit(AgentTimelineControlOutcome.Unknown)
            }
        }.first()
    }

    private suspend fun hasEffect(command: TurnControl, before: TimelineHead, head: TimelineHead): Boolean {
        if (command is TurnControl.Revert) {
            return head.revertClock.value > before.revertClock.value &&
                head.revertClock.value - before.revertClock.value == 1L && head.headIndex < command.untilExclusive
        }
        if (head.revertClock != before.revertClock || head.headIndex <= before.headIndex) return false
        val range = before.headIndex + 1..head.headIndex
        return try {
            when (command) {
                is TurnControl.Compact -> storage.countCommitsIn(
                    range, AgentCommitType.CompactionCheckpointTypes, head.revertClock,
                ) > 0
                is TurnControl.ClearPending -> (storage.getLastCommitsIn(
                    range, AgentCommitType.UnstableTypes, limit = 1, expectedRevertClock = head.revertClock,
                ).lastOrNull()?.commit as? UnstableSnapshot)?.events?.isEmpty() == true
                else -> error("Not a timeline command.")
            }
        } catch (_: RevertClockMismatchException) {
            // A newer head superseded this read; it cannot establish an effect in the old epoch.
            false
        }
    }
}
