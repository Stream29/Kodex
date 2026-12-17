package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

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

    override suspend fun revert(untilExclusive: Int, expectedEpoch: RevertClock, resume: Boolean) {
        run(ignoreBusy = false) { id, head ->
            if (head.revertClock != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, head.revertClock)
            require(untilExclusive > 0 && untilExclusive.toLong() <= head.headIndex.toLong() + 1) {
                "Invalid history boundary: $untilExclusive."
            }
            TurnControl.Revert(id, expectedEpoch, untilExclusive, resume)
        }
    }

    override suspend fun clearPending(includeAwaits: Boolean, resume: Boolean): Unit =
        run(ignoreBusy = true) { id, head -> TurnControl.ClearPending(id, head.revertClock, includeAwaits = includeAwaits, resume = resume) }

    override suspend fun compact(resume: Boolean): Unit =
        run(ignoreBusy = true) { id, head -> TurnControl.Compact(id, head.revertClock, resume) }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun run(
        ignoreBusy: Boolean,
        createCommand: (String, TimelineHead) -> TurnControl,
    ) {
        currentCoroutineContext().ensureActive()
        if (!busy.compareAndSet(expect = false, update = true)) {
            check(ignoreBusy) { "Wait for the current timeline command before reverting history." }
            return
        }
        // An admission failure belongs to this caller, not to the Agent's other children.
        val operation = owner.async {
            try {
                val before = observations.head.value
                val command = createCommand(Uuid.random().toString(), before)
                observe(command, before)
                Result.success(Unit)
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        operation.invokeOnCompletion { busy.value = false }
        operation.await().getOrThrow()
    }

    private suspend fun observe(
        command: TurnControl,
        before: TimelineHead,
    ): Unit = supervisorScope {
        val rejection = CompletableDeferred<TurnError>()
        val errors = launch(start = CoroutineStart.UNDISPATCHED) {
            observations.turnErrors.collect { if (it.commandId == command.commandId) rejection.complete(it) }
        }
        val queueBefore = observations.controls.value.version
        try {
            val admission = submit(command)
            check(admission.commandId == command.commandId) { "Timeline admission ID did not match the request." }
            val effect = async { awaitEffect(command, before, queueBefore) }
            try {
                select<Unit> {
                    rejection.onAwait { throw AgentTimelineControlRejected(it) }
                    effect.onAwait {}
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
    ) {
        var seenQueued = false
        combine(observations.head, observations.controls, observations.turnState, publishedCore) { head, queue, turn, snapshot ->
            val queued = queue.commands.any { it.commandId == command.commandId }
            seenQueued = seenQueued || queued
            // The state flow may conflate enqueue and removal, which each advance the queue version.
            val removed = !queued && (seenQueued || queue.version < queueBefore || queue.version - queueBefore >= 2)
            val idle = turn == TurnState.NotActive
            when {
                !removed -> null
                hasEffect(command, before, head, snapshot) -> true
                idle -> false
                else -> null
            }
        }.distinctUntilChanged().transformLatest { applied ->
            if (applied == true) {
                emit(Unit)
            } else if (applied == false) {
                // Head, core and errors can arrive independently after idle. Unrelated updates
                // must not restart the grace period indefinitely.
                delay(2.seconds)
                throw AgentTimelineControlOutcomeUnknown(command.commandId)
            }
        }.first()
    }

    private fun hasEffect(
        command: TurnControl,
        before: TimelineHead,
        head: TimelineHead,
        snapshot: AgentSnapshotResult?,
    ): Boolean {
        if (command is TurnControl.Revert) {
            return head.revertClock.value > before.revertClock.value &&
                head.revertClock.value - before.revertClock.value == 1L
        }
        if (snapshot == null || head.revertClock != before.revertClock ||
            snapshot.head.revertClock != before.revertClock || snapshot.head.headIndex <= before.headIndex
        ) return false
        return when (command) {
            is TurnControl.Compact -> snapshot.core.lastCompactionIndex?.let { it > before.headIndex } == true
            is TurnControl.ClearPending -> snapshot.core.pending.none { command.includeAwaits || it !is PendingAwaitRecord }
            else -> error("Not a timeline command.")
        }
    }
}
