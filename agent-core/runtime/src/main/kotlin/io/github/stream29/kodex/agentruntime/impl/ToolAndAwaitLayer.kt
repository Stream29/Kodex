package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.isCurrentProgressNote
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import kotlinx.coroutines.*
import kotlin.time.*
import kotlin.time.Duration.Companion.milliseconds

/** Narrow live-lease check for L3 cleanup/failure settlement without exposing [TurnStore] mutations. */
internal fun interface LeaseSettlementGuard {
    suspend fun verifyLease(leaseId: TurnLeaseId, turnClock: TurnClock, allowCancelling: Boolean)
}

/** Adapts L3's [TurnLeaseContext] into [LeaseSettlementGuard] (allows `Cancelling` only during Stop settlement). */
internal fun TurnLeaseContext.asLeaseSettlementGuard(): LeaseSettlementGuard =
    LeaseSettlementGuard { leaseId, turnClock, allowCancelling ->
        currentCoroutineContext().ensureActive()
        val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
        if (live?.leaseId != leaseId || live.turnClock != turnClock) throw TurnOwnershipLost(leaseId)
        if (!allowCancelling && live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
    }

/** Narrow per-Agent storage, lease, and publication boundary for [ToolAndAwaitLayer] (no default host). */
internal interface ToolAndAwaitStateAccess {
    val agentId: AgentId
    val storage: MutableKodexAgentStorage
    val leaseId: String
    suspend fun readPosition(): DurablePosition = storage.readDurablePosition()
    suspend fun verifyOwnership()
    suspend fun readControls(): RawControlsSnapshot
    suspend fun publishHead(head: TimelineHead)
    suspend fun publishTurnError(error: TurnError) {}
}

internal fun ControlStateAccess.asToolAndAwaitStateAccess(): ToolAndAwaitStateAccess = object : ToolAndAwaitStateAccess {
    override val agentId: AgentId get() = this@asToolAndAwaitStateAccess.agentId
    override val storage: MutableKodexAgentStorage get() = this@asToolAndAwaitStateAccess.storage
    override val leaseId: String get() = this@asToolAndAwaitStateAccess.leaseId
    override suspend fun readPosition(): DurablePosition = this@asToolAndAwaitStateAccess.readPosition()
    override suspend fun verifyOwnership() = this@asToolAndAwaitStateAccess.verifyOwnership()
    override suspend fun readControls(): RawControlsSnapshot = this@asToolAndAwaitStateAccess.readControls()
    override suspend fun publishHead(head: TimelineHead) = this@asToolAndAwaitStateAccess.publishHead(head)
    override suspend fun publishTurnError(error: TurnError) = this@asToolAndAwaitStateAccess.publishTurnError(error)
}

/**
 * Confirmed same-attempt pre-dispatch `PendingPatch` transition (`NotDispatched -> MayHaveRun(attemptId) -> NotDispatched`)
 * recorded when a single `offlineBeforeDispatch` probe rolls back before a pre-dispatch control yield.
 */
internal data class ConfirmedPatchRollbackTransition(
    val call: PendingPatch,
    val attemptId: String,
    val mayHaveRunBoundary: ExecutionBoundary,
    val rolledBackBoundary: ExecutionBoundary,
) {
    init {
        require(call.dispatchState == PatchDispatchState.NotDispatched) {
            "Confirmed patch rollback must return to NotDispatched."
        }
        require(attemptId.isNotBlank()) { "Confirmed patch rollback attemptId must not be blank." }
        require(mayHaveRunBoundary.status == TurnStatus.Open && rolledBackBoundary.status == TurnStatus.Open) {
            "Confirmed patch rollback boundaries must belong to an open turn."
        }
        require(
            mayHaveRunBoundary.frontier.revertClock == rolledBackBoundary.frontier.revertClock &&
                mayHaveRunBoundary.frontier.turnClock == rolledBackBoundary.frontier.turnClock &&
                rolledBackBoundary.frontier.mainTrackIndex > mayHaveRunBoundary.frontier.mainTrackIndex,
        ) {
            "Confirmed patch rollback must advance the same-turn main-track frontier."
        }
    }
}

/** Outcome of executing one authorized ordinary tool call through [ToolCallDispatcher]. */
internal sealed interface ToolCallExecutionOutcome {
    data object Settled : ToolCallExecutionOutcome
    data class YieldedBeforeDispatch(val patchRollback: ConfirmedPatchRollbackTransition? = null) : ToolCallExecutionOutcome
    data object DispatchRevoked : ToolCallExecutionOutcome
}

/**
 * Narrow per-call tool execution port bound to one Agent's tools, workspace permit, and spawn client.
 * Must commit result + remaining snapshot in one group, preserve Patch `NotDispatched -> MayHaveRun` CAS
 * (rollback only on confirmed same-attempt `offlineBeforeDispatch`), and bind `spawn_terminal` with persisted
 * `startedAt` + 60s prepare deadline before dispatch.
 */
internal interface ToolCallDispatcher {
    suspend fun executeAuthorizedCall(
        position: DurablePosition, call: PendingToolCall, leaseId: String, settlement: TerminalSettlementAccess,
        shouldYieldBeforeDispatch: suspend () -> Boolean,
    ): ToolCallExecutionOutcome
    fun clearBatchState() {}
}

/** Thrown by W when read-only Δ preview finds unproven bound terminals, deferring to T's explicit freeze adjudication. */
internal class TerminalAdjudicationRequiredException(
    val boundary: ExecutionBoundary,
    val unresolved: Map<String, TerminalUnprovenReason>,
) : IllegalStateException("Bound terminal adjudication required before compaction/reconfigure: ${unresolved.keys}")

/** In-memory one-shot execution grant minted only from an empty-U -> fresh same-clock built-in model group. */
internal data class ToolBatchGrant(
    val leaseId: String, val originFrontier: MainTrackFrontier, val modelCommitIndex: Long,
    val originCwd: AgentCwd?, val originRunner: AgentRunnerSettings?,
    val originalPending: List<PendingRecord>, val authorizedOrdinary: List<PendingToolCall>,
    val consumedCount: Int = 0, val expectedFrontier: MainTrackFrontier = originFrontier,
    val expectedPending: PendingBoundary,
)

/**
 * RL33 §2 & §5 ToolAndAwaitLayer (`ControlLayer(Q) -> ToolAndAwaitLayer(T) -> CompactionLayer(W)`).
 * Delegates to direct inner layer [compaction] at most once when `U` is empty (or for Q-selected W controls),
 * never pre-passes Δ to W, never substitutes freezing writes for pure reads, and leaves control ACKs to Q.
 */
internal class ToolAndAwaitLayer(
    private val state: ToolAndAwaitStateAccess,
    private val controlView: ControlView,
    private val waiting: WaitingProjection,
    private val spawnTerminalClient: SpawnTerminalClient,
    private val toolDispatcher: ToolCallDispatcher,
    private val compaction: RuntimeLayer,
    private val clock: Clock,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : RuntimeLayer {
    private var activeGrant: ToolBatchGrant? = null

    private fun clearGrant() {
        if (activeGrant != null) {
            activeGrant = null
            toolDispatcher.clearBatchState()
        }
    }

    internal fun currentGrantOrNull(): ToolBatchGrant? = activeGrant

    /** Exposes T's real freeze + atomic settlement implementation for L3's [LeaseSettlementPort] without cross-layer callbacks. */
    internal fun asLeaseSettlementPort(guard: LeaseSettlementGuard): LeaseSettlementPort = object : LeaseSettlementPort {
        override suspend fun settleCancellation(
            leaseId: TurnLeaseId, turn: TurnState.Active, position: DurablePosition,
            snapshot: RawControlsSnapshot, reason: TurnStopReason, handoff: Boolean,
        ): TurnCancellationSettlementProof {
            require(turn.phase is TurnPhase.Cancelling && turn.leaseId == leaseId) { "settleCancellation requires a verified Cancelling snapshot matching leaseId." }
            val clock = turn.turnClock ?: throw TurnOwnershipLost(leaseId)
            return settleTurnTermination(leaseId, clock, position, snapshot, reason.settlementMessage(), reason.toTurnAbortReason(), turn, handoff, handoff, guard)
        }

        override suspend fun settleTerminalFailure(
            leaseId: TurnLeaseId, position: DurablePosition, snapshot: RawControlsSnapshot, code: String, message: String,
        ): TurnCancellationSettlementProof {
            val clock = position.boundary.frontier.turnClock
            if (clock.value <= 0L) return TurnCancellationSettlementProof.Unproven("Cannot settle terminal failure without an issued turnClock.")
            return settleTurnTermination(leaseId, clock, position, snapshot, message.ifBlank { code }, null, null, false, false, guard)
        }

        override suspend fun settleInterruptedOrdinaryTools(leaseId: TurnLeaseId, position: DurablePosition) {
            clearGrant()
            if (leaseId.value != state.leaseId) throw TurnOwnershipLost(leaseId)
            val clock = position.boundary.frontier.turnClock
            val checkLease: suspend () -> Unit = { guard.verifyLease(leaseId, clock, allowCancelling = false) }
            checkLease()
            settleInterruptedOrdinaryTools(position, reason = null, checkOwnership = checkLease)
        }
    }

    override suspend fun resume() {
        currentCoroutineContext().ensureActive()
        state.verifyOwnership()
        val slice = controlView.activeSlice()
        when (slice?.kind) {
            ControlDelegationKind.SteerAwaitSettle -> handleSteerAwaitSettle(slice)
            ControlDelegationKind.AwaitTimeoutSettle -> handleAwaitTimeoutSettle(slice)
            ControlDelegationKind.RevertPreAdjudicate -> handleRevertPreAdjudicate(slice)
            ControlDelegationKind.CompactOrReconfigure -> handleCompactOrReconfigure(slice)
            ControlDelegationKind.SteerPreMaintenance -> compaction.resume()
            ControlDelegationKind.NormalWork, null -> handleNormalWork(slice)
        }
    }

    /** Matches [ControlExternalPorts.failRejectedWithPending] when Q rejects Steer/Resume with non-empty durable `U`. */
    suspend fun failRejectedControlWithPending(
        owner: ControlEntryRef, position: DurablePosition, rejection: RejectedControl, sourceEventId: String?,
    ): RejectedControlFailureOutcome {
        clearGrant()
        if (position.execution.pending.isEmpty()) throw PositionChanged()
        val cmd = owner.controlOrNull ?: return RejectedControlFailureOutcome(acknowledgeOwner = false)
        val snapshot = state.readControls()
        val frontier = position.boundary.frontier
        val failureReceipt = frontier.turnFailureSourceId()
        val readyNotes = snapshot.entries.withIndex().filter { (_, e) -> e.isCurrentProgressNote(frontier.revertClock) }
            .map { (idx, e) -> ControlEntryRef(snapshot.version, idx, e) }
        val receiptIds = readyNotes.mapNotNullTo(mutableSetOf(failureReceipt)) {
            (it.controlOrNull as? TurnControl.ProgressNote)?.let { n -> "control:${n.commandId}" }
        }
        if (sourceEventId != null) receiptIds += sourceEventId
        val committedIds = state.storage.findCommittedSourceEventIds(receiptIds, frontier.revertClock)
        if (failureReceipt in committedIds || (sourceEventId != null && sourceEventId in committedIds)) {
            publishHeadBestEffort(state.storage.currentHead())
            return RejectedControlFailureOutcome(cmd is TurnControl.Resume || (sourceEventId != null && sourceEventId in committedIds), committedIds)
        }
        val delta = waiting.projectDeltaWithAdjudication(position, WaitingInterruptionMode.StopOrRevert)
        val verified = waiting.verifyDeltaUnchanged(delta)
        val message = rejection.message?.takeIf(String::isNotBlank) ?: rejection.code
        val sourceMap = LinkedHashMap<Int, String>()
        val commits = buildList<AgentCommit> {
            addAll(delta.commits)
            val seen = HashSet<String>()
            for (ref in readyNotes) {
                val note = ref.controlOrNull as? TurnControl.ProgressNote ?: continue
                val id = "control:${note.commandId}"
                if (!seen.add(note.commandId) || id in committedIds) continue
                sourceMap[size] = id; add(IndexEvent.NoSteer.ProgressNote(note.message))
            }
            if (sourceEventId != null) sourceMap[size] = sourceEventId
            add(IndexEvent.NoSteer.FailureNotice(message))
            sourceMap[size] = failureReceipt; add(Completed.Failure(message, abortReason = null))
        }
        commitExecutionWithReconcile(ExecutionWrite(verified.boundary, state.leaseId, commits, sourceMap))
        waiting.disableTerminalNotificationsBestEffort(delta.terminalsToDisableNotify)
        try { state.publishTurnError(TurnError(cmd.commandId, "turn", rejection.code, message)) } catch (e: Exception) { if (e.isTLayerFatalEscape()) throw e }
        return RejectedControlFailureOutcome(acknowledgeOwner = true, ackableNoteSourceIds = committedIds + sourceMap.values)
    }

    private suspend fun handleNormalWork(slice: ControlSlice?) {
        val position = state.readPosition()
        if (position.boundary.status != TurnStatus.Open) { clearGrant(); return }
        when (val phase = position.execution.state) {
            is AgentState.ToolPending -> handleToolPending(position, slice?.projection)
            is AgentState.AwaitPending -> handleAwaitPending(position, phase)
            else -> handleEmptyPendingNormalWork(position)
        }
    }

    private suspend fun handleToolPending(initial: DurablePosition, projection: ControlProjection?) {
        if (projection?.firstValidTrailingCompact != null) {
            clearGrant()
            settleInterruptedOrdinaryTools(initial, reason = "tool execution yielded for trailing manual compaction")
            return
        }
        val grant = activeGrant?.takeIf { it.matches(initial, state.leaseId) }
        if (grant == null) {
            clearGrant()
            settleInterruptedOrdinaryTools(initial, reason = null)
            return
        }
        try { executeGrantedBatch(grant) } catch (failure: Throwable) { clearGrant(); throw failure }
    }

    private suspend fun executeGrantedBatch(initialGrant: ToolBatchGrant) {
        var grant = initialGrant
        val settlement = buildSettlementAccess()
        while (grant.consumedCount < grant.authorizedOrdinary.size) {
            currentCoroutineContext().ensureActive()
            state.verifyOwnership()
            val current = state.readPosition()
            if (!grant.matches(current, state.leaseId)) { clearGrant(); throw PositionChanged() }
            when (classifyToolBatchPreemption()) {
                ToolBatchPreemption.Clear -> Unit
                ToolBatchPreemption.YieldForFrontControl -> { activeGrant = grant; return }
                ToolBatchPreemption.YieldForTrailingCompact -> {
                    clearGrant()
                    settleInterruptedOrdinaryTools(current, reason = "tool execution yielded for trailing manual compaction")
                    return
                }
            }
            val call = grant.authorizedOrdinary[grant.consumedCount]
            val outcome = when {
                call is PendingPatch && call.dispatchState != PatchDispatchState.NotDispatched -> {
                    controlView.withProtectedWrite {
                        state.storage.settlePendingIfAt(
                            current.boundary.frontier.revertClock, current.boundary.frontier.turnClock,
                            call, call.toInterruptedToolEvent(), clock.now(), expectedLeaseId = state.leaseId,
                        )
                    }
                    ToolCallExecutionOutcome.Settled
                }
                call is PendingSpawnTerminal && call.boundTerminalOrNull() != null -> {
                    controlView.withProtectedWrite { recoverBoundPendingSpawnTerminal(settlement, current.boundary, call, spawnTerminalClient, clock) }
                    ToolCallExecutionOutcome.Settled
                }
                else -> toolDispatcher.executeAuthorizedCall(
                    current, call, state.leaseId, settlement,
                    shouldYieldBeforeDispatch = { controlView.isPreempted(ControlPreemptionScope.ToolBatch) },
                )
            }
            when (outcome) {
                is ToolCallExecutionOutcome.YieldedBeforeDispatch -> {
                    val rollback = outcome.patchRollback
                    if (rollback == null) {
                        activeGrant = grant
                        return
                    }
                    val rebound = verifyConfirmedPatchRollbackGrant(grant, current, call, rollback)
                    if (rebound == null) clearGrant() else activeGrant = rebound
                    return
                }
                ToolCallExecutionOutcome.DispatchRevoked -> { clearGrant(); return }
                ToolCallExecutionOutcome.Settled -> {
                    val after = state.readPosition()
                    publishHeadBestEffort(after.boundary.through)
                    val nextConsumed = grant.consumedCount + 1
                    val nextGrant = grant.copy(
                        consumedCount = nextConsumed,
                        expectedFrontier = after.boundary.frontier,
                        expectedPending = after.boundary.pending,
                    )
                    if (nextConsumed >= nextGrant.authorizedOrdinary.size || !nextGrant.matches(after, state.leaseId)) {
                        clearGrant(); return
                    }
                    grant = nextGrant; activeGrant = grant
                }
            }
        }
        clearGrant()
    }

    private suspend fun handleAwaitPending(position: DurablePosition, phase: AgentState.AwaitPending) {
        clearGrant()
        if (!phase.hasImmediateOutcome) return
        val immediateTargets = phase.events.filter { it.hasImmediateOutcome }
        if (immediateTargets.isEmpty()) return
        val settlement = controlView.withProtectedWrite {
            waiting.settleAwaitsBatch(position.boundary, state.leaseId, immediateTargets) { false }
        }
        publishHeadBestEffort(state.storage.currentHead())
        waiting.disableTerminalNotificationsBestEffort(settlement.terminalsToDisableNotify)
    }

    private suspend fun handleEmptyPendingNormalWork(before: DurablePosition) {
        clearGrant()
        require(before.execution.pending.isEmpty())
        try { compaction.resume() } catch (failure: Throwable) { clearGrant(); throw failure }
        currentCoroutineContext().ensureActive()
        state.verifyOwnership()
        activeGrant = verifyFreshModelBatchGrant(before, state.readPosition())
    }

    /** Re-reads the newly committed group to grant one-time local tool execution iff it is a fresh built-in model batch. */
    private suspend fun verifyFreshModelBatchGrant(before: DurablePosition, after: DurablePosition): ToolBatchGrant? {
        if (after.boundary.status != TurnStatus.Open) return null
        if (after.boundary.frontier.revertClock != before.boundary.frontier.revertClock) return null
        if (after.boundary.frontier.turnClock != before.boundary.frontier.turnClock) return null
        if (after.boundary.frontier.mainTrackIndex <= before.boundary.frontier.mainTrackIndex) return null
        if (after.execution.state !is AgentState.ToolPending || after.settings?.runner is AgentRunnerSettings.Acp) return null
        val pending = after.execution.pending
        if (pending.any { it is PendingAcpToolCall }) return null
        val ordinary = pending.ordinaryToolCalls()
        if (ordinary.isEmpty()) return null
        if (ordinary.any { (it is PendingSpawnTerminal && it.boundTerminalOrNull() != null) || (it is PendingPatch && it.dispatchState != PatchDispatchState.NotDispatched) }) return null
        val groupIndex = after.execution.pendingCommit?.commitIndex ?: return null
        if (groupIndex <= before.boundary.frontier.mainTrackIndex || groupIndex != after.boundary.frontier.mainTrackIndex) return null
        val group = recoveryOperation {
            state.storage.getCommitsIn(groupIndex..groupIndex, expectedRevertClock = after.boundary.frontier.revertClock)
        }
        val snapshotRow = group.singleOrNull { it.commit is Snapshot.PendingTools } ?: return null
        if (snapshotRow.position != after.boundary.pending.position || (snapshotRow.commit as Snapshot.PendingTools).items != pending) return null
        if (group.any { !it.commit.isAllowedInBuiltInModelToolGroup() }) return null
        return ToolBatchGrant(
            leaseId = state.leaseId, originFrontier = after.boundary.frontier, modelCommitIndex = groupIndex,
            originCwd = after.settings?.cwd, originRunner = after.settings?.runner,
            originalPending = pending, authorizedOrdinary = ordinary, expectedPending = after.boundary.pending,
        )
    }

    /**
     * Rebinds [grant] across a single confirmed `offlineBeforeDispatch` patch rollback
     * (`NotDispatched -> MayHaveRun(attemptId) -> NotDispatched`) only after verifying both exact
     * main-track commit groups and current durable state belong to this call and lease.
     */
    private suspend fun verifyConfirmedPatchRollbackGrant(
        grant: ToolBatchGrant,
        before: DurablePosition,
        call: PendingToolCall,
        transition: ConfirmedPatchRollbackTransition,
    ): ToolBatchGrant? {
        state.verifyOwnership()
        if (call !is PendingPatch || call.dispatchState != PatchDispatchState.NotDispatched) return null
        if (transition.call != call) return null
        val beforeFrontier = before.boundary.frontier
        val midFrontier = transition.mayHaveRunBoundary.frontier
        val afterFrontier = transition.rolledBackBoundary.frontier
        if (grant.leaseId != state.leaseId ||
            beforeFrontier != grant.expectedFrontier ||
            midFrontier.revertClock != beforeFrontier.revertClock ||
            midFrontier.turnClock != beforeFrontier.turnClock ||
            afterFrontier.revertClock != beforeFrontier.revertClock ||
            afterFrontier.turnClock != beforeFrontier.turnClock ||
            midFrontier.mainTrackIndex <= beforeFrontier.mainTrackIndex ||
            afterFrontier.mainTrackIndex <= midFrontier.mainTrackIndex
        ) return null
        val after = recoveryOperation { state.readPosition() }
        if (after.boundary.status != TurnStatus.Open ||
            after.boundary.frontier != afterFrontier ||
            after.boundary.pending != transition.rolledBackBoundary.pending ||
            after.settings?.cwd != grant.originCwd ||
            after.settings?.runner != grant.originRunner
        ) return null
        val expectedPending = before.execution.pending
        val headIndex = expectedPending.indexOfFirst { it is PendingToolCall && it !is PendingAwaitRecord }
        if (headIndex < 0 || expectedPending[headIndex] != call) return null
        if (after.execution.pending != expectedPending) return null
        val expectedMayHaveRun = expectedPending.toMutableList().apply {
            this[headIndex] = call.copy(dispatchState = PatchDispatchState.MayHaveRun(transition.attemptId))
        }
        val betweenMain = recoveryOperation {
            state.storage.getCommitsIn(
                (beforeFrontier.mainTrackIndex + 1L)..afterFrontier.mainTrackIndex,
                MAIN_TRACK_ROLLBACK_TYPES,
                expectedRevertClock = beforeFrontier.revertClock,
            )
        }
        val byIndex = betweenMain.groupBy { it.commitIndex }
        if (byIndex.keys != setOf(midFrontier.mainTrackIndex, afterFrontier.mainTrackIndex)) return null
        val midCommit = byIndex[midFrontier.mainTrackIndex]?.singleOrNull()?.commit as? Snapshot.PendingTools ?: return null
        val afterCommit = byIndex[afterFrontier.mainTrackIndex]?.singleOrNull()?.commit as? Snapshot.PendingTools ?: return null
        if (midCommit.items != expectedMayHaveRun || afterCommit.items != expectedPending) return null
        if (transition.mayHaveRunBoundary.pending.items != expectedMayHaveRun ||
            transition.rolledBackBoundary.pending.items != expectedPending
        ) return null
        return grant.copy(
            expectedFrontier = after.boundary.frontier,
            expectedPending = after.boundary.pending,
        ).takeIf { it.matches(after, state.leaseId) }
    }

    private suspend fun handleSteerAwaitSettle(slice: ControlSlice) {
        clearGrant()
        val position = state.readPosition()
        if (!sameExecutionSlice(position, slice.position)) return
        val phase = position.execution.state as? AgentState.AwaitPending ?: return
        val valid = slice.owner?.validOrNull ?: return
        val cmd = valid.control as? TurnControl.Steer ?: return
        if (!cmd.matchesRevertClock(position.boundary.frontier.revertClock)) return
        val revocationId = cmd.bodylessRevocationEventIdOrNull()
        val pureListenerId = revocationId ?: cmd.pureListenerEventIdOrNull(state.agentId)
        val liveEvents = filterLiveSteerEvents(cmd, position)
        if (liveEvents.isEmpty()) return
        val deferSteerBody = pureListenerId != null || slice.projection.hasDeferredProgressNote
        val steerSourceId = valid.steerSourceEventIdOrNull()
        val settlement = controlView.withProtectedWrite {
            waiting.settleAwaitsBatch(
                expected = position.boundary, leaseId = state.leaseId, targets = phase.events,
                trailingCommits = if (deferSteerBody) emptyList() else liveEvents,
                trailingSourceEventIds = if (deferSteerBody || steerSourceId == null) emptyMap() else mapOf(0 to steerSourceId),
                inboundOccurred = cmd.occurredEvent, preserveInterruptedTargets = liveEvents.any { it is StableSubagentAskEvent },
                timedOut = { false },
            )
        }
        publishHeadBestEffort(state.storage.currentHead())
        waiting.disableTerminalNotificationsBestEffort(settlement.terminalsToDisableNotify)
    }

    private suspend fun handleAwaitTimeoutSettle(slice: ControlSlice) {
        clearGrant()
        val position = state.readPosition()
        if (!sameExecutionSlice(position, slice.position)) return
        val phase = position.execution.state as? AgentState.AwaitPending ?: return
        val cmd = slice.owner?.controlOrNull as? TurnControl.AwaitTimeout ?: return
        if (cmd.targetRevertClock != position.boundary.frontier.revertClock) return
        val anchor = cmd.anchor as? AwaitTimeoutAnchor.Builtin ?: return
        val targets = phase.events.filter { it.callId == anchor.callId }
        if (targets.isEmpty()) return
        val settlement = controlView.withProtectedWrite { waiting.settleAwaitsBatch(position.boundary, state.leaseId, targets) { true } }
        publishHeadBestEffort(state.storage.currentHead())
        waiting.disableTerminalNotificationsBestEffort(settlement.terminalsToDisableNotify)
    }

    private suspend fun handleRevertPreAdjudicate(slice: ControlSlice) {
        clearGrant()
        val position = state.readPosition()
        if (!sameExecutionSlice(position, slice.position)) return
        val bound = boundTerminalStarts(position.execution.pending)
        if (bound.isEmpty()) return
        val batchDeadline = timeSource.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
        for (record in bound.keys) {
            currentCoroutineContext().ensureActive(); state.verifyOwnership()
            spawnTerminalClient.adjudicateBindingWithFreeze(record, closing = true, batchDeadline = batchDeadline)
        }
    }

    private suspend fun handleCompactOrReconfigure(slice: ControlSlice) {
        val before = state.readPosition()
        if (slice.owner?.controlOrNull is TurnControl.ReconfigureExecution && before.execution.pending.any { it !is PendingAwaitRecord }) {
            throw RejectedControl(SwitchLlmRejection.InvalidState.name, "Ordinary tools are pending.")
        }
        try { compaction.resume() } catch (needAdjudication: TerminalAdjudicationRequiredException) {
            clearGrant(); adjudicateUnprovenBoundTerminals(needAdjudication); return
        }
        val after = try { state.readPosition() } catch (_: PositionChanged) { clearGrant(); return }
        if (after.boundary.frontier != before.boundary.frontier || after.boundary.pending != before.boundary.pending || after.settings != before.settings) clearGrant()
    }

    private suspend fun adjudicateUnprovenBoundTerminals(request: TerminalAdjudicationRequiredException) {
        if (request.unresolved.isEmpty()) return
        val settlement = buildSettlementAccess()
        val batchDeadline = timeSource.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
        for (callId in request.unresolved.keys) {
            currentCoroutineContext().ensureActive(); state.verifyOwnership()
            val current = state.readPosition()
            if (current.boundary.status != TurnStatus.Open || current.boundary.frontier.revertClock != request.boundary.frontier.revertClock) return
            val record = current.execution.pending.filterIsInstance<PendingSpawnTerminal>()
                .firstOrNull { it.callId == callId && it.boundTerminalOrNull() != null } ?: continue
            controlView.withProtectedWrite { recoverBoundPendingSpawnTerminal(settlement, current.boundary, record, spawnTerminalClient, clock, batchDeadline) }
            publishHeadBestEffort(state.storage.currentHead())
        }
    }

    /** Same-clock atomic Stop/failure settlement: freeze first, same-gen dedup, cancellation-only `SuccessWon`, original-tx lost-reply check. */
    private suspend fun settleTurnTermination(
        leaseId: TurnLeaseId, expectedTurnClock: TurnClock, initialPosition: DurablePosition, initialSnapshot: RawControlsSnapshot,
        message: String, abortReason: TurnAbortReason?, cancellationTurn: TurnState.Active?,
        allowStoppedTurn: Boolean, handoff: Boolean, guard: LeaseSettlementGuard,
    ): TurnCancellationSettlementProof {
        clearGrant()
        val isCancellation = abortReason != null && cancellationTurn != null
        val checkLease: suspend () -> Unit = { guard.verifyLease(leaseId, expectedTurnClock, allowCancelling = isCancellation) }
        var currentPos = initialPosition; var currentSnap = initialSnapshot
        repeat(MAX_SETTLEMENT_DRIFT_RETRIES) { attempt ->
            checkLease()
            if (attempt > 0) {
                currentPos = recoveryOperation { state.readPosition() }
                currentSnap = recoveryOperation { state.readControls() }
            }
            val frontier = currentPos.boundary.frontier
            if (frontier.turnClock != expectedTurnClock) throw TurnOwnershipLost(leaseId)
            if (!allowStoppedTurn && currentPos.boundary.status != TurnStatus.Open)
                return TurnCancellationSettlementProof.Unproven("Expected Open turn at clock=${expectedTurnClock.value}, found ${currentPos.boundary.status}.")
            val revertClock = frontier.revertClock
            val failureReceipt = frontier.turnFailureSourceId()
            val readyNotes = currentSnap.entries.mapNotNull { entry ->
                ((entry as? QueuedControlEntry.Valid)?.control as? TurnControl.ProgressNote)?.takeIf { it.targetRevertClock == revertClock }
            }.distinctBy { it.commandId }
            val receiptIds = readyNotes.mapTo(mutableSetOf(failureReceipt)) { "control:${it.commandId}" }
            val committedIds = recoveryOperation { state.storage.findCommittedSourceEventIds(receiptIds, revertClock) }
            if (failureReceipt in committedIds) return verifyAlreadyCommittedFailure(failureReceipt, currentPos.boundary.through, committedIds)
            if (isCancellation && isCancellationSuccessWonAt(cancellationTurn, currentPos)) { checkLease(); return TurnCancellationSettlementProof.SuccessWon }
            if (handoff && currentPos.settings?.runner is AgentRunnerSettings.Acp) {
                recoveryOperation { state.storage.readAcpCursor(currentPos.boundary) }?.let { cursor ->
                    return TurnCancellationSettlementProof.Unproven("Inherited cancellation handoff requires storage-locked ACP cursor K settlement (externalSessionId=${cursor.externalSessionId}).")
                }
            }
            val delta = if (currentPos.execution.pending.isEmpty()) null else try {
                waiting.projectDeltaWithAdjudication(currentPos, WaitingInterruptionMode.StopOrRevert, checkOwnership = checkLease)
            } catch (u: RecoverableTurnInterruptionException) { return TurnCancellationSettlementProof.Unproven(u.message ?: "Pending terminal adjudication unproven.") }
            val sourceMap = LinkedHashMap<Int, String>()
            val commits = buildList<AgentCommit> {
                delta?.let { addAll(it.commits) }
                for (note in readyNotes) {
                    val id = "control:${note.commandId}"
                    if (id in committedIds) continue
                    sourceMap[size] = id; add(IndexEvent.NoSteer.ProgressNote(note.message))
                }
                if (abortReason != null) add(IndexEvent.Steer.TurnAborted(abortReason, message))
                else add(IndexEvent.NoSteer.FailureNotice(message))
                sourceMap[size] = failureReceipt; add(Completed.Failure(message, abortReason))
            }
            checkLease()
            if (delta != null) try { waiting.verifyDeltaUnchanged(delta) } catch (_: PositionChanged) { return@repeat }
            val batch = FailureBatchInput(commits, sourceMap, failureReceipt)
            val writeLeaseId = if (allowStoppedTurn) null else leaseId.value
            val receipt = try {
                state.storage.commitFailureBatchIfAt(revertClock, expectedTurnClock, frontier.mainTrackIndex, batch, clock.now(), writeLeaseId)
                    .also { recoveryProgress() }
            } catch (drift: MainTrackFrontierMismatchException) {
                if (drift.isProviderWriteOwnershipLost()) throw drift; return@repeat
            } catch (_: RevertClockMismatchException) {
                if (isCancellation) return@repeat
                return TurnCancellationSettlementProof.Unproven("Revert clock drifted during terminal failure settlement.")
            } catch (conflict: DuplicateSourceEventException) {
                return TurnCancellationSettlementProof.Unproven("Conflicting source event ${conflict.sourceEventId} during settlement.")
            } catch (failure: Exception) {
                if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
                currentCoroutineContext().ensureActive(); checkLease()
                return reconcileLostFailureBatch(failureReceipt, receiptIds, revertClock, delta?.terminalsToDisableNotify.orEmpty(), failure)
            }
            waiting.disableTerminalNotificationsBestEffort(delta?.terminalsToDisableNotify.orEmpty())
            return when (receipt) {
                is FailureBatchReceipt.Written -> TurnCancellationSettlementProof.Written(receipt.commitIndex, committedIds + receipt.ackableSourceEventIds)
                is FailureBatchReceipt.AlreadyCommitted -> TurnCancellationSettlementProof.AlreadySettled(receipt.commitIndex, committedIds + receipt.ackableSourceEventIds)
            }
        }
        return TurnCancellationSettlementProof.Unproven("Settlement drifted repeatedly at turnClock=${expectedTurnClock.value}.")
    }

    private suspend fun verifyAlreadyCommittedFailure(
        failureReceipt: String, through: TimelineHead, committedIds: Set<String>,
    ): TurnCancellationSettlementProof {
        val row = recoveryOperation { state.storage.findSourceRow(failureReceipt, through) }
        return if (row != null && row.commit is Completed.Failure) TurnCancellationSettlementProof.AlreadySettled(row.commitIndex, committedIds)
        else TurnCancellationSettlementProof.Unproven("Failure receipt $failureReceipt is not verified on a Completed.Failure row.")
    }

    private suspend fun reconcileLostFailureBatch(
        failureReceipt: String, receiptIds: Set<String>, revertClock: RevertClock,
        terminalsToDisableNotify: List<ScriptRunRef>, cause: Exception,
    ): TurnCancellationSettlementProof = try {
        val after = recoveryOperation { state.readPosition() }
        if (after.boundary.frontier.revertClock != revertClock) TurnCancellationSettlementProof.Unproven("Revert clock changed after lost settlement reply: ${cause.message ?: cause::class.simpleName}")
        else {
            val confirmedIds = recoveryOperation { state.storage.findCommittedSourceEventIds(receiptIds, revertClock) }
            if (failureReceipt !in confirmedIds) TurnCancellationSettlementProof.Unproven("Lost settlement reply unconfirmed for $failureReceipt: ${cause.message ?: cause::class.simpleName}")
            else verifyAlreadyCommittedFailure(failureReceipt, after.boundary.through, confirmedIds).also { proof ->
                if (proof is TurnCancellationSettlementProof.AlreadySettled) waiting.disableTerminalNotificationsBestEffort(terminalsToDisableNotify)
            }
        }
    } catch (unproven: RecoverableTurnInterruptionException) {
        TurnCancellationSettlementProof.Unproven(unproven.message ?: "Could not verify lost settlement reply for $failureReceipt.")
    }

    /** Settles only ordinary (`!is PendingAwaitRecord`) records without re-dispatching; preserves active waits. */
    private suspend fun settleInterruptedOrdinaryTools(
        initial: DurablePosition, reason: String?, checkOwnership: suspend () -> Unit = state::verifyOwnership,
    ) {
        val settlement = buildSettlementAccess()
        val batchDeadline = timeSource.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
        for (expectedRecord in initial.execution.pending.filterNot { it is PendingAwaitRecord }) {
            currentCoroutineContext().ensureActive(); checkOwnership()
            val current = state.readPosition()
            if (current.boundary.status != TurnStatus.Open || current.boundary.frontier.revertClock != initial.boundary.frontier.revertClock) return
            val record = current.execution.pending.firstOrNull { it == expectedRecord } ?: continue
            if (record is PendingSpawnTerminal && record.boundTerminalOrNull() != null) {
                controlView.withProtectedWrite { recoverBoundPendingSpawnTerminal(settlement, current.boundary, record, spawnTerminalClient, clock, batchDeadline) }
            } else {
                val failure = record.toInterruptedCommitOrNull(reason)
                controlView.withProtectedWrite {
                    state.storage.settlePendingIfAt(
                        current.boundary.frontier.revertClock, current.boundary.frontier.turnClock,
                        record, failure as? AgentCommit.CompletedTool, clock.now(),
                        trailingCommits = listOfNotNull(failure?.takeUnless { it is AgentCommit.CompletedTool }),
                        expectedLeaseId = state.leaseId,
                    )
                }
            }
            publishHeadBestEffort(state.storage.currentHead())
        }
    }

    private enum class ToolBatchPreemption { Clear, YieldForFrontControl, YieldForTrailingCompact }

    private suspend fun classifyToolBatchPreemption(): ToolBatchPreemption =
        when (val result = controlView.checkPreemption(ControlPreemptionScope.ToolBatch)) {
            ControlPreemptionResult.Clear -> ToolBatchPreemption.Clear
            is ControlPreemptionResult.OwnerInvalidated -> ToolBatchPreemption.YieldForFrontControl
            is ControlPreemptionResult.Preempted -> {
                val by = result.by
                if (by.controlOrNull !is TurnControl.Compact) ToolBatchPreemption.YieldForFrontControl else {
                    val validPrefix = state.readControls().validPrefixBeforeCorrupted()
                    val firstMainIdx = validPrefix.indexOfFirst { it.control !is TurnControl.ProgressNote }
                    if (firstMainIdx >= 0 && by.index > firstMainIdx) ToolBatchPreemption.YieldForTrailingCompact
                    else ToolBatchPreemption.YieldForFrontControl
                }
            }
        }

    private suspend fun filterLiveSteerEvents(cmd: TurnControl.Steer, pos: DurablePosition): List<AgentCommit.Steerable> {
        val dynamic = state.storage as? DynamicEventAgentStorage
        val liveAsks = cmd.events.filter { it !is StableSubagentAskEvent || dynamic?.isPendingSubagentAsk(it) == true }
        val refs = liveAsks.terminalExitCandidateRefs()
        if (refs.isEmpty()) return liveAsks
        val absorbed = state.storage.findAbsorbedTerminalRefs(pos.boundary.frontier.revertClock, pos.boundary.through.headIndex, refs)
        return if (absorbed.isEmpty()) liveAsks else liveAsks.filter { it !is StableScriptRunExitedEvent || it.terminalId?.let { id -> id !in absorbed } ?: true }
    }

    private suspend fun commitExecutionWithReconcile(write: ExecutionWrite): Long {
        try {
            return state.storage.commitExecutionIfAt(write).also { publishHeadBestEffort(TimelineHead(write.expected.frontier.revertClock, it)) }
        } catch (firstFailure: Exception) {
            if (firstFailure.isTLayerFatalEscape() || firstFailure.isTLayerDriftEscape()) throw firstFailure
            currentCoroutineContext().ensureActive()
            state.verifyOwnership()
            return when (val reconciled = state.storage.reconcileExecution(write)) {
                is ExecutionWriteResult.Written -> reconciled.commitIndex.also { publishHeadBestEffort(TimelineHead(write.expected.frontier.revertClock, it)) }
                ExecutionWriteResult.NotWritten, ExecutionWriteResult.Unknown -> throw RecoverableTurnInterruptionException(
                    "Pending failure settlement outcome unconfirmed; retaining control.", firstFailure,
                )
            }
        }
    }

    private fun buildSettlementAccess(): TerminalSettlementAccess = terminalSettlementAccess(
        state.storage, state.leaseId, state::readControls, clock,
        onRecoveredWriteConfirmed = { publishHeadBestEffort(state.storage.currentHead()) },
    )

    private suspend fun publishHeadBestEffort(head: TimelineHead) {
        try { state.publishHead(head) } catch (e: Exception) { if (e.isTLayerFatalEscape()) throw e }
    }
}

private fun List<PendingRecord>.ordinaryToolCalls(): List<PendingToolCall> =
    filterIsInstance<PendingToolCall>().filterNot { it is PendingAwaitRecord }

private fun ToolBatchGrant.matches(position: DurablePosition, currentLeaseId: String): Boolean {
    if (leaseId != currentLeaseId || position.boundary.status != TurnStatus.Open) return false
    if (position.boundary.frontier != expectedFrontier) return false
    if (position.boundary.frontier.revertClock != originFrontier.revertClock || position.boundary.frontier.turnClock != originFrontier.turnClock) return false
    if (position.settings?.cwd != originCwd || position.settings?.runner != originRunner) return false
    if (position.execution.state !is AgentState.ToolPending) return false
    if (position.boundary.pending != expectedPending) return false
    val remaining = position.execution.pending.ordinaryToolCalls()
    if (remaining.size != authorizedOrdinary.size - consumedCount) return false
    return remaining.indices.all { idx -> remaining[idx] == authorizedOrdinary[consumedCount + idx] }
}

private fun sameExecutionSlice(actual: DurablePosition, expected: DurablePosition): Boolean =
    actual.boundary.status == TurnStatus.Open &&
        actual.boundary.frontier == expected.boundary.frontier &&
        actual.boundary.pending == expected.boundary.pending

private fun AgentCommit.isAllowedInBuiltInModelToolGroup(): Boolean = when (this) {
    is Snapshot.PendingTools, is AssistantMessage.Commentary, is StableReasoning,
    is StableWebSearchCall, is StableImageGenerationCall, is StableServerToolSearch,
    is StableGeminiModelSteps, is LlmRequestMeta.Response, is LlmRequestMeta.Usage,
    is StableResponsesObservation, is Continuation.Gemini, is Continuation.Invalid,
    -> true
    else -> false
}

private fun Throwable.isTLayerDriftEscape(): Boolean =
    this is PositionChanged || this is ControlVersionDrift || this is RevertClockMismatchException ||
        this is MainTrackFrontierMismatchException || this is PendingRecordMismatchException

private fun Throwable.isTLayerFatalEscape(): Boolean =
    this is CancellationException || containsStorageHandoff() || this is InvalidTerminalHistory || this is RecoverableTurnInterruptionException ||
        this is TurnInvalidException || this is TurnCancellingException || this is TurnAgentDeletedException ||
        this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || isProviderWriteOwnershipLost()

private const val MAX_SETTLEMENT_DRIFT_RETRIES: Int = 4
private val MAIN_TRACK_ROLLBACK_TYPES: Set<CommitType> = CommitType.entries.toSet() - CommitType.NonMainTrackCommitTypes

private fun TurnStopReason.toTurnAbortReason(): TurnAbortReason = when (this) {
    TurnStopReason.Cancelled -> TurnAbortReason.Cancelled
    is TurnStopReason.Failed -> TurnAbortReason.Failed
}

private fun isCancellationSuccessWonAt(turn: TurnState.Active, pos: DurablePosition): Boolean {
    if (pos.execution.state !is AgentState.Completed.Success) return false
    val wb = turn.workBoundary ?: return false
    val rc = pos.boundary.frontier.revertClock
    val lowerBound = when {
        rc == wb.revertClock -> wb.mainTrackIndex
        wb.revertClock.value < Long.MAX_VALUE && rc.value == wb.revertClock.value + 1L -> wb.revertedHeadIndex
        else -> null
    } ?: return false
    return (pos.execution.stateCommit?.commitIndex ?: return false) > lowerBound
}
