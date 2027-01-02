package io.github.stream29.kodex.frontend.rpc.projection

import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailAcpOptionsTransition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailCommandBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentLanePosition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionMergeResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ColdAgentLiveResolution
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierReclaimContext
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAgentChange
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedScheduleChange
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.InFlightPageRead
import io.github.stream29.kodex.app.sessioncatalog.contract.LocalMutationEpoch
import io.github.stream29.kodex.app.sessioncatalog.contract.MonotonicLatestUpdatedAtResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.PageReadAuthorityDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.PageReadInvalidationReason
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryCoverage
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.RootIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceActiveAgentEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceDurableAggregateReplacements
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeEndResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeStepResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeViolation
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceResourceInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceScheduleRootReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubagentParentReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.advanceWorkspaceHandshake
import io.github.stream29.kodex.app.sessioncatalog.contract.applyBaseline
import io.github.stream29.kodex.app.sessioncatalog.contract.applyLiveBaseline
import io.github.stream29.kodex.app.sessioncatalog.contract.composeAgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.durableTaskBucket
import io.github.stream29.kodex.app.sessioncatalog.contract.evaluateAgentDetailSettlementBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.isBlockedByDeletionBarriers
import io.github.stream29.kodex.app.sessioncatalog.contract.matchesIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.matchesRootTree
import io.github.stream29.kodex.app.sessioncatalog.contract.mergeCommittedTurnClock
import io.github.stream29.kodex.app.sessioncatalog.contract.mergeDurable
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.app.sessioncatalog.contract.reclaimDeletionBarriers
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.resolveColdAgentLiveTurn
import io.github.stream29.kodex.app.sessioncatalog.contract.toRootIndexFactsOrNull
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyWorkspaceStreamEnd
import kotlin.time.Instant

/**
 * Pure deterministic atomic reducer for [WorkspaceProjectionState] (§6.1–§6.4).
 *
 * Performs zero I/O and holds zero mutable state. Every G168 commit obeys the §6.2 seven-step
 * atomic commit sequence:
 * 1. Validate identity, owner, authorization binding, versions, and continuity (fail-closed, zero partial commit).
 * 2. Apply deletion barriers and §6.4 three-condition reclamation (never by TTL).
 * 3. Merge D/L (`LiveBaselineMode.Merge`/`Replace`), Schedules, durable aggregate replacements,
 *    and the §5.2 monotonic `max(updatedAt)` hot path without fabricating unknown counts.
 * 4. Update `activeSet`, `queryCoverage`, and `inFlightPageReads` via [WorkspaceCoverageBuffer] and
 *    enforce the 2048 catalog agent budget.
 * 5. Reconcile synchronous derived readiness.
 * 6. GC unreachable cold entities strictly per `Tabs ∪ QueryCoverage ∪ Schedules.rootAgentId ∪ parent/root ∪ ActiveSet`.
 * 7. Advance `confirmedCursor` ONLY after Steps 1–6 commit completely.
 */
internal object WorkspaceProjectionReducer {

    fun reduce(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction,
    ): WorkspaceReduceOutcome = when (action) {
        is WorkspaceProjectionAction.BindOwner -> reduceBindOwner(state, action)
        is WorkspaceProjectionAction.ConnectionPhaseChanged -> WorkspaceReduceOutcome(
            state = state.copy(connection = state.connection.copy(phase = action.phase)),
        )
        is WorkspaceProjectionAction.StreamAttemptStarted -> reduceStreamAttemptStarted(state, action)
        is WorkspaceProjectionAction.IncomingWorkspaceFrame -> reduceIncomingWorkspaceFrame(state, action.frame)
        is WorkspaceProjectionAction.WorkspaceStreamEnded -> reduceWorkspaceStreamEnded(state, action)
        is WorkspaceProjectionAction.RequestResync -> reduceRequestResync(state, action.reason, action.detail)
        is WorkspaceProjectionAction.ConfirmLocalDeletion -> reduceConfirmLocalDeletion(state, action)
        WorkspaceProjectionAction.ReclaimDeletionBarriers -> reduceReclaimDeletionBarriers(state)
        is WorkspaceProjectionAction.RegisterInFlightPageRead -> reduceRegisterInFlightPageRead(state, action)
        is WorkspaceProjectionAction.ApplyPageReadReply -> reduceApplyPageReadReply(state, action.reply)
        is WorkspaceProjectionAction.CancelInFlightPageRead -> reduceCancelInFlightPageRead(state, action)
        is WorkspaceProjectionAction.AdvanceQuerySegment -> reduceAdvanceQuerySegment(state, action)
        is WorkspaceProjectionAction.UpdatePartitionRetention -> reduceUpdatePartitionRetention(state, action)
        is WorkspaceProjectionAction.ReleaseQueryPartition -> reduceReleaseQueryPartition(state, action)
        is WorkspaceProjectionAction.EnforceCatalogBudget -> applyBudgetAndGc(state, action.maxCatalogAgents)
        is WorkspaceProjectionAction.HydrateDurableAggregates -> reduceHydrateDurableAggregates(state, action)
        is WorkspaceProjectionAction.OpenTab -> reduceOpenTab(state, action)
        is WorkspaceProjectionAction.SelectActiveTab -> reduceSelectActiveTab(state, action.tabId)
        is WorkspaceProjectionAction.CloseTab -> reduceCloseTab(state, action.tabId)
        is WorkspaceProjectionAction.ApplyTabBatchOutcome -> reduceApplyTabBatchOutcome(state, action.outcome)
        is WorkspaceProjectionAction.BeginDetailObservationRound -> reduceBeginDetailObservationRound(state, action)
        is WorkspaceProjectionAction.IncomingDetailWireInput -> reduceIncomingDetailWireInput(state, action)
        is WorkspaceProjectionAction.RegisterDetailCommandBarrier -> reduceRegisterDetailCommandBarrier(state, action)
        is WorkspaceProjectionAction.ResolveDetailCommandBarrier -> reduceResolveDetailCommandBarrier(state, action)
        is WorkspaceProjectionAction.MarkDetailAcpOptionsRefreshed -> reduceMarkDetailAcpOptionsRefreshed(state, action.agentId)
        is WorkspaceProjectionAction.BindNonPersonalTarget -> reduceBindNonPersonalTarget(state, action.binding)
        is WorkspaceProjectionAction.IncomingNonPersonalWireInput -> reduceIncomingNonPersonalWireInput(state, action)
        is WorkspaceProjectionAction.NonPersonalStreamStopped -> reduceNonPersonalStreamStopped(state, action)
        is WorkspaceProjectionAction.ApplyManagerSubagentsSnapshot -> reduceApplyManagerSubagentsSnapshot(state, action)
        is WorkspaceProjectionAction.ReleaseNonPersonalTarget -> reduceReleaseNonPersonalTarget(state, action.agentId)
        is WorkspaceProjectionAction.ApplyEnvironmentsBaseline -> WorkspaceReduceOutcome(
            state = state.copy(
                environments = WorkspaceEnvironmentState(
                    hasBaseline = true,
                    descriptors = action.descriptors.associateBy { it.environmentId },
                ),
            ),
        )
        WorkspaceProjectionAction.ClearEnvironmentsBaseline -> WorkspaceReduceOutcome(
            state = state.copy(environments = state.environments.copy(hasBaseline = false)),
        )
        is WorkspaceProjectionAction.ApplyAcpResourcesSnapshot -> reduceApplyAcpResourcesSnapshot(state, action)
        is WorkspaceProjectionAction.MarkAcpResourcesRefreshRequired -> reduceMarkAcpResourcesRefreshRequired(state, action)
    }

    // -------------------------------------------------------------------------
    // 1. Owner binding & G168 connection lifecycle
    // -------------------------------------------------------------------------

    private fun reduceBindOwner(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.BindOwner,
    ): WorkspaceReduceOutcome {
        if (state.owner == action.owner) return WorkspaceReduceOutcome(state = state)
        val revoked = state.inFlightPageReads.keys.associateWith { PageReadInvalidationReason.BindingOrKeyChanged }
        val evicted = state.agents.keys.toSet()
        return WorkspaceReduceOutcome(
            state = WorkspaceProjectionState(
                owner = action.owner,
                connection = WorkspaceConnectionState(
                    phase = WorkspaceConnectionPhase.Closed,
                    bindingToken = nextMonotonicToken(state.connection.bindingToken),
                ),
            ),
            evictedAgentIds = evicted,
            revokedInFlightReads = revoked,
        )
    }

    private fun reduceStreamAttemptStarted(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.StreamAttemptStarted,
    ): WorkspaceReduceOutcome {
        val owner = state.owner ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.JournalCorruption,
            detail = "Cannot start G168 stream attempt without bound ProjectionOwner.",
            includeFrameVerdict = false,
        )
        val handshake = when (val mode = action.mode) {
            WorkspaceSubscribeMode.Fresh -> WorkspaceFrameHandshakeState.forFreshSubscribe(
                owner = owner,
                maxActiveEntries = action.maxActiveEntries,
            )
            is WorkspaceSubscribeMode.Resume -> WorkspaceFrameHandshakeState.forResumeSubscribe(
                owner = owner,
                requestCursor = mode.requestCursor,
                lastConfirmedWatermark = state.connection.confirmedCursor?.let { state.connection.confirmedWatermark },
                maxActiveEntries = action.maxActiveEntries,
            )
            is WorkspaceSubscribeMode.InitialBaseline -> WorkspaceFrameHandshakeState.forInitialBaseline(
                owner = owner,
                expectPrecedingResync = mode.expectPrecedingResync,
                maxActiveEntries = action.maxActiveEntries,
            )
        }
        return WorkspaceReduceOutcome(
            state = state.copy(
                connection = state.connection.copy(
                    phase = WorkspaceConnectionPhase.Connecting,
                    handshake = handshake,
                    stagedSnapshot = null,
                    terminalStop = null,
                ),
            ),
        )
    }

    private fun reduceWorkspaceStreamEnded(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.WorkspaceStreamEnded,
    ): WorkspaceReduceOutcome {
        val endResult = state.connection.handshake?.let { verifyWorkspaceStreamEnd(it) }
        val nextConnection = state.connection.copy(
            phase = if (action.terminalStop != null) WorkspaceConnectionPhase.Closed else WorkspaceConnectionPhase.Reconnecting,
            stagedSnapshot = null,
            replayContinuous = false,
            terminalStop = action.terminalStop ?: state.connection.terminalStop,
        )
        return when (endResult) {
            is WorkspaceFrameHandshakeEndResult.Rejected -> WorkspaceReduceOutcome(
                state = state.copy(connection = nextConnection),
                requiresResync = true,
                resyncReason = mapHandshakeViolationToResyncReason(endResult.violation),
                resyncDetail = "G168 stream EOF rejected: ${endResult.violation}",
            )
            WorkspaceFrameHandshakeEndResult.Valid, null -> WorkspaceReduceOutcome(
                state = state.copy(connection = nextConnection),
            )
        }
    }

    private fun reduceRequestResync(
        state: WorkspaceProjectionState,
        reason: ProjectionResyncReason,
        detail: String?,
    ): WorkspaceReduceOutcome {
        val revoked = state.inFlightPageReads.keys.associateWith { PageReadInvalidationReason.ObservationContinuityLost }
        return WorkspaceReduceOutcome(
            state = state.copy(
                durableAggregates = state.durableAggregates.copy(aligned = false),
                queryCoverage = clearInFlightReadMarkers(state.queryCoverage),
                inFlightPageReads = emptyMap(),
                connection = state.connection.copy(
                    phase = WorkspaceConnectionPhase.Syncing,
                    stagedSnapshot = null,
                    replayContinuous = false,
                    oldBindingsRevokedAndBaselineReplaced = false,
                    bindingToken = nextMonotonicToken(state.connection.bindingToken),
                    lastResyncReason = reason,
                ),
            ),
            requiresResync = true,
            resyncReason = reason,
            resyncDetail = detail,
            revokedInFlightReads = revoked,
        )
    }

    // -------------------------------------------------------------------------
    // 2. G168 IncomingWorkspaceFrame — §6.2 Seven-Step Atomic Commit
    // -------------------------------------------------------------------------

    private fun reduceIncomingWorkspaceFrame(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame,
    ): WorkspaceReduceOutcome {
        // Step 1: Validate owner, handshake phase, cursor & watermark continuity (fail-closed, zero partial commit).
        val owner = state.owner ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.JournalCorruption,
            detail = "WorkspaceFrame arrived before ProjectionOwner was bound.",
        )
        if (frame.owner != owner) {
            return rejectFrame(
                state = state,
                reason = ProjectionResyncReason.JournalCorruption,
                detail = "WorkspaceFrame owner mismatch: expected $owner, actual ${frame.owner}.",
            )
        }
        val handshake = state.connection.handshake ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.ReplayUnavailable,
            detail = "WorkspaceFrame arrived without an active G168 handshake state.",
        )
        val nextHandshake = when (val step = advanceWorkspaceHandshake(handshake, frame)) {
            is WorkspaceFrameHandshakeStepResult.Accepted -> step.nextState
            is WorkspaceFrameHandshakeStepResult.Rejected -> return rejectFrame(
                state = state,
                reason = mapHandshakeViolationToResyncReason(step.violation),
                detail = "G168 handshake/continuity violation: ${step.violation}",
            )
        }

        return when (frame) {
            is WorkspaceFrame.Resync -> reduceResyncFrame(state, frame, nextHandshake)
            is WorkspaceFrame.SnapshotBegin -> reduceSnapshotBeginFrame(state, frame, nextHandshake)
            is WorkspaceFrame.SnapshotChunk -> reduceSnapshotChunkFrame(state, frame, nextHandshake)
            is WorkspaceFrame.SnapshotEnd -> reduceSnapshotEndFrame(state, frame, nextHandshake)
            is WorkspaceFrame.Ready -> if (frame.resumed) {
                reduceResumeReady(state, frame, nextHandshake)
            } else {
                reduceBaselineReady(state, frame, nextHandshake)
            }
            is WorkspaceFrame.Delta -> reduceDeltaFrame(state, frame, nextHandshake)
        }
    }

    private fun reduceResyncFrame(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.Resync,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome {
        val revoked = state.inFlightPageReads.keys.associateWith { PageReadInvalidationReason.ObservationContinuityLost }
        return WorkspaceReduceOutcome(
            state = state.copy(
                durableAggregates = state.durableAggregates.copy(aligned = false),
                queryCoverage = clearInFlightReadMarkers(state.queryCoverage),
                inFlightPageReads = emptyMap(),
                connection = state.connection.copy(
                    phase = WorkspaceConnectionPhase.Syncing,
                    handshake = nextHandshake,
                    stagedSnapshot = null,
                    replayContinuous = false,
                    oldBindingsRevokedAndBaselineReplaced = false,
                    bindingToken = nextMonotonicToken(state.connection.bindingToken),
                    lastResyncReason = frame.reason,
                ),
            ),
            frameVerdict = FrameApplyVerdict.Accepted,
            resyncReason = frame.reason,
            revokedInFlightReads = revoked,
        )
    }

    private fun reduceSnapshotBeginFrame(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.SnapshotBegin,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome = WorkspaceReduceOutcome(
        state = state.copy(
            connection = state.connection.copy(
                phase = WorkspaceConnectionPhase.Syncing,
                handshake = nextHandshake,
                stagedSnapshot = StagedWorkspaceSnapshot(
                    snapshotId = frame.snapshotId,
                    baseCursor = frame.baseCursor,
                    watermark = frame.watermark,
                    liveBaselineMode = frame.liveBaselineMode,
                    recoveryMarkers = frame.recoveryMarkers,
                ),
            ),
        ),
        frameVerdict = FrameApplyVerdict.Accepted,
    )

    private fun reduceSnapshotChunkFrame(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.SnapshotChunk,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome {
        val staged = state.connection.stagedSnapshot
        if (staged == null || staged.sealed || staged.snapshotId != frame.snapshotId || frame.index != staged.chunkCount) {
            return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "SnapshotChunk mismatch against staged snapshot.")
        }
        val nextEntries = LinkedHashMap<AgentId, WorkspaceActiveAgentEntry>(staged.activeEntries.size + frame.activeEntries.size)
        nextEntries.putAll(staged.activeEntries)
        for (entry in frame.activeEntries) {
            if (entry.identity.owner != state.owner) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "SnapshotChunk entry ${entry.agentId} owner mismatch.")
            }
            if (nextEntries.put(entry.agentId, entry) != null) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Duplicate agentId ${entry.agentId} across SnapshotChunks.")
            }
        }
        return WorkspaceReduceOutcome(
            state = state.copy(
                connection = state.connection.copy(
                    phase = WorkspaceConnectionPhase.Syncing,
                    handshake = nextHandshake,
                    stagedSnapshot = staged.copy(activeEntries = nextEntries, chunkCount = staged.chunkCount + 1),
                ),
            ),
            frameVerdict = FrameApplyVerdict.Accepted,
        )
    }

    private fun reduceSnapshotEndFrame(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.SnapshotEnd,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome {
        val staged = state.connection.stagedSnapshot
        if (staged == null ||
            staged.sealed ||
            staged.snapshotId != frame.snapshotId ||
            staged.baseCursor != frame.baseCursor ||
            staged.watermark != frame.watermark ||
            staged.chunkCount != frame.chunkCount ||
            staged.activeEntries.size != frame.activeEntryCount
        ) {
            return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "SnapshotEnd totals or cursor disagreed with staged snapshot.")
        }
        return WorkspaceReduceOutcome(
            state = state.copy(
                connection = state.connection.copy(
                    phase = WorkspaceConnectionPhase.Syncing,
                    handshake = nextHandshake,
                    stagedSnapshot = staged.copy(sealed = true),
                ),
            ),
            frameVerdict = FrameApplyVerdict.Accepted,
        )
    }

    private fun reduceResumeReady(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.Ready,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome {
        val oldCursor = state.connection.confirmedCursor
        val nextConnection = state.connection.copy(
            phase = WorkspaceConnectionPhase.Live,
            handshake = nextHandshake,
            stagedSnapshot = null,
            confirmedCursor = frame.cursor,
            replayContinuous = true,
            liveDiscoveryConfirmed = !state.connection.recoveryMarkers.liveObservationPaused,
            lastResyncReason = null,
        )
        val barrierResult = evaluateBarrierReclamation(
            barriers = state.deletionBarriers,
            workspaceWatermark = state.connection.confirmedWatermark,
            replayContinuous = true,
            oldBindingsRevokedAndBaselineReplaced = nextConnection.oldBindingsRevokedAndBaselineReplaced,
            agents = state.agents,
            activeSet = state.activeSet,
            schedules = state.schedules,
            queryCoverage = state.queryCoverage,
            detailCoverage = state.detailCoverage,
            tabs = state.tabs,
            inFlightPageReads = state.inFlightPageReads,
        )
        val (gcState, evictedIds) = state.copy(
            deletionBarriers = barrierResult.retainedMap,
            connection = nextConnection,
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(
            state = gcState,
            frameVerdict = FrameApplyVerdict.Accepted,
            confirmedCursorAdvanced = frame.cursor != oldCursor,
            reclaimedBarriers = barrierResult.reclaimedTargets,
            evictedAgentIds = evictedIds,
        )
    }

    private fun reduceBaselineReady(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.Ready,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome {
        val staged = state.connection.stagedSnapshot
        if (staged == null || !staged.sealed || staged.baseCursor != frame.cursor) {
            return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Ready(resumed=false) without matching sealed SnapshotEnd.")
        }
        val owner = state.owner ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Missing owner during baseline commit.")

        val hadPriorSessionOrResync = state.connection.confirmedCursor != null || state.connection.lastResyncReason != null
        val nextBindingToken = if (hadPriorSessionOrResync) nextMonotonicToken(state.connection.bindingToken) else state.connection.bindingToken
        val revokedInFlight = LinkedHashMap<PersonalQueryKey, PageReadInvalidationReason>()
        val nextInFlightReads = if (hadPriorSessionOrResync) {
            for (key in state.inFlightPageReads.keys) revokedInFlight[key] = PageReadInvalidationReason.ObservationContinuityLost
            emptyMap()
        } else {
            state.inFlightPageReads
        }
        var nextQueryCoverage = if (hadPriorSessionOrResync) clearInFlightReadMarkers(state.queryCoverage) else state.queryCoverage

        // Steps 1–3: Atomically validate and merge ActiveSet entries into temporary maps.
        val nextAgents = LinkedHashMap(state.agents)
        val nextActiveSet = LinkedHashSet<AgentId>()
        val nextTabs = LinkedHashMap(state.tabs)
        val activeBarriers = state.deletionBarriers
        val liveMode = staged.liveBaselineMode
        val globalDiscoveryConfirmed = !staged.recoveryMarkers.liveObservationPaused
        val unconfirmedSet = staged.recoveryMarkers.unconfirmedTurnAgentIds.toHashSet()

        for ((agentId, entry) in staged.activeEntries) {
            if (entry.identity.owner != owner) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Baseline entry $agentId owner mismatch.")
            }
            if (isBlockedByDeletionBarriers(activeBarriers.values, entry.identity)) continue
            val merged = mergeBaselineActiveEntry(nextAgents[agentId], entry, liveMode)
                ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Baseline entry $agentId failed D/L version check.")
            nextAgents[agentId] = merged
            if (merged.isActive) nextActiveSet.add(agentId)
        }

        // Reconcile prior agents absent from staged.activeEntries under Replace vs Merge (§3.5, §5.3 step 6).
        for (agentId in nextAgents.keys.toList()) {
            if (agentId in staged.activeEntries) continue
            val existing = nextAgents[agentId] ?: continue
            val agentDiscoveryConfirmed = globalDiscoveryConfirmed && agentId !in unconfirmedSet
            when (liveMode) {
                LiveBaselineMode.Replace -> {
                    val resolved = resolveColdAgentLiveTurn(
                        read = existing.toAgentRead(),
                        activeEntry = null,
                        liveDiscoveryConfirmed = agentDiscoveryConfirmed,
                    )
                    nextAgents[agentId] = applyColdLiveResolution(existing, resolved)
                        ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Cold live resolution failed under Replace for $agentId.")
                }
                LiveBaselineMode.Merge -> {
                    val existingProj = existing.projection
                    if (existingProj != null && existingProj.live is LiveTurnState.Active) {
                        if (agentDiscoveryConfirmed) {
                            val idle = IdentifiedLiveTurnState(existing.identity, LiveTurnState.Idle(existing.committedTurnClock))
                            when (val merged = existingProj.applyLiveBaseline(idle, LiveBaselineMode.Merge)) {
                                is AgentProjectionMergeResult.Accepted -> {
                                    val updated = WorkspaceAgentRecord(
                                        durable = merged.projection.durable,
                                        projection = merged.projection,
                                        committedTurnClock = mergeCommittedTurnClock(existing.committedTurnClock, merged.projection.live.turnClock),
                                    )
                                    nextAgents[agentId] = updated
                                    if (updated.isActive) nextActiveSet.add(agentId)
                                }
                                is AgentProjectionMergeResult.Rejected ->
                                    return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Baseline Merge live exit conflict for $agentId.")
                            }
                        } else {
                            nextActiveSet.add(agentId)
                        }
                    } else if (existingProj == null && agentDiscoveryConfirmed) {
                        val resolved = resolveColdAgentLiveTurn(existing.toAgentRead(), activeEntry = null, liveDiscoveryConfirmed = true)
                        nextAgents[agentId] = applyColdLiveResolution(existing, resolved)
                            ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Cold live resolution failed under Merge for $agentId.")
                    }
                }
            }
        }

        // Step 4: Enforce 2048 catalog budget.
        val protectedIds = computeProtectedCatalogAgentIds(nextTabs, state.schedules, nextActiveSet, nextAgents)
        val budgetResult = WorkspaceCoverageBuffer.enforceWorkspaceCatalogBudget(
            coverages = extractAgentCoverages(nextQueryCoverage),
            protectedAgentIds = protectedIds,
            partitionRetention = extractRetentionMap(nextQueryCoverage),
        )
        nextQueryCoverage = mergeBudgetResultIntoCoverages(nextQueryCoverage, budgetResult)
        revokedInFlight.putAll(budgetResult.revokedInFlightReads)
        val remainingInFlight = nextInFlightReads.filterKeys { it !in budgetResult.revokedInFlightReads }

        // Step 5: Derived readiness & §6.4 three-condition barrier reclamation.
        promoteLoadedPersonalTabs(nextTabs, nextAgents)
        val nextDurableAggregates = if (hadPriorSessionOrResync) {
            WorkspaceDurableAggregatesState(aligned = false)
        } else {
            state.durableAggregates.copy(aligned = state.durableAggregates.aligned && globalDiscoveryConfirmed)
        }
        val oldBindingsRevokedAndReplaced = hadPriorSessionOrResync || state.connection.oldBindingsRevokedAndBaselineReplaced
        val barrierResult = evaluateBarrierReclamation(
            barriers = activeBarriers,
            workspaceWatermark = staged.watermark,
            replayContinuous = true,
            oldBindingsRevokedAndBaselineReplaced = oldBindingsRevokedAndReplaced,
            agents = nextAgents,
            activeSet = nextActiveSet,
            schedules = state.schedules,
            queryCoverage = nextQueryCoverage,
            detailCoverage = state.detailCoverage,
            tabs = nextTabs,
            inFlightPageReads = remainingInFlight,
        )

        // Steps 6 & 7: GC unreachable cold entities and ONLY now confirm cursor & watermark.
        val preGc = state.copy(
            agents = nextAgents,
            activeSet = nextActiveSet,
            durableAggregates = nextDurableAggregates,
            queryCoverage = nextQueryCoverage,
            tabs = nextTabs,
            deletionBarriers = barrierResult.retainedMap,
            inFlightPageReads = remainingInFlight,
            connection = state.connection.copy(
                phase = WorkspaceConnectionPhase.Live,
                handshake = nextHandshake,
                stagedSnapshot = null,
                confirmedCursor = frame.cursor,
                confirmedWatermark = staged.watermark,
                liveBaselineMode = staged.liveBaselineMode,
                recoveryMarkers = staged.recoveryMarkers,
                liveDiscoveryConfirmed = globalDiscoveryConfirmed,
                replayContinuous = true,
                oldBindingsRevokedAndBaselineReplaced = oldBindingsRevokedAndReplaced,
                baselineEpoch = nextMonotonicToken(state.connection.baselineEpoch),
                bindingToken = nextBindingToken,
                lastResyncReason = null,
            ),
        )
        val (finalState, evictedIds) = preGc.gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(
            state = finalState,
            frameVerdict = FrameApplyVerdict.Accepted,
            confirmedCursorAdvanced = true,
            reclaimedBarriers = barrierResult.reclaimedTargets,
            evictedAgentIds = evictedIds,
            revokedInFlightReads = revokedInFlight,
        )
    }

    private fun reduceDeltaFrame(
        state: WorkspaceProjectionState,
        frame: WorkspaceFrame.Delta,
        nextHandshake: WorkspaceFrameHandshakeState,
    ): WorkspaceReduceOutcome {
        val owner = state.owner ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Delta without ProjectionOwner.")

        // Orthogonal pure ACP resource invalidation fast path (§1.6, §2.6).
        if (frame.isPureResourceInvalidation) {
            return WorkspaceReduceOutcome(
                state = state.copy(
                    acpResources = applyResourceInvalidations(state.acpResources, frame.resourceInvalidations),
                    connection = state.connection.copy(
                        phase = WorkspaceConnectionPhase.Live,
                        handshake = nextHandshake,
                        confirmedCursor = frame.cursor,
                    ),
                ),
                frameVerdict = FrameApplyVerdict.Accepted,
                confirmedCursorAdvanced = true,
                acpResourceRefreshRequired = true,
            )
        }

        // Work strictly on local copies; ANY conflict returns unchanged `state` with zero partial commit.
        val nextAgents = LinkedHashMap(state.agents)
        val nextActiveSet = LinkedHashSet(state.activeSet)
        val nextSchedules = LinkedHashMap(state.schedules)
        val nextTabs = LinkedHashMap(state.tabs)
        val nextDetailCoverage = LinkedHashMap(state.detailCoverage)
        val nextBarriers = LinkedHashMap(state.deletionBarriers)
        val nextQueryCoverage = LinkedHashMap(state.queryCoverage)
        val nextInFlightReads = LinkedHashMap(state.inFlightPageReads)
        val revokedInFlight = LinkedHashMap<PersonalQueryKey, PageReadInvalidationReason>()
        val appliedDeferred = LinkedHashSet<PersonalQueryKey>()
        val removedAgentIdsWithPos = LinkedHashMap<AgentId, AgentLanePosition>()
        val removedScheduleIdsWithPos = LinkedHashMap<Long, AgentLanePosition>()

        // Step 2: Apply tree & single-agent removals as deletion barriers and purge references.
        for (treeRemoval in frame.treeRemovals) {
            if (treeRemoval.owner != owner) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "TreeRemoval owner mismatch for ${treeRemoval.rootAgentId}.")
            }
            val target = DeletionBarrierTarget.Tree(treeRemoval.rootAgentId)
            installBarrierInto(nextBarriers, DeletionBarrier(target, state.localMutationEpoch, treeRemoval.lastPosition))
            val memberIds = nextAgents.values
                .filter { it.identity.rootAgentId == treeRemoval.rootAgentId }
                .mapTo(LinkedHashSet()) { it.agentId }
            memberIds.add(treeRemoval.rootAgentId)
            for (memberId in memberIds) {
                nextAgents.remove(memberId)
                nextActiveSet.remove(memberId)
                removedAgentIdsWithPos[memberId] = treeRemoval.lastPosition
            }
            val treeScheduleIds = nextSchedules.values.filter { it.rootAgentId == treeRemoval.rootAgentId }.map { it.scheduleId }
            for (scheduleId in treeScheduleIds) {
                nextSchedules.remove(scheduleId)
                removedScheduleIdsWithPos[scheduleId] = treeRemoval.lastPosition
            }
            markRemovedPersonalTabs(nextTabs, memberIds)
            purgeIdleDetailCoverage(nextDetailCoverage, memberIds)
        }

        for (change in frame.agentChanges) {
            if (change !is FoldedAgentChange.Removed) continue
            if (change.identity.owner != owner) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "AgentRemoved owner mismatch for ${change.identity.agentId}.")
            }
            val target = DeletionBarrierTarget.Agent(change.identity.agentId, change.identity.rootAgentId)
            installBarrierInto(nextBarriers, DeletionBarrier(target, state.localMutationEpoch, change.lastPosition))
            nextAgents.remove(change.identity.agentId)
            nextActiveSet.remove(change.identity.agentId)
            removedAgentIdsWithPos[change.identity.agentId] = change.lastPosition
            if (change.identity.isRoot) {
                val rootScheduleIds = nextSchedules.values.filter { it.rootAgentId == change.identity.agentId }.map { it.scheduleId }
                for (scheduleId in rootScheduleIds) {
                    nextSchedules.remove(scheduleId)
                    removedScheduleIdsWithPos[scheduleId] = change.lastPosition
                }
            }
            val removedSet = setOf(change.identity.agentId)
            markRemovedPersonalTabs(nextTabs, removedSet)
            purgeIdleDetailCoverage(nextDetailCoverage, removedSet)
        }

        // Step 3a: Merge durable AgentUpsert & TurnBindingOnly changes (filtering blocked barriers).
        val upsertedAgentsWithPos = LinkedHashMap<AgentId, Pair<DurableAgentState, AgentLanePosition>>()
        val turnBindingAdvancedIds = LinkedHashSet<AgentId>()
        for (change in frame.agentChanges) {
            when (change) {
                is FoldedAgentChange.Removed -> Unit
                is FoldedAgentChange.Upsert -> {
                    if (change.identity.owner != owner) {
                        return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "AgentUpsert owner mismatch for ${change.identity.agentId}.")
                    }
                    if (isBlockedByDeletionBarriers(nextBarriers.values, change.identity)) continue
                    val merged = mergeDurableIntoRecord(nextAgents[change.identity.agentId], change.durable, change.committedTurnClock)
                        ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Durable conflict on Upsert ${change.identity.agentId}.")
                    nextAgents[change.identity.agentId] = merged
                    upsertedAgentsWithPos[change.identity.agentId] = merged.durable to change.lastPosition
                }
                is FoldedAgentChange.TurnBindingOnly -> {
                    if (change.identity.owner != owner) {
                        return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "TurnBindingOnly owner mismatch for ${change.identity.agentId}.")
                    }
                    if (isBlockedByDeletionBarriers(nextBarriers.values, change.identity)) continue
                    val existing = nextAgents[change.identity.agentId] ?: continue
                    if (existing.identity != change.identity) {
                        return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "TurnBindingOnly identity mismatch for ${change.identity.agentId}.")
                    }
                    val mergedClock = mergeCommittedTurnClock(existing.committedTurnClock, change.committedTurnClock)
                    nextAgents[change.identity.agentId] = existing.copy(committedTurnClock = mergedClock)
                    turnBindingAdvancedIds.add(change.identity.agentId)
                }
            }
        }

        // Step 3b: Merge alignedAgents.
        for (read in frame.alignedAgents) {
            if (read.identity.owner != owner) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "alignedAgent owner mismatch for ${read.identity.agentId}.")
            }
            if (isBlockedByDeletionBarriers(nextBarriers.values, read.identity)) continue
            val merged = mergeDurableIntoRecord(nextAgents[read.identity.agentId], read.durable, read.committedTurnClock)
                ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Durable conflict on alignedAgent ${read.identity.agentId}.")
            nextAgents[read.identity.agentId] = merged
        }

        // Step 3c: Merge liveChanges under frame.liveBaselineMode (Merge vs Replace).
        val nextRecoveryMarkers = state.connection.recoveryMarkers.copy(unconfirmedTurnAgentIds = frame.unconfirmedTurnAgentIds)
        val globalDiscoveryConfirmed = !nextRecoveryMarkers.liveObservationPaused
        val unconfirmedSet = frame.unconfirmedTurnAgentIds.toHashSet()
        val liveChangedIds = frame.liveChanges.mapTo(HashSet(frame.liveChanges.size)) { it.agentId }

        if (frame.liveBaselineMode == LiveBaselineMode.Replace) {
            for (agentId in nextActiveSet.filter { it !in liveChangedIds }) {
                nextActiveSet.remove(agentId)
                val existing = nextAgents[agentId] ?: continue
                val resolved = resolveColdAgentLiveTurn(
                    read = existing.toAgentRead(),
                    activeEntry = null,
                    liveDiscoveryConfirmed = globalDiscoveryConfirmed && agentId !in unconfirmedSet,
                )
                nextAgents[agentId] = applyColdLiveResolution(existing, resolved)
                    ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Cold live resolution failed under Delta Replace for $agentId.")
            }
        }

        for (liveChange in frame.liveChanges) {
            if (liveChange.identity.owner != owner) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "LiveChange owner mismatch for ${liveChange.agentId}.")
            }
            if (isBlockedByDeletionBarriers(nextBarriers.values, liveChange.identity)) continue
            val existing = nextAgents[liveChange.agentId]
            if (existing == null) {
                if (liveChange.state is LiveTurnState.Active) {
                    return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Active LiveChange without durable D for ${liveChange.agentId}.")
                }
                continue
            }
            if (existing.identity != liveChange.identity) {
                return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "LiveChange identity mismatch for ${liveChange.agentId}.")
            }
            val identifiedLive = liveChange.toIdentifiedLiveTurnState()
            val mergeResult = existing.projection?.applyLiveBaseline(identifiedLive, frame.liveBaselineMode)
                ?: composeAgentProjection(existing.durable, identifiedLive)
            when (mergeResult) {
                is AgentProjectionMergeResult.Accepted -> {
                    val updated = WorkspaceAgentRecord(
                        durable = mergeResult.projection.durable,
                        projection = mergeResult.projection,
                        committedTurnClock = mergeCommittedTurnClock(existing.committedTurnClock, mergeResult.projection.live.turnClock),
                    )
                    nextAgents[liveChange.agentId] = updated
                    if (updated.isActive) nextActiveSet.add(liveChange.agentId) else nextActiveSet.remove(liveChange.agentId)
                }
                is AgentProjectionMergeResult.Rejected ->
                    return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Live conflict for ${liveChange.agentId}: ${mergeResult.rejection}")
            }
        }

        // Step 3d: Reconcile unconfirmed turns, TurnBindingOnly clock advances, and new cold upserts without fabricating Idle.
        for (unconfirmedId in unconfirmedSet) {
            if (unconfirmedId in nextActiveSet) continue
            val existing = nextAgents[unconfirmedId] ?: continue
            val live = existing.live
            if (live == null || (live is LiveTurnState.Idle && live.turnClock.value < existing.committedTurnClock.value)) {
                nextAgents[unconfirmedId] = existing.copy(projection = null)
            }
        }
        val coldCandidates = buildSet {
            addAll(upsertedAgentsWithPos.keys)
            addAll(turnBindingAdvancedIds)
        }
        for (agentId in coldCandidates) {
            if (agentId in nextActiveSet || agentId in liveChangedIds) continue
            val existing = nextAgents[agentId] ?: continue
            val live = existing.live
            val needsResolution = live == null || (live is LiveTurnState.Idle && live.turnClock.value < existing.committedTurnClock.value)
            if (!needsResolution) continue
            val resolved = resolveColdAgentLiveTurn(
                read = existing.toAgentRead(),
                activeEntry = null,
                liveDiscoveryConfirmed = globalDiscoveryConfirmed && agentId !in unconfirmedSet,
            )
            nextAgents[agentId] = applyColdLiveResolution(existing, resolved)
                ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Cold live resolution failed for $agentId.")
        }

        // Step 3e: Merge Schedule changes.
        val upsertedSchedulesWithPos = LinkedHashMap<Long, Pair<ScheduleProjection, AgentLanePosition>>()
        for (scheduleChange in frame.scheduleChanges) {
            when (scheduleChange) {
                is FoldedScheduleChange.Removed -> {
                    if (scheduleChange.identity.owner != owner) {
                        return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "ScheduleRemoved owner mismatch.")
                    }
                    nextSchedules.remove(scheduleChange.identity.scheduleId)
                    removedScheduleIdsWithPos[scheduleChange.identity.scheduleId] = scheduleChange.lastPosition
                }
                is FoldedScheduleChange.Upsert -> {
                    if (scheduleChange.identity.owner != owner) {
                        return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "ScheduleUpsert owner mismatch.")
                    }
                    if (nextBarriers.values.any { it.target.matchesRootTree(scheduleChange.identity.rootAgentId) }) continue
                    val incoming = scheduleChange.projection
                    val merged = mergeScheduleProjection(nextSchedules[incoming.scheduleId], incoming)
                        ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Schedule version conflict for ${incoming.scheduleId}.")
                    nextSchedules[incoming.scheduleId] = merged
                    upsertedSchedulesWithPos[incoming.scheduleId] = merged to scheduleChange.lastPosition
                }
            }
        }

        // Step 3f: Apply durable aggregate replacements & §5.2 monotonic max(updatedAt) hot path.
        val aggregateUpdate = applyAggregateReplacementsAndHotPath(
            current = state.durableAggregates,
            replacements = frame.durableAggregateReplacements,
            agentChanges = frame.agentChanges,
            replayContinuous = state.connection.replayContinuous,
        )
        var nextDurableAggregates = aggregateUpdate.aggregates

        if (aggregateUpdate.invalidatedSessionGroupKeys.isNotEmpty()) {
            for ((key, partition) in nextQueryCoverage.entries.toList()) {
                if (partition is WorkspaceQueryPartitionCoverage.SessionGroups) {
                    val affected = aggregateUpdate.invalidatedSessionGroupKeys.any { groupKey ->
                        partition.queryKey.filter.matches(groupKey.lifecycleKind) &&
                            (partition.queryKey.environmentId == null || partition.queryKey.environmentId == groupKey.cwd.environmentId)
                    }
                    if (affected) nextQueryCoverage[key] = partition.withPrefixComplete(false)
                }
            }
        }

        // Step 3g: Orthogonal resource invalidations carried alongside personal delta.
        val nextAcpResources = if (frame.resourceInvalidations.isNotEmpty()) {
            applyResourceInvalidations(state.acpResources, frame.resourceInvalidations)
        } else {
            state.acpResources
        }

        // Step 4a: Update queryCoverage & buffer mutations for active inFlightPageReads.
        applyDeltaMutationsToCoveragesAndBuffers(
            frame = frame,
            removedAgentIdsWithPos = removedAgentIdsWithPos,
            upsertedAgentsWithPos = upsertedAgentsWithPos,
            removedScheduleIdsWithPos = removedScheduleIdsWithPos,
            upsertedSchedulesWithPos = upsertedSchedulesWithPos,
            agents = nextAgents,
            durableAggregates = nextDurableAggregates,
            queryCoverage = nextQueryCoverage,
            inFlightReads = nextInFlightReads,
            revokedInFlight = revokedInFlight,
        )

        // Step 4b: Re-evaluate active inFlightPageReads and staged DeferredPageReplies against frame.newH.
        val deferredAggregates = evaluateInFlightAndDeferredReads(
            owner = owner,
            currentWatermark = frame.newH,
            currentCursor = frame.cursor,
            currentBindingToken = state.connection.bindingToken,
            localMutationEpoch = state.localMutationEpoch,
            liveDiscoveryConfirmed = globalDiscoveryConfirmed,
            unconfirmedAgentIds = unconfirmedSet,
            barriers = nextBarriers,
            agents = nextAgents,
            activeSet = nextActiveSet,
            schedules = nextSchedules,
            durableAggregates = nextDurableAggregates,
            queryCoverage = nextQueryCoverage,
            inFlightReads = nextInFlightReads,
            revokedInFlight = revokedInFlight,
            appliedDeferred = appliedDeferred,
        ) ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.JournalCorruption,
            detail = "Staged deferred page reply violated owner or durable version invariants.",
        )
        nextDurableAggregates = deferredAggregates

        // Step 4c: Enforce 2048 workspace catalog budget.
        val protectedIds = computeProtectedCatalogAgentIds(nextTabs, nextSchedules, nextActiveSet, nextAgents)
        val budgetResult = WorkspaceCoverageBuffer.enforceWorkspaceCatalogBudget(
            coverages = extractAgentCoverages(nextQueryCoverage),
            protectedAgentIds = protectedIds,
            partitionRetention = extractRetentionMap(nextQueryCoverage),
        )
        val budgetedCoverages = mergeBudgetResultIntoCoverages(nextQueryCoverage, budgetResult)
        for ((key, reason) in budgetResult.revokedInFlightReads) {
            revokedInFlight[key] = reason
            nextInFlightReads.remove(key)
        }

        // Step 5: Derived readiness + §6.4 three-condition barrier reclamation.
        promoteLoadedPersonalTabs(nextTabs, nextAgents)
        val barrierResult = evaluateBarrierReclamation(
            barriers = nextBarriers,
            workspaceWatermark = frame.newH,
            replayContinuous = true,
            oldBindingsRevokedAndBaselineReplaced = state.connection.oldBindingsRevokedAndBaselineReplaced,
            agents = nextAgents,
            activeSet = nextActiveSet,
            schedules = nextSchedules,
            queryCoverage = budgetedCoverages,
            detailCoverage = nextDetailCoverage,
            tabs = nextTabs,
            inFlightPageReads = nextInFlightReads,
        )

        // Steps 6 & 7: Reachable-set GC and ONLY now confirm cursor & watermark.
        val preGc = state.copy(
            agents = nextAgents,
            activeSet = nextActiveSet,
            schedules = nextSchedules,
            acpResources = nextAcpResources,
            durableAggregates = nextDurableAggregates,
            queryCoverage = budgetedCoverages,
            detailCoverage = nextDetailCoverage,
            tabs = nextTabs,
            deletionBarriers = barrierResult.retainedMap,
            inFlightPageReads = nextInFlightReads,
            connection = state.connection.copy(
                phase = WorkspaceConnectionPhase.Live,
                handshake = nextHandshake,
                confirmedCursor = frame.cursor,
                confirmedWatermark = frame.newH,
                liveBaselineMode = frame.liveBaselineMode,
                recoveryMarkers = nextRecoveryMarkers,
                liveDiscoveryConfirmed = globalDiscoveryConfirmed,
                replayContinuous = true,
            ),
        )
        val (finalState, evictedIds) = preGc.gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(
            state = finalState,
            frameVerdict = FrameApplyVerdict.Accepted,
            confirmedCursorAdvanced = true,
            reclaimedBarriers = barrierResult.reclaimedTargets,
            evictedAgentIds = evictedIds,
            revokedInFlightReads = revokedInFlight,
            appliedDeferredReplies = appliedDeferred,
            invalidatedSessionGroupKeys = aggregateUpdate.invalidatedSessionGroupKeys,
            invalidatedEnvironmentSessionKeys = aggregateUpdate.invalidatedEnvironmentSessionKeys,
            acpResourceRefreshRequired = frame.resourceInvalidations.isNotEmpty(),
        )
    }

    // -------------------------------------------------------------------------
    // 3. Local deletion barriers & §6.4 reclamation
    // -------------------------------------------------------------------------

    private fun reduceConfirmLocalDeletion(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.ConfirmLocalDeletion,
    ): WorkspaceReduceOutcome {
        val nextEpoch = state.localMutationEpoch.nextOrNull() ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.JournalCorruption,
            detail = "LocalMutationEpoch exhausted Long.MAX_VALUE.",
            includeFrameVerdict = false,
        )
        val nextBarriers = LinkedHashMap(state.deletionBarriers)
        installBarrierInto(nextBarriers, DeletionBarrier(action.target, nextEpoch, action.deletedAt))

        val nextAgents = LinkedHashMap(state.agents)
        val nextActiveSet = LinkedHashSet(state.activeSet)
        val nextSchedules = LinkedHashMap(state.schedules)
        val nextTabs = LinkedHashMap(state.tabs)
        val nextDetailCoverage = LinkedHashMap(state.detailCoverage)
        val nextQueryCoverage = LinkedHashMap(state.queryCoverage)

        val matchedAgentIds = nextAgents.values
            .filter { action.target.matchesIdentity(it.identity) }
            .mapTo(LinkedHashSet()) { it.agentId }
        when (val target = action.target) {
            is DeletionBarrierTarget.Agent -> matchedAgentIds.add(target.agentId)
            is DeletionBarrierTarget.Tree -> matchedAgentIds.add(target.rootAgentId)
        }
        for (id in matchedAgentIds) {
            nextAgents.remove(id)
            nextActiveSet.remove(id)
        }
        val matchedScheduleIds = nextSchedules.values
            .filter { action.target.matchesRootTree(it.rootAgentId) }
            .map { it.scheduleId }
        for (scheduleId in matchedScheduleIds) {
            nextSchedules.remove(scheduleId)
        }

        for ((key, partition) in nextQueryCoverage.entries.toList()) {
            when (partition) {
                is WorkspaceQueryPartitionCoverage.Tasks -> {
                    var cov = partition.coverage
                    for (id in matchedAgentIds) cov = WorkspaceCoverageBuffer.applyEntityMutationToCoverage(cov, id, null, false).coverage
                    nextQueryCoverage[key] = partition.copy(coverage = cov.copy(inFlightRead = null))
                }
                is WorkspaceQueryPartitionCoverage.SessionGroupPage -> {
                    var cov = partition.coverage
                    for (id in matchedAgentIds) cov = WorkspaceCoverageBuffer.applyEntityMutationToCoverage(cov, id, null, false).coverage
                    nextQueryCoverage[key] = partition.copy(coverage = cov.copy(inFlightRead = null))
                }
                is WorkspaceQueryPartitionCoverage.SubagentsHistory -> {
                    if (partition.queryKey.parentAgentId in matchedAgentIds) {
                        nextQueryCoverage.remove(key)
                    } else {
                        var cov = partition.coverage
                        for (id in matchedAgentIds) cov = WorkspaceCoverageBuffer.applyEntityMutationToCoverage(cov, id, null, false).coverage
                        nextQueryCoverage[key] = partition.copy(coverage = cov.copy(inFlightRead = null))
                    }
                }
                is WorkspaceQueryPartitionCoverage.Schedules -> {
                    var cov = partition.coverage
                    for (scheduleId in matchedScheduleIds) cov = WorkspaceCoverageBuffer.applyEntityMutationToCoverage(cov, scheduleId, null, false).coverage
                    nextQueryCoverage[key] = partition.copy(coverage = cov.copy(inFlightRead = null))
                }
                is WorkspaceQueryPartitionCoverage.SessionGroups -> {
                    nextQueryCoverage[key] = partition.copy(coverage = partition.coverage.copy(inFlightRead = null))
                }
            }
        }

        val revokedInFlight = state.inFlightPageReads.keys.associateWith { PageReadInvalidationReason.LocalMutationEpochAdvanced }
        markRemovedPersonalTabs(nextTabs, matchedAgentIds)
        purgeIdleDetailCoverage(nextDetailCoverage, matchedAgentIds)

        val barrierResult = evaluateBarrierReclamation(
            barriers = nextBarriers,
            workspaceWatermark = state.connection.confirmedWatermark,
            replayContinuous = state.connection.replayContinuous,
            oldBindingsRevokedAndBaselineReplaced = state.connection.oldBindingsRevokedAndBaselineReplaced,
            agents = nextAgents,
            activeSet = nextActiveSet,
            schedules = nextSchedules,
            queryCoverage = nextQueryCoverage,
            detailCoverage = nextDetailCoverage,
            tabs = nextTabs,
            inFlightPageReads = emptyMap(),
        )

        val (finalState, evictedIds) = state.copy(
            agents = nextAgents,
            activeSet = nextActiveSet,
            schedules = nextSchedules,
            queryCoverage = nextQueryCoverage,
            detailCoverage = nextDetailCoverage,
            tabs = nextTabs,
            deletionBarriers = barrierResult.retainedMap,
            localMutationEpoch = nextEpoch,
            inFlightPageReads = emptyMap(),
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(
            state = finalState,
            reclaimedBarriers = barrierResult.reclaimedTargets,
            evictedAgentIds = evictedIds,
            revokedInFlightReads = revokedInFlight,
        )
    }

    private fun reduceReclaimDeletionBarriers(state: WorkspaceProjectionState): WorkspaceReduceOutcome {
        if (state.deletionBarriers.isEmpty()) return WorkspaceReduceOutcome(state = state)
        val barrierResult = evaluateBarrierReclamation(
            barriers = state.deletionBarriers,
            workspaceWatermark = state.connection.confirmedWatermark,
            replayContinuous = state.connection.replayContinuous,
            oldBindingsRevokedAndBaselineReplaced = state.connection.oldBindingsRevokedAndBaselineReplaced,
            agents = state.agents,
            activeSet = state.activeSet,
            schedules = state.schedules,
            queryCoverage = state.queryCoverage,
            detailCoverage = state.detailCoverage,
            tabs = state.tabs,
            inFlightPageReads = state.inFlightPageReads,
        )
        return WorkspaceReduceOutcome(
            state = state.copy(deletionBarriers = barrierResult.retainedMap),
            reclaimedBarriers = barrierResult.reclaimedTargets,
        )
    }

    // -------------------------------------------------------------------------
    // 4. Personal pagination, segment advance, budget & aggregate hydration
    // -------------------------------------------------------------------------

    private fun reduceRegisterInFlightPageRead(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.RegisterInFlightPageRead,
    ): WorkspaceReduceOutcome {
        val reg = action.registration
        val nextInFlight = LinkedHashMap(state.inFlightPageReads)
        val nextCoverages = LinkedHashMap(state.queryCoverage)

        val decision = when (reg) {
            is WorkspaceInFlightPageRegistration.Tasks -> {
                val existingPart = nextCoverages[reg.queryKey] as? WorkspaceQueryPartitionCoverage.Tasks
                registerTypedInFlight(state, reg.read, existingPart?.coverage) {
                    nextInFlight[reg.queryKey] = WorkspaceInFlightPageEntry.Tasks(reg.read, maxEntries = reg.maxEntries, pendingRetention = reg.retention)
                    if (existingPart != null) {
                        nextCoverages[reg.queryKey] = existingPart.copy(
                            coverage = existingPart.coverage.copy(inFlightRead = reg.read),
                            retention = reg.retention ?: existingPart.retention,
                        )
                    }
                }
            }
            is WorkspaceInFlightPageRegistration.SessionGroups -> {
                val existingPart = nextCoverages[reg.queryKey] as? WorkspaceQueryPartitionCoverage.SessionGroups
                registerTypedInFlight(state, reg.read, existingPart?.coverage) {
                    nextInFlight[reg.queryKey] = WorkspaceInFlightPageEntry.SessionGroups(reg.read, maxEntries = reg.maxEntries, pendingRetention = reg.retention)
                    if (existingPart != null) {
                        nextCoverages[reg.queryKey] = existingPart.copy(
                            coverage = existingPart.coverage.copy(inFlightRead = reg.read),
                            retention = reg.retention ?: existingPart.retention,
                        )
                    }
                }
            }
            is WorkspaceInFlightPageRegistration.SessionGroupPage -> {
                val existingPart = nextCoverages[reg.queryKey] as? WorkspaceQueryPartitionCoverage.SessionGroupPage
                registerTypedInFlight(state, reg.read, existingPart?.coverage) {
                    nextInFlight[reg.queryKey] = WorkspaceInFlightPageEntry.SessionGroupPage(reg.read, maxEntries = reg.maxEntries, pendingRetention = reg.retention)
                    if (existingPart != null) {
                        nextCoverages[reg.queryKey] = existingPart.copy(
                            coverage = existingPart.coverage.copy(inFlightRead = reg.read),
                            retention = reg.retention ?: existingPart.retention,
                        )
                    }
                }
            }
            is WorkspaceInFlightPageRegistration.SubagentsHistory -> {
                val existingPart = nextCoverages[reg.queryKey] as? WorkspaceQueryPartitionCoverage.SubagentsHistory
                registerTypedInFlight(state, reg.read, existingPart?.coverage) {
                    nextInFlight[reg.queryKey] = WorkspaceInFlightPageEntry.SubagentsHistory(reg.read, maxEntries = reg.maxEntries, pendingRetention = reg.retention)
                    if (existingPart != null) {
                        nextCoverages[reg.queryKey] = existingPart.copy(
                            coverage = existingPart.coverage.copy(inFlightRead = reg.read),
                            retention = reg.retention ?: existingPart.retention,
                        )
                    }
                }
            }
            is WorkspaceInFlightPageRegistration.Schedules -> {
                val existingPart = nextCoverages[reg.queryKey] as? WorkspaceQueryPartitionCoverage.Schedules
                registerTypedInFlight(state, reg.read, existingPart?.coverage) {
                    nextInFlight[reg.queryKey] = WorkspaceInFlightPageEntry.Schedules(reg.read, maxEntries = reg.maxEntries, pendingRetention = reg.retention)
                    if (existingPart != null) {
                        nextCoverages[reg.queryKey] = existingPart.copy(
                            coverage = existingPart.coverage.copy(inFlightRead = reg.read),
                            retention = reg.retention ?: existingPart.retention,
                        )
                    }
                }
            }
        }

        if (decision is PageReadAuthorityDecision.Revoked) {
            return WorkspaceReduceOutcome(state = state, revokedInFlightReads = mapOf(reg.queryKey to decision.reason))
        }
        return WorkspaceReduceOutcome(state = state.copy(queryCoverage = nextCoverages, inFlightPageReads = nextInFlight))
    }

    private fun <ID, K> registerTypedInFlight(
        state: WorkspaceProjectionState,
        read: InFlightPageRead<ID, K>,
        existingCoverage: PersonalQueryCoverage<ID, K>?,
        onAccepted: () -> Unit,
    ): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K> {
        val decision = WorkspaceCoverageBuffer.evaluateInFlightPageAuthority(
            read = read,
            currentWatermark = state.connection.confirmedWatermark,
            currentBindingToken = state.connection.bindingToken,
            deletionBarriers = state.deletionBarriers.values,
            localMutationEpoch = state.localMutationEpoch,
            pageCut = read.registration.minWatermark,
            currentCursor = state.connection.confirmedCursor ?: read.registration.startCursor,
            currentQueryKey = read.queryKey,
            currentSegment = existingCoverage?.segment ?: read.segment,
            currentTailEntry = existingCoverage?.tailEntry,
        )
        if (decision !is PageReadAuthorityDecision.Revoked) onAccepted()
        return decision
    }

    private fun reduceApplyPageReadReply(
        state: WorkspaceProjectionState,
        reply: WorkspacePageReadReply,
    ): WorkspaceReduceOutcome {
        val owner = state.owner ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.JournalCorruption,
            detail = "PageReadReply arrived without bound ProjectionOwner.",
            includeFrameVerdict = false,
        )
        val registered = state.inFlightPageReads[reply.queryKey] ?: return WorkspaceReduceOutcome(
            state = state,
            revokedInFlightReads = mapOf(reply.queryKey to PageReadInvalidationReason.BindingOrKeyChanged),
        )

        val currentCursor = state.connection.confirmedCursor ?: registered.startCursor
        val nextAgents = LinkedHashMap(state.agents)
        val nextSchedules = LinkedHashMap(state.schedules)
        var nextDurableAggregates = state.durableAggregates
        val nextQueryCoverage = LinkedHashMap(state.queryCoverage)
        val nextInFlightReads = LinkedHashMap(state.inFlightPageReads)
        val revokedInFlight = LinkedHashMap<PersonalQueryKey, PageReadInvalidationReason>()
        val unconfirmedSet = state.connection.recoveryMarkers.unconfirmedTurnAgentIds.toHashSet()
        val globalDiscoveryConfirmed = state.connection.liveDiscoveryConfirmed && !state.connection.recoveryMarkers.liveObservationPaused

        when (reply) {
            is WorkspacePageReadReply.Tasks -> {
                val slot = registered as? WorkspaceInFlightPageEntry.Tasks
                if (slot == null || slot.read != reply.read) {
                    return WorkspaceReduceOutcome(state, revokedInFlightReads = mapOf(reply.queryKey to PageReadInvalidationReason.BindingOrKeyChanged))
                }
                val existingPart = nextQueryCoverage[reply.queryKey] as? WorkspaceQueryPartitionCoverage.Tasks
                val status = handleAgentPageReply(
                    state = state,
                    owner = owner,
                    currentCursor = currentCursor,
                    existingCoverage = existingPart?.coverage,
                    read = slot.read,
                    deltaBuffer = slot.deltaBuffer,
                    entries = reply.entries,
                    agentReads = reply.agentReads,
                    nextPageInfo = reply.nextPageInfo,
                    pageCut = reply.pageCut,
                    maxEntries = slot.maxEntries,
                    globalDiscoveryConfirmed = globalDiscoveryConfirmed,
                    unconfirmedSet = unconfirmedSet,
                    agents = nextAgents,
                )
                when (status) {
                    is PageApplyStep.Rejected -> return rejectFrame(state, ProjectionResyncReason.JournalCorruption, status.detail, includeFrameVerdict = false)
                    is PageApplyStep.Revoked -> {
                        nextInFlightReads.remove(reply.queryKey)
                        if (existingPart != null) nextQueryCoverage[reply.queryKey] = clearInFlightReadMarker(existingPart)
                        revokedInFlight[reply.queryKey] = status.reason
                    }
                    is PageApplyStep.Deferred -> {
                        nextInFlightReads[reply.queryKey] = slot.copy(deferredReply = status.deferred, deferredAgentReads = reply.agentReads)
                        return WorkspaceReduceOutcome(state = state.copy(inFlightPageReads = nextInFlightReads))
                    }
                    is PageApplyStep.Applied -> {
                        nextQueryCoverage[reply.queryKey] = WorkspaceQueryPartitionCoverage.Tasks(
                            coverage = status.coverage,
                            retention = slot.pendingRetention ?: existingPart?.retention ?: CatalogPartitionRetention(),
                            prefixComplete = true,
                        )
                        nextInFlightReads.remove(reply.queryKey)
                    }
                }
            }
            is WorkspacePageReadReply.SessionGroupPage -> {
                val slot = registered as? WorkspaceInFlightPageEntry.SessionGroupPage
                if (slot == null || slot.read != reply.read) {
                    return WorkspaceReduceOutcome(state, revokedInFlightReads = mapOf(reply.queryKey to PageReadInvalidationReason.BindingOrKeyChanged))
                }
                val existingPart = nextQueryCoverage[reply.queryKey] as? WorkspaceQueryPartitionCoverage.SessionGroupPage
                val status = handleAgentPageReply(
                    state = state,
                    owner = owner,
                    currentCursor = currentCursor,
                    existingCoverage = existingPart?.coverage,
                    read = slot.read,
                    deltaBuffer = slot.deltaBuffer,
                    entries = reply.entries,
                    agentReads = reply.agentReads,
                    nextPageInfo = reply.nextPageInfo,
                    pageCut = reply.pageCut,
                    maxEntries = slot.maxEntries,
                    globalDiscoveryConfirmed = globalDiscoveryConfirmed,
                    unconfirmedSet = unconfirmedSet,
                    agents = nextAgents,
                )
                when (status) {
                    is PageApplyStep.Rejected -> return rejectFrame(state, ProjectionResyncReason.JournalCorruption, status.detail, includeFrameVerdict = false)
                    is PageApplyStep.Revoked -> {
                        nextInFlightReads.remove(reply.queryKey)
                        if (existingPart != null) nextQueryCoverage[reply.queryKey] = clearInFlightReadMarker(existingPart)
                        revokedInFlight[reply.queryKey] = status.reason
                    }
                    is PageApplyStep.Deferred -> {
                        nextInFlightReads[reply.queryKey] = slot.copy(deferredReply = status.deferred, deferredAgentReads = reply.agentReads)
                        return WorkspaceReduceOutcome(state = state.copy(inFlightPageReads = nextInFlightReads))
                    }
                    is PageApplyStep.Applied -> {
                        nextQueryCoverage[reply.queryKey] = WorkspaceQueryPartitionCoverage.SessionGroupPage(
                            coverage = status.coverage,
                            retention = slot.pendingRetention ?: existingPart?.retention ?: CatalogPartitionRetention(),
                            prefixComplete = true,
                        )
                        nextInFlightReads.remove(reply.queryKey)
                    }
                }
            }
            is WorkspacePageReadReply.SubagentsHistory -> {
                val slot = registered as? WorkspaceInFlightPageEntry.SubagentsHistory
                if (slot == null || slot.read != reply.read) {
                    return WorkspaceReduceOutcome(state, revokedInFlightReads = mapOf(reply.queryKey to PageReadInvalidationReason.BindingOrKeyChanged))
                }
                val existingPart = nextQueryCoverage[reply.queryKey] as? WorkspaceQueryPartitionCoverage.SubagentsHistory
                val status = handleAgentPageReply(
                    state = state,
                    owner = owner,
                    currentCursor = currentCursor,
                    existingCoverage = existingPart?.coverage,
                    read = slot.read,
                    deltaBuffer = slot.deltaBuffer,
                    entries = reply.entries,
                    agentReads = reply.agentReads,
                    nextPageInfo = reply.nextPageInfo,
                    pageCut = reply.pageCut,
                    maxEntries = slot.maxEntries,
                    globalDiscoveryConfirmed = globalDiscoveryConfirmed,
                    unconfirmedSet = unconfirmedSet,
                    agents = nextAgents,
                )
                when (status) {
                    is PageApplyStep.Rejected -> return rejectFrame(state, ProjectionResyncReason.JournalCorruption, status.detail, includeFrameVerdict = false)
                    is PageApplyStep.Revoked -> {
                        nextInFlightReads.remove(reply.queryKey)
                        if (existingPart != null) nextQueryCoverage[reply.queryKey] = clearInFlightReadMarker(existingPart)
                        revokedInFlight[reply.queryKey] = status.reason
                    }
                    is PageApplyStep.Deferred -> {
                        nextInFlightReads[reply.queryKey] = slot.copy(deferredReply = status.deferred, deferredAgentReads = reply.agentReads)
                        return WorkspaceReduceOutcome(state = state.copy(inFlightPageReads = nextInFlightReads))
                    }
                    is PageApplyStep.Applied -> {
                        nextQueryCoverage[reply.queryKey] = WorkspaceQueryPartitionCoverage.SubagentsHistory(
                            coverage = status.coverage,
                            retention = slot.pendingRetention ?: existingPart?.retention ?: CatalogPartitionRetention(),
                            prefixComplete = true,
                        )
                        nextInFlightReads.remove(reply.queryKey)
                    }
                }
            }
            is WorkspacePageReadReply.SessionGroups -> {
                val slot = registered as? WorkspaceInFlightPageEntry.SessionGroups
                if (slot == null || slot.read != reply.read) {
                    return WorkspaceReduceOutcome(state, revokedInFlightReads = mapOf(reply.queryKey to PageReadInvalidationReason.BindingOrKeyChanged))
                }
                val existingPart = nextQueryCoverage[reply.queryKey] as? WorkspaceQueryPartitionCoverage.SessionGroups
                when (
                    val decision = WorkspaceCoverageBuffer.evaluateInFlightPageAuthority(
                        read = slot.read,
                        currentWatermark = state.connection.confirmedWatermark,
                        currentBindingToken = state.connection.bindingToken,
                        deletionBarriers = state.deletionBarriers.values,
                        localMutationEpoch = state.localMutationEpoch,
                        pageCut = reply.pageCut,
                        currentCursor = currentCursor,
                        currentQueryKey = reply.queryKey,
                        currentSegment = existingPart?.coverage?.segment ?: slot.read.segment,
                        currentTailEntry = existingPart?.coverage?.tailEntry,
                        bufferContinuous = slot.deltaBuffer.continuous,
                    )
                ) {
                    is PageReadAuthorityDecision.Revoked -> {
                        nextInFlightReads.remove(reply.queryKey)
                        if (existingPart != null) nextQueryCoverage[reply.queryKey] = clearInFlightReadMarker(existingPart)
                        revokedInFlight[reply.queryKey] = decision.reason
                    }
                    is PageReadAuthorityDecision.DeferUntilCovered -> {
                        nextInFlightReads[reply.queryKey] = slot.copy(
                            deferredReply = DeferredPageReply(slot.read, reply.entries, reply.nextPageInfo, reply.pageCut, slot.deltaBuffer),
                            deferredGroupAggregates = reply.groupAggregates,
                        )
                        return WorkspaceReduceOutcome(state = state.copy(inFlightPageReads = nextInFlightReads))
                    }
                    is PageReadAuthorityDecision.ReadyToApply -> {
                        val applied = applySessionGroupsPageCoverage(
                            existingCoverage = existingPart?.coverage,
                            read = slot.read,
                            entries = reply.entries,
                            nextPageInfo = reply.nextPageInfo,
                            pageCut = reply.pageCut,
                            deltaBuffer = slot.deltaBuffer,
                            maxEntries = slot.maxEntries,
                        )
                        nextQueryCoverage[reply.queryKey] = WorkspaceQueryPartitionCoverage.SessionGroups(
                            coverage = applied,
                            retention = slot.pendingRetention ?: existingPart?.retention ?: CatalogPartitionRetention(),
                            prefixComplete = true,
                        )
                        nextDurableAggregates = mergeHydratedGroupAggregates(nextDurableAggregates, reply.groupAggregates)
                        nextInFlightReads.remove(reply.queryKey)
                    }
                }
            }
            is WorkspacePageReadReply.Schedules -> {
                val slot = registered as? WorkspaceInFlightPageEntry.Schedules
                if (slot == null || slot.read != reply.read) {
                    return WorkspaceReduceOutcome(state, revokedInFlightReads = mapOf(reply.queryKey to PageReadInvalidationReason.BindingOrKeyChanged))
                }
                val existingPart = nextQueryCoverage[reply.queryKey] as? WorkspaceQueryPartitionCoverage.Schedules
                when (
                    val decision = WorkspaceCoverageBuffer.evaluateInFlightPageAuthority(
                        read = slot.read,
                        currentWatermark = state.connection.confirmedWatermark,
                        currentBindingToken = state.connection.bindingToken,
                        deletionBarriers = state.deletionBarriers.values,
                        localMutationEpoch = state.localMutationEpoch,
                        pageCut = reply.pageCut,
                        currentCursor = currentCursor,
                        currentQueryKey = reply.queryKey,
                        currentSegment = existingPart?.coverage?.segment ?: slot.read.segment,
                        currentTailEntry = existingPart?.coverage?.tailEntry,
                        bufferContinuous = slot.deltaBuffer.continuous,
                    )
                ) {
                    is PageReadAuthorityDecision.Revoked -> {
                        nextInFlightReads.remove(reply.queryKey)
                        if (existingPart != null) nextQueryCoverage[reply.queryKey] = clearInFlightReadMarker(existingPart)
                        revokedInFlight[reply.queryKey] = decision.reason
                    }
                    is PageReadAuthorityDecision.DeferUntilCovered -> {
                        nextInFlightReads[reply.queryKey] = slot.copy(
                            deferredReply = DeferredPageReply(slot.read, reply.entries, reply.nextPageInfo, reply.pageCut, slot.deltaBuffer),
                            deferredSchedules = reply.schedules,
                            deferredRootReads = reply.rootReads,
                        )
                        return WorkspaceReduceOutcome(state = state.copy(inFlightPageReads = nextInFlightReads))
                    }
                    is PageReadAuthorityDecision.ReadyToApply -> {
                        val applied = applySchedulePageReplyAtomically(
                            owner = owner,
                            existingCoverage = existingPart?.coverage,
                            read = slot.read,
                            incomingEntries = reply.entries,
                            schedulesMap = reply.schedules,
                            rootReads = reply.rootReads,
                            nextPageInfo = reply.nextPageInfo,
                            pageCut = reply.pageCut,
                            deltaBuffer = slot.deltaBuffer,
                            maxEntries = slot.maxEntries,
                            liveDiscoveryConfirmed = globalDiscoveryConfirmed,
                            unconfirmedAgentIds = unconfirmedSet,
                            barriers = state.deletionBarriers.values,
                            agents = nextAgents,
                            activeSet = state.activeSet,
                            schedules = nextSchedules,
                        ) ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "Schedules page reply violated consistency.", includeFrameVerdict = false)
                        nextQueryCoverage[reply.queryKey] = WorkspaceQueryPartitionCoverage.Schedules(
                            coverage = applied,
                            retention = slot.pendingRetention ?: existingPart?.retention ?: CatalogPartitionRetention(),
                            prefixComplete = true,
                        )
                        nextInFlightReads.remove(reply.queryKey)
                    }
                }
            }
        }

        // Enforce 2048 catalog budget, reclaim eligible barriers, and GC unreachable cold entities.
        val nextTabs = LinkedHashMap(state.tabs)
        promoteLoadedPersonalTabs(nextTabs, nextAgents)
        val protectedIds = computeProtectedCatalogAgentIds(nextTabs, nextSchedules, state.activeSet, nextAgents)
        val budgetResult = WorkspaceCoverageBuffer.enforceWorkspaceCatalogBudget(
            coverages = extractAgentCoverages(nextQueryCoverage),
            protectedAgentIds = protectedIds,
            partitionRetention = extractRetentionMap(nextQueryCoverage),
        )
        val budgetedCoverages = mergeBudgetResultIntoCoverages(nextQueryCoverage, budgetResult)
        for ((key, reason) in budgetResult.revokedInFlightReads) {
            revokedInFlight[key] = reason
            nextInFlightReads.remove(key)
        }
        val barrierResult = evaluateBarrierReclamation(
            barriers = state.deletionBarriers,
            workspaceWatermark = state.connection.confirmedWatermark,
            replayContinuous = state.connection.replayContinuous,
            oldBindingsRevokedAndBaselineReplaced = state.connection.oldBindingsRevokedAndBaselineReplaced,
            agents = nextAgents,
            activeSet = state.activeSet,
            schedules = nextSchedules,
            queryCoverage = budgetedCoverages,
            detailCoverage = state.detailCoverage,
            tabs = nextTabs,
            inFlightPageReads = nextInFlightReads,
        )

        // Personal page reads NEVER advance confirmedCursor (§5.3).
        val (finalState, evictedIds) = state.copy(
            agents = nextAgents,
            schedules = nextSchedules,
            durableAggregates = nextDurableAggregates,
            queryCoverage = budgetedCoverages,
            tabs = nextTabs,
            deletionBarriers = barrierResult.retainedMap,
            inFlightPageReads = nextInFlightReads,
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(
            state = finalState,
            confirmedCursorAdvanced = false,
            reclaimedBarriers = barrierResult.reclaimedTargets,
            evictedAgentIds = evictedIds,
            revokedInFlightReads = revokedInFlight,
        )
    }

    private sealed interface PageApplyStep<ID, K> where K : DurableSortKey, K : Comparable<K> {
        data class Applied<ID, K>(val coverage: PersonalQueryCoverage<ID, K>) : PageApplyStep<ID, K>
            where K : DurableSortKey, K : Comparable<K>
        data class Deferred<ID, K>(val deferred: DeferredPageReply<ID, K>) : PageApplyStep<ID, K>
            where K : DurableSortKey, K : Comparable<K>
        data class Revoked<ID, K>(val reason: PageReadInvalidationReason) : PageApplyStep<ID, K>
            where K : DurableSortKey, K : Comparable<K>
        data class Rejected<ID, K>(val detail: String) : PageApplyStep<ID, K>
            where K : DurableSortKey, K : Comparable<K>
    }

    private fun <K> handleAgentPageReply(
        state: WorkspaceProjectionState,
        owner: ProjectionOwner,
        currentCursor: ObservationCursor,
        existingCoverage: PersonalQueryCoverage<AgentId, K>?,
        read: InFlightPageRead<AgentId, K>,
        deltaBuffer: InFlightPageDeltaBuffer<AgentId, K>,
        entries: List<QueryPrefixEntry<AgentId, K>>,
        agentReads: Map<AgentId, AgentRead>,
        nextPageInfo: QueryPageInfo<K>,
        pageCut: AgentWatermark,
        maxEntries: Int,
        globalDiscoveryConfirmed: Boolean,
        unconfirmedSet: Set<AgentId>,
        agents: MutableMap<AgentId, WorkspaceAgentRecord>,
    ): PageApplyStep<AgentId, K> where K : DurableSortKey, K : Comparable<K> {
        return when (
            val decision = WorkspaceCoverageBuffer.evaluateInFlightPageAuthority(
                read = read,
                currentWatermark = state.connection.confirmedWatermark,
                currentBindingToken = state.connection.bindingToken,
                deletionBarriers = state.deletionBarriers.values,
                localMutationEpoch = state.localMutationEpoch,
                pageCut = pageCut,
                currentCursor = currentCursor,
                currentQueryKey = read.queryKey,
                currentSegment = existingCoverage?.segment ?: read.segment,
                currentTailEntry = existingCoverage?.tailEntry,
                bufferContinuous = deltaBuffer.continuous,
            )
        ) {
            is PageReadAuthorityDecision.Revoked -> PageApplyStep.Revoked(decision.reason)
            is PageReadAuthorityDecision.DeferUntilCovered -> PageApplyStep.Deferred(
                DeferredPageReply(read, entries, nextPageInfo, pageCut, deltaBuffer),
            )
            is PageReadAuthorityDecision.ReadyToApply -> {
                val applied = applyAgentPageReplyAtomically(
                    owner = owner,
                    existingCoverage = existingCoverage,
                    read = read,
                    incomingEntries = entries,
                    agentReads = agentReads,
                    nextPageInfo = nextPageInfo,
                    pageCut = pageCut,
                    deltaBuffer = deltaBuffer,
                    maxEntries = maxEntries,
                    liveDiscoveryConfirmed = globalDiscoveryConfirmed,
                    unconfirmedAgentIds = unconfirmedSet,
                    barriers = state.deletionBarriers.values,
                    agents = agents,
                    activeSet = state.activeSet,
                ) ?: return PageApplyStep.Rejected("Agent page reply violated owner or durable version consistency.")
                PageApplyStep.Applied(applied)
            }
        }
    }

    private fun reduceCancelInFlightPageRead(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.CancelInFlightPageRead,
    ): WorkspaceReduceOutcome {
        if (action.queryKey !in state.inFlightPageReads) return WorkspaceReduceOutcome(state = state)
        val nextInFlight = LinkedHashMap(state.inFlightPageReads).apply { remove(action.queryKey) }
        val nextCoverages = LinkedHashMap(state.queryCoverage)
        nextCoverages[action.queryKey]?.let { nextCoverages[action.queryKey] = clearInFlightReadMarker(it) }
        val barrierResult = evaluateBarrierReclamation(
            barriers = state.deletionBarriers,
            workspaceWatermark = state.connection.confirmedWatermark,
            replayContinuous = state.connection.replayContinuous,
            oldBindingsRevokedAndBaselineReplaced = state.connection.oldBindingsRevokedAndBaselineReplaced,
            agents = state.agents,
            activeSet = state.activeSet,
            schedules = state.schedules,
            queryCoverage = nextCoverages,
            detailCoverage = state.detailCoverage,
            tabs = state.tabs,
            inFlightPageReads = nextInFlight,
        )
        return WorkspaceReduceOutcome(
            state = state.copy(
                queryCoverage = nextCoverages,
                deletionBarriers = barrierResult.retainedMap,
                inFlightPageReads = nextInFlight,
            ),
            reclaimedBarriers = barrierResult.reclaimedTargets,
            revokedInFlightReads = mapOf(action.queryKey to action.reason),
        )
    }

    private fun reduceAdvanceQuerySegment(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.AdvanceQuerySegment,
    ): WorkspaceReduceOutcome {
        val partition = state.queryCoverage[action.queryKey] ?: return WorkspaceReduceOutcome(state = state)
        val advancedPartition: WorkspaceQueryPartitionCoverage = when (partition) {
            is WorkspaceQueryPartitionCoverage.Tasks -> {
                val out = WorkspaceCoverageBuffer.advanceCoverageToNextSegmentOrNull(partition.coverage)
                    ?: return WorkspaceReduceOutcome(state = state)
                partition.copy(coverage = out.coverage)
            }
            is WorkspaceQueryPartitionCoverage.SessionGroups -> {
                val out = WorkspaceCoverageBuffer.advanceCoverageToNextSegmentOrNull(partition.coverage)
                    ?: return WorkspaceReduceOutcome(state = state)
                partition.copy(coverage = out.coverage)
            }
            is WorkspaceQueryPartitionCoverage.SessionGroupPage -> {
                val out = WorkspaceCoverageBuffer.advanceCoverageToNextSegmentOrNull(partition.coverage)
                    ?: return WorkspaceReduceOutcome(state = state)
                partition.copy(coverage = out.coverage)
            }
            is WorkspaceQueryPartitionCoverage.SubagentsHistory -> {
                val out = WorkspaceCoverageBuffer.advanceCoverageToNextSegmentOrNull(partition.coverage)
                    ?: return WorkspaceReduceOutcome(state = state)
                partition.copy(coverage = out.coverage)
            }
            is WorkspaceQueryPartitionCoverage.Schedules -> {
                val out = WorkspaceCoverageBuffer.advanceCoverageToNextSegmentOrNull(partition.coverage)
                    ?: return WorkspaceReduceOutcome(state = state)
                partition.copy(coverage = out.coverage)
            }
        }
        val nextCoverages = LinkedHashMap(state.queryCoverage).apply { put(action.queryKey, advancedPartition) }
        val revoked = if (action.queryKey in state.inFlightPageReads) {
            mapOf(action.queryKey to PageReadInvalidationReason.SegmentSwitched)
        } else {
            emptyMap()
        }
        val nextInFlight = LinkedHashMap(state.inFlightPageReads).apply { remove(action.queryKey) }
        val (finalState, evictedIds) = state.copy(
            queryCoverage = nextCoverages,
            inFlightPageReads = nextInFlight,
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(state = finalState, evictedAgentIds = evictedIds, revokedInFlightReads = revoked)
    }

    private fun reduceUpdatePartitionRetention(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.UpdatePartitionRetention,
    ): WorkspaceReduceOutcome {
        val existing = state.queryCoverage[action.queryKey] ?: return WorkspaceReduceOutcome(state = state)
        val updated = LinkedHashMap(state.queryCoverage).apply { put(action.queryKey, existing.withRetention(action.retention)) }
        return applyBudgetAndGc(state.copy(queryCoverage = updated), ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS)
    }

    private fun reduceReleaseQueryPartition(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.ReleaseQueryPartition,
    ): WorkspaceReduceOutcome {
        val nextCoverages = LinkedHashMap(state.queryCoverage).apply { remove(action.queryKey) }
        val revoked = if (action.queryKey in state.inFlightPageReads) {
            mapOf(action.queryKey to PageReadInvalidationReason.BindingOrKeyChanged)
        } else {
            emptyMap()
        }
        val nextInFlight = LinkedHashMap(state.inFlightPageReads).apply { remove(action.queryKey) }
        val (finalState, evictedIds) = state.copy(
            queryCoverage = nextCoverages,
            inFlightPageReads = nextInFlight,
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(state = finalState, evictedAgentIds = evictedIds, revokedInFlightReads = revoked)
    }

    private fun applyBudgetAndGc(
        state: WorkspaceProjectionState,
        maxCatalogAgents: Int,
    ): WorkspaceReduceOutcome {
        val budgetResult = WorkspaceCoverageBuffer.enforceWorkspaceCatalogBudget(
            coverages = extractAgentCoverages(state.queryCoverage),
            protectedAgentIds = state.protectedCatalogAgentIds(),
            maxCatalogAgents = maxCatalogAgents,
            partitionRetention = extractRetentionMap(state.queryCoverage),
        )
        val nextCoverages = mergeBudgetResultIntoCoverages(state.queryCoverage, budgetResult)
        val nextInFlight = state.inFlightPageReads.filterKeys { it !in budgetResult.revokedInFlightReads }
        val (finalState, evictedIds) = state.copy(
            queryCoverage = nextCoverages,
            inFlightPageReads = nextInFlight,
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(
            state = finalState,
            evictedAgentIds = evictedIds,
            revokedInFlightReads = budgetResult.revokedInFlightReads,
        )
    }

    private fun reduceHydrateDurableAggregates(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.HydrateDurableAggregates,
    ): WorkspaceReduceOutcome {
        if (state.owner == null || !(state.connection.confirmedWatermark covers action.cut)) {
            return WorkspaceReduceOutcome(state = state)
        }
        val applied = applyAggregateReplacementsAndHotPath(
            current = state.durableAggregates,
            replacements = action.replacements,
            agentChanges = emptyList(),
            replayContinuous = state.connection.replayContinuous,
        ).aggregates
        val nextCompleteGroups = LinkedHashSet(applied.completeSessionGroupKeys).apply { addAll(action.completeSessionGroups) }
        val nextCompleteEnvs = LinkedHashSet(applied.completeEnvironmentSessionKeys).apply { addAll(action.completeEnvironmentSessions) }
        return WorkspaceReduceOutcome(
            state = state.copy(
                durableAggregates = applied.copy(
                    aligned = state.connection.liveDiscoveryConfirmed && state.connection.replayContinuous,
                    completeSessionGroupKeys = nextCompleteGroups,
                    completeEnvironmentSessionKeys = nextCompleteEnvs,
                ),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 5. Personal tabs & G121 batch loading (§6.3)
    // -------------------------------------------------------------------------

    private fun reduceOpenTab(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.OpenTab,
    ): WorkspaceReduceOutcome {
        val nextTabs = LinkedHashMap(state.tabs)
        if (action.makeActive) {
            for ((id, tab) in nextTabs.entries.toList()) {
                if (tab.isActiveTab && id != action.tabId) nextTabs[id] = tab.copy(isActiveTab = false)
            }
        }
        val status = when (action.scope) {
            WorkspaceTabScope.Personal -> {
                val blocked = state.deletionBarriers.keys.any { target ->
                    when (target) {
                        is DeletionBarrierTarget.Agent -> target.agentId == action.agentId
                        is DeletionBarrierTarget.Tree -> target.rootAgentId == action.agentId
                    }
                }
                when {
                    blocked -> WorkspaceTabLoadStatus.Missing
                    action.agentId in state.agents -> WorkspaceTabLoadStatus.Ready
                    else -> WorkspaceTabLoadStatus.Loading
                }
            }
            WorkspaceTabScope.NonPersonal -> {
                val target = state.nonPersonalTargets[action.agentId]
                when {
                    target == null -> WorkspaceTabLoadStatus.Loading
                    target.isDeleted -> WorkspaceTabLoadStatus.Missing
                    target.projection != null -> WorkspaceTabLoadStatus.Ready
                    else -> WorkspaceTabLoadStatus.Loading
                }
            }
        }
        nextTabs[action.tabId] = WorkspaceTabEntry(
            tabId = action.tabId,
            agentId = action.agentId,
            scope = action.scope,
            status = status,
            isActiveTab = action.makeActive,
        )
        val nextNonPersonal = LinkedHashMap(state.nonPersonalTargets)
        if (action.scope == WorkspaceTabScope.NonPersonal && action.agentId !in nextNonPersonal) {
            nextNonPersonal[action.agentId] = NonPersonalTargetEntry(
                agentId = action.agentId,
                streamState = AgentStateStreamState.AwaitingSnapshot(
                    binding = AgentStateTargetBinding(action.agentId, action.expectedIdentity),
                ),
            )
        }
        return WorkspaceReduceOutcome(
            state = state.copy(
                tabs = nextTabs,
                detailCoverage = syncPersonalDetailForeground(state.detailCoverage, nextTabs),
                nonPersonalTargets = nextNonPersonal,
            ),
        )
    }

    private fun reduceSelectActiveTab(state: WorkspaceProjectionState, tabId: String?): WorkspaceReduceOutcome {
        val nextTabs = state.tabs.mapValues { (id, tab) -> tab.copy(isActiveTab = tabId != null && id == tabId) }
        return WorkspaceReduceOutcome(
            state = state.copy(
                tabs = nextTabs,
                detailCoverage = syncPersonalDetailForeground(state.detailCoverage, nextTabs),
            ),
        )
    }

    private fun reduceCloseTab(state: WorkspaceProjectionState, tabId: String): WorkspaceReduceOutcome {
        val removed = state.tabs[tabId] ?: return WorkspaceReduceOutcome(state = state)
        val nextTabs = LinkedHashMap(state.tabs).apply { remove(tabId) }
        val nextNonPersonal = LinkedHashMap(state.nonPersonalTargets)
        if (removed.scope == WorkspaceTabScope.NonPersonal &&
            nextTabs.values.none { it.scope == WorkspaceTabScope.NonPersonal && it.agentId == removed.agentId }
        ) {
            nextNonPersonal.remove(removed.agentId)
        }
        val (finalState, evictedIds) = state.copy(
            tabs = nextTabs,
            detailCoverage = syncPersonalDetailForeground(state.detailCoverage, nextTabs),
            nonPersonalTargets = nextNonPersonal,
        ).gcUnreachableColdAgents()
        return WorkspaceReduceOutcome(state = finalState, evictedAgentIds = evictedIds)
    }

    private fun reduceApplyTabBatchOutcome(
        state: WorkspaceProjectionState,
        outcome: TabBatchOutcome<AgentRead>,
    ): WorkspaceReduceOutcome {
        val owner = state.owner ?: return rejectFrame(
            state = state,
            reason = ProjectionResyncReason.JournalCorruption,
            detail = "G121 tab batch outcome arrived without bound ProjectionOwner.",
            includeFrameVerdict = false,
        )
        val nextTabs = LinkedHashMap(state.tabs)
        when (outcome) {
            is TabBatchOutcome.Failed -> {
                val requested = outcome.requestedIds.toHashSet()
                for ((tabId, tab) in nextTabs.entries.toList()) {
                    if (tab.scope == WorkspaceTabScope.Personal &&
                        tab.agentId in requested &&
                        tab.status == WorkspaceTabLoadStatus.Loading
                    ) {
                        nextTabs[tabId] = tab.copy(
                            status = WorkspaceTabLoadStatus.Failed,
                            lastErrorDetail = outcome.failure.message,
                        )
                    }
                }
                return WorkspaceReduceOutcome(state = state.copy(tabs = nextTabs))
            }
            is TabBatchOutcome.Succeeded -> {
                val nextAgents = LinkedHashMap(state.agents)
                val unconfirmedSet = state.connection.recoveryMarkers.unconfirmedTurnAgentIds.toHashSet()
                val globalDiscoveryConfirmed = state.connection.liveDiscoveryConfirmed &&
                    !state.connection.recoveryMarkers.liveObservationPaused

                for ((agentId, read) in outcome.found) {
                    if (read.identity.owner != owner || read.identity.agentId != agentId) {
                        return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "G121 identity/owner mismatch for $agentId.", includeFrameVerdict = false)
                    }
                    if (isBlockedByDeletionBarriers(state.deletionBarriers.values, read.identity)) continue
                    val merged = mergeDurableAndResolveColdLive(
                        existing = nextAgents[agentId],
                        read = read,
                        isActive = agentId in state.activeSet,
                        liveDiscoveryConfirmed = globalDiscoveryConfirmed && agentId !in unconfirmedSet,
                    ) ?: return rejectFrame(state, ProjectionResyncReason.JournalCorruption, "G121 durable version conflict for $agentId.", includeFrameVerdict = false)
                    nextAgents[agentId] = merged
                }

                // §6.3: G121 Missing marks ONLY matching personal tabs as Missing; NEVER installs a global DeletionBarrier.
                for ((tabId, tab) in nextTabs.entries.toList()) {
                    if (tab.scope != WorkspaceTabScope.Personal) continue
                    when {
                        tab.agentId in outcome.missingAgentIds ->
                            nextTabs[tabId] = tab.copy(status = WorkspaceTabLoadStatus.Missing, lastErrorDetail = null)
                        tab.agentId in nextAgents ->
                            nextTabs[tabId] = tab.copy(status = WorkspaceTabLoadStatus.Ready, lastErrorDetail = null)
                    }
                }
                val (finalState, evictedIds) = state.copy(agents = nextAgents, tabs = nextTabs).gcUnreachableColdAgents()
                return WorkspaceReduceOutcome(state = finalState, confirmedCursorAdvanced = false, evictedAgentIds = evictedIds)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 6. Personal A52 detail stream (§4.4)
    // -------------------------------------------------------------------------

    private fun reduceBeginDetailObservationRound(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.BeginDetailObservationRound,
    ): WorkspaceReduceOutcome {
        val nextDetails = LinkedHashMap(state.detailCoverage)
        val existing = nextDetails[action.agentId] ?: WorkspaceDetailCoverageEntry(
            agentId = action.agentId,
            foreground = isPersonalForegroundAgent(state.tabs, action.agentId),
        )
        val openingState = AgentDetailStreamState.AwaitingFirstFrame(action.observationRoundToken)
        val decisions = evaluateBarriersMap(openingState, existing.pendingBarriers)
        nextDetails[action.agentId] = existing.copy(
            activeRoundToken = action.observationRoundToken,
            streamState = openingState,
            acpOptions = existing.acpOptions.copy(isFresh = false),
            lastBarrierDecisions = decisions,
        )
        return WorkspaceReduceOutcome(state = state.copy(detailCoverage = nextDetails), detailBarrierDecisions = decisions)
    }

    private fun reduceIncomingDetailWireInput(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.IncomingDetailWireInput,
    ): WorkspaceReduceOutcome {
        val existing = state.detailCoverage[action.agentId] ?: return WorkspaceReduceOutcome(state = state)
        val activeState = existing.streamState ?: return WorkspaceReduceOutcome(state = state)
        if (existing.activeRoundToken != action.observationRoundToken ||
            activeState.observationRoundToken != action.observationRoundToken
        ) {
            return WorkspaceReduceOutcome(state = state)
        }
        val nextDetails = LinkedHashMap(state.detailCoverage)
        return when (val step = reduceAgentDetailWireInput(activeState, action.input)) {
            is AgentDetailStreamStep.ReadyEstablished -> {
                val decisions = evaluateBarriersMap(step.state, existing.pendingBarriers)
                nextDetails[action.agentId] = existing.copy(
                    streamState = step.state,
                    acpOptions = applyDetailAcpTransition(existing.acpOptions, step.acpTransition),
                    acpOptionsRefreshRequired = existing.acpOptionsRefreshRequired || step.acpTransition.shouldRefreshAcpOptions,
                    lastBarrierDecisions = decisions,
                )
                WorkspaceReduceOutcome(
                    state = state.copy(detailCoverage = nextDetails),
                    detailAcpTransition = step.acpTransition,
                    detailBarrierDecisions = decisions,
                )
            }
            is AgentDetailStreamStep.Updated -> {
                val decisions = evaluateBarriersMap(step.state, existing.pendingBarriers)
                nextDetails[action.agentId] = existing.copy(
                    streamState = step.state,
                    acpOptions = applyDetailAcpTransition(existing.acpOptions, step.acpTransition),
                    acpOptionsRefreshRequired = existing.acpOptionsRefreshRequired || step.acpTransition.shouldRefreshAcpOptions,
                    lastBarrierDecisions = decisions,
                )
                WorkspaceReduceOutcome(
                    state = state.copy(detailCoverage = nextDetails),
                    detailAcpTransition = step.acpTransition,
                    detailBarrierDecisions = decisions,
                )
            }
            is AgentDetailStreamStep.KeepaliveIgnored -> WorkspaceReduceOutcome(state = state)
            is AgentDetailStreamStep.Closed,
            is AgentDetailStreamStep.Rejected,
            -> {
                val decisions = evaluateBarriersMap(null, existing.pendingBarriers)
                nextDetails[action.agentId] = existing.copy(
                    activeRoundToken = null,
                    streamState = null,
                    acpOptions = existing.acpOptions.copy(isFresh = false),
                    lastBarrierDecisions = decisions,
                )
                WorkspaceReduceOutcome(state = state.copy(detailCoverage = nextDetails), detailBarrierDecisions = decisions)
            }
        }
    }

    private fun reduceRegisterDetailCommandBarrier(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.RegisterDetailCommandBarrier,
    ): WorkspaceReduceOutcome {
        val nextDetails = LinkedHashMap(state.detailCoverage)
        val existing = nextDetails[action.agentId] ?: WorkspaceDetailCoverageEntry(
            agentId = action.agentId,
            foreground = isPersonalForegroundAgent(state.tabs, action.agentId),
        )
        val nextBarriers = LinkedHashMap(existing.pendingBarriers).apply { put(action.barrier.commandId, action.barrier) }
        val decision = evaluateAgentDetailSettlementBarrier(existing.streamState, action.barrier)
        val nextDecisions = LinkedHashMap(existing.lastBarrierDecisions).apply { put(action.barrier.commandId, decision) }
        nextDetails[action.agentId] = existing.copy(pendingBarriers = nextBarriers, lastBarrierDecisions = nextDecisions)
        return WorkspaceReduceOutcome(
            state = state.copy(detailCoverage = nextDetails),
            detailBarrierDecisions = mapOf(action.barrier.commandId to decision),
        )
    }

    private fun reduceResolveDetailCommandBarrier(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.ResolveDetailCommandBarrier,
    ): WorkspaceReduceOutcome {
        val existing = state.detailCoverage[action.agentId] ?: return WorkspaceReduceOutcome(state = state)
        val updated = existing.copy(
            pendingBarriers = LinkedHashMap(existing.pendingBarriers).apply { remove(action.commandId) },
            lastBarrierDecisions = LinkedHashMap(existing.lastBarrierDecisions).apply { remove(action.commandId) },
        )
        val nextDetails = LinkedHashMap(state.detailCoverage)
        if (!updated.shouldObserve) nextDetails.remove(action.agentId) else nextDetails[action.agentId] = updated
        return WorkspaceReduceOutcome(state = state.copy(detailCoverage = nextDetails))
    }

    private fun reduceMarkDetailAcpOptionsRefreshed(state: WorkspaceProjectionState, agentId: AgentId): WorkspaceReduceOutcome {
        val existing = state.detailCoverage[agentId] ?: return WorkspaceReduceOutcome(state = state)
        val nextDetails = LinkedHashMap(state.detailCoverage).apply { put(agentId, existing.copy(acpOptionsRefreshRequired = false)) }
        return WorkspaceReduceOutcome(state = state.copy(detailCoverage = nextDetails))
    }

    // -------------------------------------------------------------------------
    // 7. Non-personal A72 & manager G106 isolated targets (§4.5)
    // -------------------------------------------------------------------------

    private fun reduceBindNonPersonalTarget(
        state: WorkspaceProjectionState,
        binding: AgentStateTargetBinding,
    ): WorkspaceReduceOutcome {
        val nextTargets = LinkedHashMap(state.nonPersonalTargets)
        val existing = nextTargets[binding.targetAgentId]
        val prior = (existing?.streamState as? AgentStateStreamState.Ready)?.projection?.takeIf {
            it.identity.agentId == binding.targetAgentId &&
                (binding.expectedIdentity == null || it.identity == binding.expectedIdentity)
        }
        nextTargets[binding.targetAgentId] = NonPersonalTargetEntry(
            agentId = binding.targetAgentId,
            streamState = AgentStateStreamState.AwaitingSnapshot(binding, priorProjection = prior),
            childrenInvalidated = existing?.childrenInvalidated ?: false,
            managerDirectChildren = existing?.managerDirectChildren,
        )
        return WorkspaceReduceOutcome(state = state.copy(nonPersonalTargets = nextTargets))
    }

    private fun reduceIncomingNonPersonalWireInput(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.IncomingNonPersonalWireInput,
    ): WorkspaceReduceOutcome {
        val existing = state.nonPersonalTargets[action.agentId] ?: return WorkspaceReduceOutcome(state = state)
        val step = reduceAgentStateWireInput(existing.streamState, action.input)
        val nextTargets = LinkedHashMap(state.nonPersonalTargets)
        val nextTabs = LinkedHashMap(state.tabs)
        when (step) {
            is AgentStateStreamStep.ReadyEstablished -> {
                nextTargets[action.agentId] = existing.copy(streamState = step.state, terminalStop = null)
                updateNonPersonalTabStatus(nextTabs, action.agentId, WorkspaceTabLoadStatus.Ready)
            }
            is AgentStateStreamStep.Updated -> {
                nextTargets[action.agentId] = existing.copy(streamState = step.state)
                updateNonPersonalTabStatus(nextTabs, action.agentId, WorkspaceTabLoadStatus.Ready)
            }
            is AgentStateStreamStep.ChildrenInvalidated -> {
                nextTargets[action.agentId] = existing.copy(streamState = step.state, childrenInvalidated = true)
            }
            is AgentStateStreamStep.Deleted -> {
                nextTargets[action.agentId] = existing.copy(streamState = step.state, childrenInvalidated = false)
                updateNonPersonalTabStatus(nextTabs, action.agentId, WorkspaceTabLoadStatus.Missing)
            }
            is AgentStateStreamStep.KeepaliveIgnored,
            is AgentStateStreamStep.Closed,
            is AgentStateStreamStep.Rejected,
            -> Unit
        }
        return WorkspaceReduceOutcome(
            state = state.copy(nonPersonalTargets = nextTargets, tabs = nextTabs),
            nonPersonalStep = step,
        )
    }

    private fun reduceNonPersonalStreamStopped(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.NonPersonalStreamStopped,
    ): WorkspaceReduceOutcome {
        val existing = state.nonPersonalTargets[action.agentId] ?: return WorkspaceReduceOutcome(state = state)
        val nextTargets = LinkedHashMap(state.nonPersonalTargets).apply { put(action.agentId, existing.copy(terminalStop = action.stop)) }
        return WorkspaceReduceOutcome(state = state.copy(nonPersonalTargets = nextTargets))
    }

    private fun reduceApplyManagerSubagentsSnapshot(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.ApplyManagerSubagentsSnapshot,
    ): WorkspaceReduceOutcome {
        val nextTargets = LinkedHashMap(state.nonPersonalTargets)
        val existing = nextTargets[action.parentAgentId] ?: NonPersonalTargetEntry(
            agentId = action.parentAgentId,
            streamState = AgentStateStreamState.AwaitingSnapshot(AgentStateTargetBinding(action.parentAgentId)),
        )
        nextTargets[action.parentAgentId] = existing.copy(childrenInvalidated = false, managerDirectChildren = action.snapshot)
        return WorkspaceReduceOutcome(state = state.copy(nonPersonalTargets = nextTargets))
    }

    private fun reduceReleaseNonPersonalTarget(state: WorkspaceProjectionState, agentId: AgentId): WorkspaceReduceOutcome {
        if (agentId !in state.nonPersonalTargets) return WorkspaceReduceOutcome(state = state)
        return WorkspaceReduceOutcome(state = state.copy(nonPersonalTargets = LinkedHashMap(state.nonPersonalTargets).apply { remove(agentId) }))
    }

    // -------------------------------------------------------------------------
    // 8. Orthogonal tenant ACP resources (§1.6, §2.6)
    // -------------------------------------------------------------------------

    private fun reduceApplyAcpResourcesSnapshot(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.ApplyAcpResourcesSnapshot,
    ): WorkspaceReduceOutcome = WorkspaceReduceOutcome(
        state = state.copy(
            acpResources = WorkspaceAcpResourceState(
                watermark = mergeResourceWatermark(state.acpResources.watermark, action.watermark),
                hasBaseline = true,
                clients = action.clients,
                refreshRequired = false,
            ),
        ),
    )

    private fun reduceMarkAcpResourcesRefreshRequired(
        state: WorkspaceProjectionState,
        action: WorkspaceProjectionAction.MarkAcpResourcesRefreshRequired,
    ): WorkspaceReduceOutcome = WorkspaceReduceOutcome(
        state = state.copy(
            acpResources = state.acpResources.copy(
                watermark = mergeResourceWatermark(state.acpResources.watermark, action.watermark),
                refreshRequired = true,
            ),
        ),
        acpResourceRefreshRequired = true,
    )

    // -------------------------------------------------------------------------
    // Private atomic helpers
    // -------------------------------------------------------------------------

    private fun rejectFrame(
        state: WorkspaceProjectionState,
        reason: ProjectionResyncReason,
        detail: String,
        includeFrameVerdict: Boolean = true,
    ): WorkspaceReduceOutcome = WorkspaceReduceOutcome(
        state = state,
        frameVerdict = if (includeFrameVerdict) FrameApplyVerdict.RequiresResync(reason, detail) else null,
        requiresResync = true,
        resyncReason = reason,
        resyncDetail = detail,
    )

    private fun mapHandshakeViolationToResyncReason(violation: WorkspaceFrameHandshakeViolation): ProjectionResyncReason = when (violation) {
        is WorkspaceFrameHandshakeViolation.WatermarkDiscontinuity -> ProjectionResyncReason.LaneDiscontinuity
        is WorkspaceFrameHandshakeViolation.DiscontinuousDeltaCursor,
        is WorkspaceFrameHandshakeViolation.ReadyCursorMismatch,
        WorkspaceFrameHandshakeViolation.ZeroFrameEof,
        is WorkspaceFrameHandshakeViolation.IncompleteHandshakeEof,
        -> ProjectionResyncReason.ReplayUnavailable
        is WorkspaceFrameHandshakeViolation.ActiveSetExceedsLimit -> ProjectionResyncReason.DeltaBudgetExceeded
        else -> ProjectionResyncReason.JournalCorruption
    }

    private fun nextMonotonicToken(current: Long): Long = if (current == Long.MAX_VALUE) 1L else current + 1L

    private fun mergeResourceWatermark(current: ResourceWatermark, incoming: ResourceWatermark?): ResourceWatermark =
        if (incoming != null && incoming > current) incoming else current

    private fun applyResourceInvalidations(
        current: WorkspaceAcpResourceState,
        invalidations: List<WorkspaceResourceInvalidation>,
    ): WorkspaceAcpResourceState {
        var watermark = current.watermark
        for (inv in invalidations) {
            if (inv.currentWatermark > watermark) watermark = inv.currentWatermark
        }
        return current.copy(watermark = watermark, refreshRequired = true)
    }

    private fun installBarrierInto(
        barriers: MutableMap<DeletionBarrierTarget, DeletionBarrier>,
        barrier: DeletionBarrier,
    ) {
        val existing = barriers[barrier.target]
        barriers[barrier.target] = existing?.mergeSameTarget(barrier) ?: barrier
    }

    private fun mergeBaselineActiveEntry(
        existing: WorkspaceAgentRecord?,
        entry: WorkspaceActiveAgentEntry,
        liveBaselineMode: LiveBaselineMode,
    ): WorkspaceAgentRecord? {
        if (existing == null) return WorkspaceAgentRecord.fromActiveEntry(entry)
        if (existing.identity != entry.identity) return null
        val mergedClock = mergeCommittedTurnClock(existing.committedTurnClock, entry.committedTurnClock)
        val existingProj = existing.projection
        if (existingProj != null) {
            return when (val result = existingProj.applyBaseline(entry.toAgentProjection(), liveBaselineMode)) {
                is AgentProjectionMergeResult.Accepted -> WorkspaceAgentRecord(
                    durable = result.projection.durable,
                    projection = result.projection,
                    committedTurnClock = mergeCommittedTurnClock(mergedClock, result.projection.live.turnClock),
                )
                is AgentProjectionMergeResult.Rejected -> null
            }
        }
        val mergedDurable = mergeDurableStates(existing.durable, entry.durable) ?: return null
        return when (val composed = composeAgentProjection(mergedDurable, entry.toIdentifiedLiveTurnState())) {
            is AgentProjectionMergeResult.Accepted -> WorkspaceAgentRecord(
                durable = composed.projection.durable,
                projection = composed.projection,
                committedTurnClock = mergeCommittedTurnClock(mergedClock, composed.projection.live.turnClock),
            )
            is AgentProjectionMergeResult.Rejected -> null
        }
    }

    private fun mergeDurableIntoRecord(
        existing: WorkspaceAgentRecord?,
        incomingDurable: DurableAgentState,
        incomingCommittedTurnClock: TurnClock,
    ): WorkspaceAgentRecord? {
        if (existing == null) {
            return WorkspaceAgentRecord.durableOnly(incomingDurable, incomingCommittedTurnClock)
        }
        if (existing.identity != incomingDurable.identity) return null
        val mergedClock = mergeCommittedTurnClock(existing.committedTurnClock, incomingCommittedTurnClock)
        val existingProj = existing.projection
        if (existingProj != null) {
            return when (val merged = existingProj.mergeDurable(incomingDurable)) {
                is AgentProjectionMergeResult.Accepted -> WorkspaceAgentRecord(
                    durable = merged.projection.durable,
                    projection = merged.projection,
                    committedTurnClock = mergedClock,
                )
                is AgentProjectionMergeResult.Rejected -> null
            }
        }
        val mergedDurable = mergeDurableStates(existing.durable, incomingDurable) ?: return null
        return WorkspaceAgentRecord(durable = mergedDurable, projection = null, committedTurnClock = mergedClock)
    }

    private fun mergeDurableAndResolveColdLive(
        existing: WorkspaceAgentRecord?,
        read: AgentRead,
        isActive: Boolean,
        liveDiscoveryConfirmed: Boolean,
    ): WorkspaceAgentRecord? {
        val merged = mergeDurableIntoRecord(existing, read.durable, read.committedTurnClock) ?: return null
        if (isActive && merged.isActive) return merged
        val resolved = resolveColdAgentLiveTurn(
            read = merged.toAgentRead(),
            activeEntry = if (isActive) merged.toIdentifiedLiveOrNull() else null,
            liveDiscoveryConfirmed = liveDiscoveryConfirmed,
        )
        return applyColdLiveResolution(merged, resolved)
    }

    private fun mergeDurableStates(current: DurableAgentState, incoming: DurableAgentState): DurableAgentState? {
        if (current.identity != incoming.identity) return null
        return when {
            incoming.durableVersion > current.durableVersion -> incoming
            incoming.durableVersion < current.durableVersion -> current
            incoming == current -> current
            else -> null
        }
    }

    private fun mergeScheduleProjection(existing: ScheduleProjection?, incoming: ScheduleProjection): ScheduleProjection? = when {
        existing == null -> incoming
        incoming.version > existing.version -> incoming
        incoming.version < existing.version -> existing
        incoming == existing -> existing
        else -> null
    }

    private fun applyColdLiveResolution(
        record: WorkspaceAgentRecord,
        resolution: ColdAgentLiveResolution,
    ): WorkspaceAgentRecord? = when (resolution) {
        is ColdAgentLiveResolution.Resolved -> when (val composed = composeAgentProjection(record.durable, resolution.live)) {
            is AgentProjectionMergeResult.Accepted -> WorkspaceAgentRecord(
                durable = composed.projection.durable,
                projection = composed.projection,
                committedTurnClock = mergeCommittedTurnClock(record.committedTurnClock, composed.projection.live.turnClock),
            )
            is AgentProjectionMergeResult.Rejected -> null
        }
        is ColdAgentLiveResolution.PendingDiscovery -> record.copy(projection = null)
        is ColdAgentLiveResolution.IdentityMismatch -> null
    }

    private fun mergeHydratedGroupAggregates(
        current: WorkspaceDurableAggregatesState,
        incoming: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
    ): WorkspaceDurableAggregatesState {
        if (incoming.isEmpty()) return current
        val nextGroups = LinkedHashMap(current.sessionGroupsByKey)
        val nextComplete = LinkedHashSet(current.completeSessionGroupKeys)
        val nextInvalidated = LinkedHashSet(current.invalidatedSessionGroupKeys)
        for ((k, agg) in incoming) {
            if (agg.total == 0L) {
                nextGroups.remove(k)
                nextComplete.remove(k)
            } else {
                nextGroups[k] = agg
                nextComplete.add(k)
            }
            nextInvalidated.remove(k)
        }
        return current.copy(
            sessionGroupsByKey = nextGroups,
            completeSessionGroupKeys = nextComplete,
            invalidatedSessionGroupKeys = nextInvalidated,
        )
    }

    private data class AggregateApplyResult(
        val aggregates: WorkspaceDurableAggregatesState,
        val invalidatedSessionGroupKeys: Set<SessionGroupAggregateKey>,
        val invalidatedEnvironmentSessionKeys: Set<WorkspaceEnvironmentSessionKey>,
    )

    private fun applyAggregateReplacementsAndHotPath(
        current: WorkspaceDurableAggregatesState,
        replacements: WorkspaceDurableAggregateReplacements,
        agentChanges: List<FoldedAgentChange>,
        replayContinuous: Boolean,
    ): AggregateApplyResult {
        if (replacements.isEmpty) {
            return AggregateApplyResult(current, emptySet(), emptySet())
        }
        val nextTasks = LinkedHashMap(current.tasksByKey)
        for (entry in replacements.tasks) {
            if (entry.counts == DurableBucketCounts.Zero) nextTasks.remove(entry.key) else nextTasks[entry.key] = entry.counts
        }

        val nextSessionGroups = LinkedHashMap(current.sessionGroupsByKey)
        val nextCompleteGroups = LinkedHashSet(current.completeSessionGroupKeys)
        val nextInvalidatedGroups = LinkedHashSet(current.invalidatedSessionGroupKeys)
        for (entry in replacements.sessionGroups) {
            if (entry.aggregate.total == 0L) {
                nextSessionGroups.remove(entry.key)
                nextCompleteGroups.remove(entry.key)
            } else {
                nextSessionGroups[entry.key] = entry.aggregate
                nextCompleteGroups.add(entry.key)
            }
            nextInvalidatedGroups.remove(entry.key)
        }

        val nextEnvSessions = LinkedHashMap(current.environmentSessionsByKey)
        val nextCompleteEnvs = LinkedHashSet(current.completeEnvironmentSessionKeys)
        val nextInvalidatedEnvs = LinkedHashSet(current.invalidatedEnvironmentSessionKeys)
        for (entry in replacements.environmentSessions) {
            if (entry.aggregate.distinctCwdCount == 0L) {
                nextEnvSessions.remove(entry.key)
                nextCompleteEnvs.remove(entry.key)
            } else {
                nextEnvSessions[entry.key] = entry.aggregate
                nextCompleteEnvs.add(entry.key)
            }
            nextInvalidatedEnvs.remove(entry.key)
        }

        val nextSubagentParents = LinkedHashMap(current.subagentParentsById)
        for (entry in replacements.subagentParents) {
            when (entry) {
                is WorkspaceSubagentParentReplacement.Present -> nextSubagentParents[entry.parentAgentId] = entry.aggregate
                is WorkspaceSubagentParentReplacement.ParentRemoved -> nextSubagentParents.remove(entry.parentAgentId)
            }
        }

        val nextScheduleRoots = LinkedHashMap(current.scheduleRootsById)
        for (entry in replacements.scheduleRoots) {
            when (entry) {
                is WorkspaceScheduleRootReplacement.Scheduled -> nextScheduleRoots[entry.rootAgentId] = entry
                is WorkspaceScheduleRootReplacement.Cleared,
                is WorkspaceScheduleRootReplacement.Absent,
                -> nextScheduleRoots.remove(entry.rootAgentId)
            }
        }

        val nextScheduleEnvs = LinkedHashMap(current.scheduleEnvironmentsById)
        for (entry in replacements.scheduleEnvironments) {
            if (entry.aggregate == DurableScheduleEnvironmentAggregate.Zero) {
                nextScheduleEnvs.remove(entry.environmentId)
            } else {
                nextScheduleEnvs[entry.environmentId] = entry.aggregate
            }
        }

        // §5.2 Monotonic max(updatedAt) hot path: ONLY when client holds complete, continuous, aligned aggregate.
        val newlyInvalidatedGroups = LinkedHashSet<SessionGroupAggregateKey>()
        val newlyInvalidatedEnvs = LinkedHashSet<WorkspaceEnvironmentSessionKey>()
        if (replacements.hasMonotonicHotPathOmissions) {
            val transitionsByGroup = LinkedHashMap<SessionGroupAggregateKey, MutableList<Pair<RootIndexFacts?, RootIndexFacts>>>()
            for (change in agentChanges) {
                if (change !is FoldedAgentChange.Upsert) continue
                val after = change.durable.toRootIndexFactsOrNull() ?: continue
                val before = change.firstPreviousIndexFacts as? RootIndexFacts
                transitionsByGroup.getOrPut(after.sessionGroupKey) { ArrayList() }.add(before to after)
            }

            for (groupKey in replacements.monotonicSessionGroupKeys) {
                val hasComplete = current.aligned && replayContinuous && groupKey in nextCompleteGroups
                val transitions = transitionsByGroup[groupKey]
                var working = nextSessionGroups[groupKey]
                var appliedOk = hasComplete && working != null && !transitions.isNullOrEmpty()
                if (appliedOk && transitions != null) {
                    for ((before, after) in transitions) {
                        when (val res = WorkspaceAggregateCorrector.applyMonotonicLatestUpdatedAt(working, before, after, true)) {
                            is MonotonicLatestUpdatedAtResult.Applied -> working = res.aggregate
                            MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate -> {
                                appliedOk = false
                                break
                            }
                        }
                    }
                }
                if (appliedOk && working != null) {
                    nextSessionGroups[groupKey] = working
                    nextInvalidatedGroups.remove(groupKey)
                } else {
                    nextInvalidatedGroups.add(groupKey)
                    newlyInvalidatedGroups.add(groupKey)
                }
            }

            for (envKey in replacements.monotonicEnvironmentKeys) {
                val hasComplete = current.aligned && replayContinuous && envKey in nextCompleteEnvs
                val transitions = ArrayList<Pair<RootIndexFacts?, RootIndexFacts>>()
                for ((groupKey, pairs) in transitionsByGroup) {
                    if (groupKey.cwd.environmentId == envKey.environmentId && envKey.filter.matches(groupKey.lifecycleKind)) {
                        transitions.addAll(pairs)
                    }
                }
                var working = nextEnvSessions[envKey]
                var appliedOk = hasComplete && working != null && transitions.isNotEmpty()
                if (appliedOk) {
                    for ((before, after) in transitions) {
                        when (val res = WorkspaceAggregateCorrector.applyMonotonicLatestUpdatedAt(working, before, after, true)) {
                            is MonotonicLatestUpdatedAtResult.Applied -> working = res.aggregate
                            MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate -> {
                                appliedOk = false
                                break
                            }
                        }
                    }
                }
                if (appliedOk && working != null) {
                    nextEnvSessions[envKey] = working
                    nextInvalidatedEnvs.remove(envKey)
                } else {
                    nextInvalidatedEnvs.add(envKey)
                    newlyInvalidatedEnvs.add(envKey)
                }
            }
        }

        return AggregateApplyResult(
            aggregates = current.copy(
                tasksByKey = nextTasks,
                sessionGroupsByKey = nextSessionGroups,
                completeSessionGroupKeys = nextCompleteGroups,
                invalidatedSessionGroupKeys = nextInvalidatedGroups,
                environmentSessionsByKey = nextEnvSessions,
                completeEnvironmentSessionKeys = nextCompleteEnvs,
                invalidatedEnvironmentSessionKeys = nextInvalidatedEnvs,
                subagentParentsById = nextSubagentParents,
                scheduleRootsById = nextScheduleRoots,
                scheduleEnvironmentsById = nextScheduleEnvs,
            ),
            invalidatedSessionGroupKeys = newlyInvalidatedGroups,
            invalidatedEnvironmentSessionKeys = newlyInvalidatedEnvs,
        )
    }

    private data class PartitionBufferStep<ID, K>(
        val coverage: PersonalQueryCoverage<ID, K>?,
        val deltaBuffer: InFlightPageDeltaBuffer<ID, K>?,
        val deferredReply: DeferredPageReply<ID, K>?,
        val revoked: Boolean,
    ) where K : DurableSortKey, K : Comparable<K>

    private fun <ID, K> applyMutationToPartitionAndBuffer(
        queryKey: PersonalQueryKey,
        coverage: PersonalQueryCoverage<ID, K>?,
        deltaBuffer: InFlightPageDeltaBuffer<ID, K>?,
        deferredReply: DeferredPageReply<ID, K>?,
        id: ID,
        sortKey: K?,
        matches: Boolean,
        positions: List<AgentLanePosition>,
        revokedInFlight: MutableMap<PersonalQueryKey, PageReadInvalidationReason>,
    ): PartitionBufferStep<ID, K> where K : DurableSortKey, K : Comparable<K> {
        var nextCov = coverage
        var nextBuf = deltaBuffer
        var nextDef = deferredReply
        var revoked = false

        if (nextCov != null) {
            val out = WorkspaceCoverageBuffer.applyEntityMutationToCoverage(nextCov, id, sortKey, matches)
            nextCov = out.coverage
            val invalidation = out.inFlightReadInvalidated
            if (invalidation != null && nextBuf != null) {
                revokedInFlight[queryKey] = invalidation
                nextBuf = null
                nextDef = null
                revoked = true
            }
        }
        val existingBuf = nextBuf
        if (existingBuf != null) {
            var curBuf: InFlightPageDeltaBuffer<ID, K> = existingBuf
            var curDef = nextDef
            for (pos in positions) {
                val mut = BufferedPartitionMutation(id, sortKey, matches, pos)
                curBuf = curBuf.append(mut)
                curDef = curDef?.copy(deltaBuffer = curDef.deltaBuffer.append(mut))
            }
            nextBuf = curBuf
            nextDef = curDef
        }
        return PartitionBufferStep(nextCov, nextBuf, nextDef, revoked)
    }

    private fun applyDeltaMutationsToCoveragesAndBuffers(
        frame: WorkspaceFrame.Delta,
        removedAgentIdsWithPos: Map<AgentId, AgentLanePosition>,
        upsertedAgentsWithPos: Map<AgentId, Pair<DurableAgentState, AgentLanePosition>>,
        removedScheduleIdsWithPos: Map<Long, AgentLanePosition>,
        upsertedSchedulesWithPos: Map<Long, Pair<ScheduleProjection, AgentLanePosition>>,
        agents: Map<AgentId, WorkspaceAgentRecord>,
        durableAggregates: WorkspaceDurableAggregatesState,
        queryCoverage: MutableMap<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        inFlightReads: MutableMap<PersonalQueryKey, WorkspaceInFlightPageEntry>,
        revokedInFlight: MutableMap<PersonalQueryKey, PageReadInvalidationReason>,
    ) {
        val allKeys = buildSet {
            addAll(queryCoverage.keys)
            addAll(inFlightReads.keys)
        }
        val affectedGroupCwds = lazy(LazyThreadSafetyMode.NONE) { collectAffectedSessionGroupCwds(frame) }

        for (key in allKeys) {
            when (key) {
                is PersonalQueryKey.TasksPartition -> {
                    val part = queryCoverage[key] as? WorkspaceQueryPartitionCoverage.Tasks
                    val slot = inFlightReads[key] as? WorkspaceInFlightPageEntry.Tasks
                    var cov = part?.coverage
                    var buf = slot?.deltaBuffer
                    var def = slot?.deferredReply
                    var keepSlot = slot != null
                    for ((agentId, pos) in removedAgentIdsWithPos) {
                        val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, agentId, null, false, listOf(pos), revokedInFlight)
                        cov = step.coverage
                        buf = step.deltaBuffer
                        def = step.deferredReply
                        if (step.revoked) keepSlot = false
                    }
                    for ((agentId, pair) in upsertedAgentsWithPos) {
                        val (durable, pos) = pair
                        val matches = matchesTasksPartition(durable, key)
                        val sortKey = if (matches) DurableSortKey.UpdatedAtDescAgentKey.fromDurable(durable) else null
                        val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, agentId, sortKey, matches, listOf(pos), revokedInFlight)
                        cov = step.coverage
                        buf = step.deltaBuffer
                        def = step.deferredReply
                        if (step.revoked) keepSlot = false
                    }
                    if (part != null && cov != null) queryCoverage[key] = part.copy(coverage = cov)
                    if (keepSlot && slot != null && buf != null) {
                        inFlightReads[key] = slot.copy(deltaBuffer = buf, deferredReply = def)
                    } else {
                        inFlightReads.remove(key)
                    }
                }
                is PersonalQueryKey.SessionGroupPage -> {
                    val part = queryCoverage[key] as? WorkspaceQueryPartitionCoverage.SessionGroupPage
                    val slot = inFlightReads[key] as? WorkspaceInFlightPageEntry.SessionGroupPage
                    var cov = part?.coverage
                    var buf = slot?.deltaBuffer
                    var def = slot?.deferredReply
                    var keepSlot = slot != null
                    for ((agentId, pos) in removedAgentIdsWithPos) {
                        val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, agentId, null, false, listOf(pos), revokedInFlight)
                        cov = step.coverage
                        buf = step.deltaBuffer
                        def = step.deferredReply
                        if (step.revoked) keepSlot = false
                    }
                    for ((agentId, pair) in upsertedAgentsWithPos) {
                        val (durable, pos) = pair
                        val matches = matchesSessionGroupPage(durable, key)
                        val sortKey = if (matches) DurableSortKey.UpdatedAtDescAgentKey.fromDurable(durable) else null
                        val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, agentId, sortKey, matches, listOf(pos), revokedInFlight)
                        cov = step.coverage
                        buf = step.deltaBuffer
                        def = step.deferredReply
                        if (step.revoked) keepSlot = false
                    }
                    if (part != null && cov != null) queryCoverage[key] = part.copy(coverage = cov)
                    if (keepSlot && slot != null && buf != null) {
                        inFlightReads[key] = slot.copy(deltaBuffer = buf, deferredReply = def)
                    } else {
                        inFlightReads.remove(key)
                    }
                }
                is PersonalQueryKey.SubagentsHistory -> {
                    val part = queryCoverage[key] as? WorkspaceQueryPartitionCoverage.SubagentsHistory
                    val slot = inFlightReads[key] as? WorkspaceInFlightPageEntry.SubagentsHistory
                    if (key.parentAgentId in removedAgentIdsWithPos) {
                        queryCoverage.remove(key)
                        if (slot != null) {
                            inFlightReads.remove(key)
                            revokedInFlight[key] = PageReadInvalidationReason.BindingOrKeyChanged
                        }
                    } else {
                        var cov = part?.coverage
                        var buf = slot?.deltaBuffer
                        var def = slot?.deferredReply
                        var keepSlot = slot != null
                        for ((agentId, pos) in removedAgentIdsWithPos) {
                            val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, agentId, null, false, listOf(pos), revokedInFlight)
                            cov = step.coverage
                            buf = step.deltaBuffer
                            def = step.deferredReply
                            if (step.revoked) keepSlot = false
                        }
                        for ((agentId, pair) in upsertedAgentsWithPos) {
                            val (durable, pos) = pair
                            val matches = durable.identity.parentAgentId == key.parentAgentId
                            val sortKey = if (matches) DurableSortKey.ActivityAtDescAgentKey.fromDurable(durable) else null
                            val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, agentId, sortKey, matches, listOf(pos), revokedInFlight)
                            cov = step.coverage
                            buf = step.deltaBuffer
                            def = step.deferredReply
                            if (step.revoked) keepSlot = false
                        }
                        if (part != null && cov != null) queryCoverage[key] = part.copy(coverage = cov)
                        if (keepSlot && slot != null && buf != null) {
                            inFlightReads[key] = slot.copy(deltaBuffer = buf, deferredReply = def)
                        } else {
                            inFlightReads.remove(key)
                        }
                    }
                }
                is PersonalQueryKey.Schedules -> {
                    val part = queryCoverage[key] as? WorkspaceQueryPartitionCoverage.Schedules
                    val slot = inFlightReads[key] as? WorkspaceInFlightPageEntry.Schedules
                    var cov = part?.coverage
                    var buf = slot?.deltaBuffer
                    var def = slot?.deferredReply
                    var keepSlot = slot != null
                    for ((scheduleId, pos) in removedScheduleIdsWithPos) {
                        val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, scheduleId, null, false, listOf(pos), revokedInFlight)
                        cov = step.coverage
                        buf = step.deltaBuffer
                        def = step.deferredReply
                        if (step.revoked) keepSlot = false
                    }
                    for ((scheduleId, pair) in upsertedSchedulesWithPos) {
                        val (schedule, pos) = pair
                        val matchEval = matchesSchedulesPartition(schedule, key, agents, durableAggregates)
                        if (matchEval == null) {
                            buf = buf?.markDiscontinuous()
                            def = def?.copy(deltaBuffer = def.deltaBuffer.markDiscontinuous())
                        } else {
                            val sortKey = if (matchEval) DurableSortKey.ScheduleIdAscKey(schedule.scheduleId) else null
                            val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, scheduleId, sortKey, matchEval, listOf(pos), revokedInFlight)
                            cov = step.coverage
                            buf = step.deltaBuffer
                            def = step.deferredReply
                            if (step.revoked) keepSlot = false
                        }
                    }
                    if (part != null && cov != null) queryCoverage[key] = part.copy(coverage = cov)
                    if (keepSlot && slot != null && buf != null) {
                        inFlightReads[key] = slot.copy(deltaBuffer = buf, deferredReply = def)
                    } else {
                        inFlightReads.remove(key)
                    }
                }
                is PersonalQueryKey.SessionGroups -> {
                    val cwds = affectedGroupCwds.value
                    if (cwds.isEmpty()) continue
                    val part = queryCoverage[key] as? WorkspaceQueryPartitionCoverage.SessionGroups
                    val slot = inFlightReads[key] as? WorkspaceInFlightPageEntry.SessionGroups
                    var cov = part?.coverage
                    var buf = slot?.deltaBuffer
                    var def = slot?.deferredReply
                    var keepSlot = slot != null
                    for ((cwd, positions) in cwds) {
                        val envMatches = key.environmentId == null || key.environmentId == cwd.environmentId
                        val combined = combineDurableSessionGroupForFilter(cwd, key.filter, durableAggregates.sessionGroupsByKey)
                        val matches = envMatches && combined.total > 0L
                        val sortKey = if (matches) DurableSortKey.SessionGroupHeadKey(combined.latestUpdatedAt, cwd) else null
                        val step = applyMutationToPartitionAndBuffer(key, cov, buf, def, cwd, sortKey, matches, positions, revokedInFlight)
                        cov = step.coverage
                        buf = step.deltaBuffer
                        def = step.deferredReply
                        if (step.revoked) keepSlot = false
                    }
                    if (part != null && cov != null) queryCoverage[key] = part.copy(coverage = cov)
                    if (keepSlot && slot != null && buf != null) {
                        inFlightReads[key] = slot.copy(deltaBuffer = buf, deferredReply = def)
                    } else {
                        inFlightReads.remove(key)
                    }
                }
            }
        }
    }

    private fun evaluateInFlightAndDeferredReads(
        owner: ProjectionOwner,
        currentWatermark: AgentWatermark,
        currentCursor: ObservationCursor,
        currentBindingToken: Long,
        localMutationEpoch: LocalMutationEpoch,
        liveDiscoveryConfirmed: Boolean,
        unconfirmedAgentIds: Set<AgentId>,
        barriers: Map<DeletionBarrierTarget, DeletionBarrier>,
        agents: MutableMap<AgentId, WorkspaceAgentRecord>,
        activeSet: Set<AgentId>,
        schedules: MutableMap<Long, ScheduleProjection>,
        durableAggregates: WorkspaceDurableAggregatesState,
        queryCoverage: MutableMap<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        inFlightReads: MutableMap<PersonalQueryKey, WorkspaceInFlightPageEntry>,
        revokedInFlight: MutableMap<PersonalQueryKey, PageReadInvalidationReason>,
        appliedDeferred: MutableSet<PersonalQueryKey>,
    ): WorkspaceDurableAggregatesState? {
        var nextAggregates = durableAggregates
        for ((key, slot) in inFlightReads.entries.toList()) {
            when (slot) {
                is WorkspaceInFlightPageEntry.Tasks -> {
                    val existing = (queryCoverage[key] as? WorkspaceQueryPartitionCoverage.Tasks)?.coverage
                    val deferred = slot.deferredReply
                    if (deferred != null) {
                        val applied = evaluateDeferredAgentSlot(
                            owner, deferred, slot.deferredAgentReads, slot.maxEntries, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            liveDiscoveryConfirmed, unconfirmedAgentIds, barriers, agents, activeSet,
                            key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                        if (applied is DeferredEvalResult.Conflict) return null
                        if (applied is DeferredEvalResult.Applied) {
                            queryCoverage[key] = WorkspaceQueryPartitionCoverage.Tasks(
                                coverage = applied.coverage,
                                retention = slot.pendingRetention ?: queryCoverage[key]?.retention ?: CatalogPartitionRetention(),
                                prefixComplete = true,
                            )
                            inFlightReads.remove(key)
                            appliedDeferred.add(key)
                        }
                    } else {
                        evaluateActiveSlotAuthority(
                            slot.read, slot.deltaBuffer.continuous, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            barriers, key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                    }
                }
                is WorkspaceInFlightPageEntry.SessionGroupPage -> {
                    val existing = (queryCoverage[key] as? WorkspaceQueryPartitionCoverage.SessionGroupPage)?.coverage
                    val deferred = slot.deferredReply
                    if (deferred != null) {
                        val applied = evaluateDeferredAgentSlot(
                            owner, deferred, slot.deferredAgentReads, slot.maxEntries, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            liveDiscoveryConfirmed, unconfirmedAgentIds, barriers, agents, activeSet,
                            key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                        if (applied is DeferredEvalResult.Conflict) return null
                        if (applied is DeferredEvalResult.Applied) {
                            queryCoverage[key] = WorkspaceQueryPartitionCoverage.SessionGroupPage(
                                coverage = applied.coverage,
                                retention = slot.pendingRetention ?: queryCoverage[key]?.retention ?: CatalogPartitionRetention(),
                                prefixComplete = true,
                            )
                            inFlightReads.remove(key)
                            appliedDeferred.add(key)
                        }
                    } else {
                        evaluateActiveSlotAuthority(
                            slot.read, slot.deltaBuffer.continuous, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            barriers, key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                    }
                }
                is WorkspaceInFlightPageEntry.SubagentsHistory -> {
                    val existing = (queryCoverage[key] as? WorkspaceQueryPartitionCoverage.SubagentsHistory)?.coverage
                    val deferred = slot.deferredReply
                    if (deferred != null) {
                        val applied = evaluateDeferredAgentSlot(
                            owner, deferred, slot.deferredAgentReads, slot.maxEntries, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            liveDiscoveryConfirmed, unconfirmedAgentIds, barriers, agents, activeSet,
                            key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                        if (applied is DeferredEvalResult.Conflict) return null
                        if (applied is DeferredEvalResult.Applied) {
                            queryCoverage[key] = WorkspaceQueryPartitionCoverage.SubagentsHistory(
                                coverage = applied.coverage,
                                retention = slot.pendingRetention ?: queryCoverage[key]?.retention ?: CatalogPartitionRetention(),
                                prefixComplete = true,
                            )
                            inFlightReads.remove(key)
                            appliedDeferred.add(key)
                        }
                    } else {
                        evaluateActiveSlotAuthority(
                            slot.read, slot.deltaBuffer.continuous, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            barriers, key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                    }
                }
                is WorkspaceInFlightPageEntry.SessionGroups -> {
                    val existing = (queryCoverage[key] as? WorkspaceQueryPartitionCoverage.SessionGroups)?.coverage
                    val deferred = slot.deferredReply
                    if (deferred != null) {
                        when (
                            val decision = WorkspaceCoverageBuffer.evaluateDeferredPageReply(
                                deferred = deferred,
                                currentWatermark = currentWatermark,
                                currentBindingToken = currentBindingToken,
                                deletionBarriers = barriers.values,
                                localMutationEpoch = localMutationEpoch,
                                currentCursor = currentCursor,
                                currentQueryKey = key,
                                currentSegment = existing?.segment ?: slot.read.segment,
                                currentTailEntry = existing?.tailEntry,
                            )
                        ) {
                            is PageReadAuthorityDecision.Revoked -> {
                                inFlightReads.remove(key)
                                queryCoverage[key]?.let { queryCoverage[key] = clearInFlightReadMarker(it) }
                                revokedInFlight[key] = decision.reason
                            }
                            is PageReadAuthorityDecision.DeferUntilCovered -> Unit
                            is PageReadAuthorityDecision.ReadyToApply -> {
                                val applied = applySessionGroupsPageCoverage(
                                    existingCoverage = existing,
                                    read = deferred.read,
                                    entries = deferred.incomingEntries,
                                    nextPageInfo = deferred.nextPageInfo,
                                    pageCut = deferred.pageCut,
                                    deltaBuffer = deferred.deltaBuffer,
                                    maxEntries = slot.maxEntries,
                                )
                                queryCoverage[key] = WorkspaceQueryPartitionCoverage.SessionGroups(
                                    coverage = applied,
                                    retention = slot.pendingRetention ?: queryCoverage[key]?.retention ?: CatalogPartitionRetention(),
                                    prefixComplete = true,
                                )
                                nextAggregates = mergeHydratedGroupAggregates(nextAggregates, slot.deferredGroupAggregates)
                                inFlightReads.remove(key)
                                appliedDeferred.add(key)
                            }
                        }
                    } else {
                        evaluateActiveSlotAuthority(
                            slot.read, slot.deltaBuffer.continuous, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            barriers, key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                    }
                }
                is WorkspaceInFlightPageEntry.Schedules -> {
                    val existing = (queryCoverage[key] as? WorkspaceQueryPartitionCoverage.Schedules)?.coverage
                    val deferred = slot.deferredReply
                    if (deferred != null) {
                        when (
                            val decision = WorkspaceCoverageBuffer.evaluateDeferredPageReply(
                                deferred = deferred,
                                currentWatermark = currentWatermark,
                                currentBindingToken = currentBindingToken,
                                deletionBarriers = barriers.values,
                                localMutationEpoch = localMutationEpoch,
                                currentCursor = currentCursor,
                                currentQueryKey = key,
                                currentSegment = existing?.segment ?: slot.read.segment,
                                currentTailEntry = existing?.tailEntry,
                            )
                        ) {
                            is PageReadAuthorityDecision.Revoked -> {
                                inFlightReads.remove(key)
                                queryCoverage[key]?.let { queryCoverage[key] = clearInFlightReadMarker(it) }
                                revokedInFlight[key] = decision.reason
                            }
                            is PageReadAuthorityDecision.DeferUntilCovered -> Unit
                            is PageReadAuthorityDecision.ReadyToApply -> {
                                val applied = applySchedulePageReplyAtomically(
                                    owner = owner,
                                    existingCoverage = existing,
                                    read = deferred.read,
                                    incomingEntries = deferred.incomingEntries,
                                    schedulesMap = slot.deferredSchedules,
                                    rootReads = slot.deferredRootReads,
                                    nextPageInfo = deferred.nextPageInfo,
                                    pageCut = deferred.pageCut,
                                    deltaBuffer = deferred.deltaBuffer,
                                    maxEntries = slot.maxEntries,
                                    liveDiscoveryConfirmed = liveDiscoveryConfirmed,
                                    unconfirmedAgentIds = unconfirmedAgentIds,
                                    barriers = barriers.values,
                                    agents = agents,
                                    activeSet = activeSet,
                                    schedules = schedules,
                                ) ?: return null
                                queryCoverage[key] = WorkspaceQueryPartitionCoverage.Schedules(
                                    coverage = applied,
                                    retention = slot.pendingRetention ?: queryCoverage[key]?.retention ?: CatalogPartitionRetention(),
                                    prefixComplete = true,
                                )
                                inFlightReads.remove(key)
                                appliedDeferred.add(key)
                            }
                        }
                    } else {
                        evaluateActiveSlotAuthority(
                            slot.read, slot.deltaBuffer.continuous, existing,
                            currentWatermark, currentCursor, currentBindingToken, localMutationEpoch,
                            barriers, key, queryCoverage, inFlightReads, revokedInFlight,
                        )
                    }
                }
            }
        }
        return nextAggregates
    }

    private sealed interface DeferredEvalResult<K> where K : DurableSortKey, K : Comparable<K> {
        data class Applied<K>(val coverage: PersonalQueryCoverage<AgentId, K>) : DeferredEvalResult<K>
            where K : DurableSortKey, K : Comparable<K>
        class PendingOrRevoked<K> : DeferredEvalResult<K> where K : DurableSortKey, K : Comparable<K>
        class Conflict<K> : DeferredEvalResult<K> where K : DurableSortKey, K : Comparable<K>
    }

    private fun <K> evaluateDeferredAgentSlot(
        owner: ProjectionOwner,
        deferred: DeferredPageReply<AgentId, K>,
        deferredReads: Map<AgentId, AgentRead>,
        maxEntries: Int,
        existing: PersonalQueryCoverage<AgentId, K>?,
        currentWatermark: AgentWatermark,
        currentCursor: ObservationCursor,
        currentBindingToken: Long,
        localMutationEpoch: LocalMutationEpoch,
        liveDiscoveryConfirmed: Boolean,
        unconfirmedAgentIds: Set<AgentId>,
        barriers: Map<DeletionBarrierTarget, DeletionBarrier>,
        agents: MutableMap<AgentId, WorkspaceAgentRecord>,
        activeSet: Set<AgentId>,
        key: PersonalQueryKey,
        queryCoverage: MutableMap<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        inFlightReads: MutableMap<PersonalQueryKey, WorkspaceInFlightPageEntry>,
        revokedInFlight: MutableMap<PersonalQueryKey, PageReadInvalidationReason>,
    ): DeferredEvalResult<K> where K : DurableSortKey, K : Comparable<K> {
        return when (
            val decision = WorkspaceCoverageBuffer.evaluateDeferredPageReply(
                deferred = deferred,
                currentWatermark = currentWatermark,
                currentBindingToken = currentBindingToken,
                deletionBarriers = barriers.values,
                localMutationEpoch = localMutationEpoch,
                currentCursor = currentCursor,
                currentQueryKey = key,
                currentSegment = existing?.segment ?: deferred.read.segment,
                currentTailEntry = existing?.tailEntry,
            )
        ) {
            is PageReadAuthorityDecision.Revoked -> {
                inFlightReads.remove(key)
                queryCoverage[key]?.let { queryCoverage[key] = clearInFlightReadMarker(it) }
                revokedInFlight[key] = decision.reason
                DeferredEvalResult.PendingOrRevoked()
            }
            is PageReadAuthorityDecision.DeferUntilCovered -> DeferredEvalResult.PendingOrRevoked()
            is PageReadAuthorityDecision.ReadyToApply -> {
                val applied = applyAgentPageReplyAtomically(
                    owner = owner,
                    existingCoverage = existing,
                    read = deferred.read,
                    incomingEntries = deferred.incomingEntries,
                    agentReads = deferredReads,
                    nextPageInfo = deferred.nextPageInfo,
                    pageCut = deferred.pageCut,
                    deltaBuffer = deferred.deltaBuffer,
                    maxEntries = maxEntries,
                    liveDiscoveryConfirmed = liveDiscoveryConfirmed,
                    unconfirmedAgentIds = unconfirmedAgentIds,
                    barriers = barriers.values,
                    agents = agents,
                    activeSet = activeSet,
                ) ?: return DeferredEvalResult.Conflict()
                DeferredEvalResult.Applied(applied)
            }
        }
    }

    private fun <ID, K> evaluateActiveSlotAuthority(
        read: InFlightPageRead<ID, K>,
        bufferContinuous: Boolean,
        existing: PersonalQueryCoverage<ID, K>?,
        currentWatermark: AgentWatermark,
        currentCursor: ObservationCursor,
        currentBindingToken: Long,
        localMutationEpoch: LocalMutationEpoch,
        barriers: Map<DeletionBarrierTarget, DeletionBarrier>,
        key: PersonalQueryKey,
        queryCoverage: MutableMap<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        inFlightReads: MutableMap<PersonalQueryKey, WorkspaceInFlightPageEntry>,
        revokedInFlight: MutableMap<PersonalQueryKey, PageReadInvalidationReason>,
    ) where K : DurableSortKey, K : Comparable<K> {
        val decision = WorkspaceCoverageBuffer.evaluateInFlightPageAuthority(
            read = read,
            currentWatermark = currentWatermark,
            currentBindingToken = currentBindingToken,
            deletionBarriers = barriers.values,
            localMutationEpoch = localMutationEpoch,
            pageCut = read.registration.minWatermark,
            currentCursor = currentCursor,
            currentQueryKey = key,
            currentSegment = existing?.segment ?: read.segment,
            currentTailEntry = existing?.tailEntry,
            bufferContinuous = bufferContinuous,
        )
        if (decision is PageReadAuthorityDecision.Revoked) {
            inFlightReads.remove(key)
            queryCoverage[key]?.let { queryCoverage[key] = clearInFlightReadMarker(it) }
            revokedInFlight[key] = decision.reason
        }
    }

    private fun applySessionGroupsPageCoverage(
        existingCoverage: PersonalQueryCoverage<AgentCwd, DurableSortKey.SessionGroupHeadKey>?,
        read: InFlightPageRead<AgentCwd, DurableSortKey.SessionGroupHeadKey>,
        entries: List<QueryPrefixEntry<AgentCwd, DurableSortKey.SessionGroupHeadKey>>,
        nextPageInfo: QueryPageInfo<DurableSortKey.SessionGroupHeadKey>,
        pageCut: AgentWatermark,
        deltaBuffer: InFlightPageDeltaBuffer<AgentCwd, DurableSortKey.SessionGroupHeadKey>,
        maxEntries: Int,
    ): PersonalQueryCoverage<AgentCwd, DurableSortKey.SessionGroupHeadKey> {
        val base = existingCoverage ?: PersonalQueryCoverage(
            queryKey = read.queryKey,
            segment = read.segment,
            entries = emptyList(),
            pageInfo = QueryPageInfo(hasMore = true, tailKeyInclusive = null, requestedLimit = nextPageInfo.requestedLimit),
            cut = pageCut,
            bindingToken = read.registration.bindingToken,
            maxEntries = maxEntries,
            inFlightRead = null,
        )
        val merged = WorkspaceCoverageBuffer.mergePageIntoCoverage(
            coverage = base,
            incomingEntries = entries,
            nextPageInfo = nextPageInfo,
            pageCut = pageCut,
            replaceExistingPrefix = !read.isAnchorContinuation,
        ).coverage
        return WorkspaceCoverageBuffer.replayBufferedMutationsAfterCut(merged, deltaBuffer, pageCut)
    }

    private fun <K> applyAgentPageReplyAtomically(
        owner: ProjectionOwner,
        existingCoverage: PersonalQueryCoverage<AgentId, K>?,
        read: InFlightPageRead<AgentId, K>,
        incomingEntries: List<QueryPrefixEntry<AgentId, K>>,
        agentReads: Map<AgentId, AgentRead>,
        nextPageInfo: QueryPageInfo<K>,
        pageCut: AgentWatermark,
        deltaBuffer: InFlightPageDeltaBuffer<AgentId, K>,
        maxEntries: Int,
        liveDiscoveryConfirmed: Boolean,
        unconfirmedAgentIds: Set<AgentId>,
        barriers: Collection<DeletionBarrier>,
        agents: MutableMap<AgentId, WorkspaceAgentRecord>,
        activeSet: Set<AgentId>,
    ): PersonalQueryCoverage<AgentId, K>? where K : DurableSortKey, K : Comparable<K> {
        val blockedIds = HashSet<AgentId>()
        for ((agentId, agentRead) in agentReads) {
            if (agentRead.identity.owner != owner || agentRead.identity.agentId != agentId) return null
            if (isBlockedByDeletionBarriers(barriers, agentRead.identity)) {
                blockedIds.add(agentId)
                continue
            }
            val merged = mergeDurableAndResolveColdLive(
                existing = agents[agentId],
                read = agentRead,
                isActive = agentId in activeSet,
                liveDiscoveryConfirmed = liveDiscoveryConfirmed && agentId !in unconfirmedAgentIds,
            ) ?: return null
            agents[agentId] = merged
        }
        val filteredEntries = incomingEntries.filter { entry ->
            if (entry.id in blockedIds) return@filter false
            val existingIdentity = agents[entry.id]?.identity
            if (existingIdentity != null) {
                !isBlockedByDeletionBarriers(barriers, existingIdentity)
            } else {
                barriers.none { b ->
                    when (val target = b.target) {
                        is DeletionBarrierTarget.Agent -> target.agentId == entry.id
                        is DeletionBarrierTarget.Tree -> target.rootAgentId == entry.id
                    }
                }
            }
        }
        val base = existingCoverage ?: PersonalQueryCoverage(
            queryKey = read.queryKey,
            segment = read.segment,
            entries = emptyList(),
            pageInfo = QueryPageInfo(hasMore = true, tailKeyInclusive = null, requestedLimit = nextPageInfo.requestedLimit),
            cut = pageCut,
            bindingToken = read.registration.bindingToken,
            maxEntries = maxEntries,
            inFlightRead = null,
        )
        val merged = WorkspaceCoverageBuffer.mergePageIntoCoverage(
            coverage = base,
            incomingEntries = filteredEntries,
            nextPageInfo = nextPageInfo,
            pageCut = pageCut,
            replaceExistingPrefix = !read.isAnchorContinuation,
        ).coverage
        return WorkspaceCoverageBuffer.replayBufferedMutationsAfterCut(merged, deltaBuffer, pageCut)
    }

    private fun applySchedulePageReplyAtomically(
        owner: ProjectionOwner,
        existingCoverage: PersonalQueryCoverage<Long, DurableSortKey.ScheduleIdAscKey>?,
        read: InFlightPageRead<Long, DurableSortKey.ScheduleIdAscKey>,
        incomingEntries: List<QueryPrefixEntry<Long, DurableSortKey.ScheduleIdAscKey>>,
        schedulesMap: Map<Long, ScheduleProjection>,
        rootReads: Map<AgentId, AgentRead>,
        nextPageInfo: QueryPageInfo<DurableSortKey.ScheduleIdAscKey>,
        pageCut: AgentWatermark,
        deltaBuffer: InFlightPageDeltaBuffer<Long, DurableSortKey.ScheduleIdAscKey>,
        maxEntries: Int,
        liveDiscoveryConfirmed: Boolean,
        unconfirmedAgentIds: Set<AgentId>,
        barriers: Collection<DeletionBarrier>,
        agents: MutableMap<AgentId, WorkspaceAgentRecord>,
        activeSet: Set<AgentId>,
        schedules: MutableMap<Long, ScheduleProjection>,
    ): PersonalQueryCoverage<Long, DurableSortKey.ScheduleIdAscKey>? {
        for ((rootId, rootRead) in rootReads) {
            if (rootRead.identity.owner != owner || rootRead.identity.agentId != rootId) return null
            if (isBlockedByDeletionBarriers(barriers, rootRead.identity)) continue
            val merged = mergeDurableAndResolveColdLive(
                existing = agents[rootId],
                read = rootRead,
                isActive = rootId in activeSet,
                liveDiscoveryConfirmed = liveDiscoveryConfirmed && rootId !in unconfirmedAgentIds,
            ) ?: return null
            agents[rootId] = merged
        }
        val blockedScheduleIds = HashSet<Long>()
        for ((scheduleId, schedule) in schedulesMap) {
            if (schedule.scheduleId != scheduleId) return null
            if (barriers.any { it.target.matchesRootTree(schedule.rootAgentId) }) {
                blockedScheduleIds.add(scheduleId)
                continue
            }
            val merged = mergeScheduleProjection(schedules[scheduleId], schedule) ?: return null
            schedules[scheduleId] = merged
        }
        val filteredEntries = incomingEntries.filter { it.id !in blockedScheduleIds }
        val base = existingCoverage ?: PersonalQueryCoverage(
            queryKey = read.queryKey,
            segment = read.segment,
            entries = emptyList(),
            pageInfo = QueryPageInfo(hasMore = true, tailKeyInclusive = null, requestedLimit = nextPageInfo.requestedLimit),
            cut = pageCut,
            bindingToken = read.registration.bindingToken,
            maxEntries = maxEntries,
            inFlightRead = null,
        )
        val merged = WorkspaceCoverageBuffer.mergePageIntoCoverage(
            coverage = base,
            incomingEntries = filteredEntries,
            nextPageInfo = nextPageInfo,
            pageCut = pageCut,
            replaceExistingPrefix = !read.isAnchorContinuation,
        ).coverage
        return WorkspaceCoverageBuffer.replayBufferedMutationsAfterCut(merged, deltaBuffer, pageCut)
    }

    private data class BarrierReclaimOutcome(
        val retainedMap: Map<DeletionBarrierTarget, DeletionBarrier>,
        val reclaimedTargets: Set<DeletionBarrierTarget>,
    )

    private fun evaluateBarrierReclamation(
        barriers: Map<DeletionBarrierTarget, DeletionBarrier>,
        workspaceWatermark: AgentWatermark,
        replayContinuous: Boolean,
        oldBindingsRevokedAndBaselineReplaced: Boolean,
        agents: Map<AgentId, WorkspaceAgentRecord>,
        activeSet: Set<AgentId>,
        schedules: Map<Long, ScheduleProjection>,
        queryCoverage: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        detailCoverage: Map<AgentId, WorkspaceDetailCoverageEntry>,
        tabs: Map<String, WorkspaceTabEntry>,
        inFlightPageReads: Map<PersonalQueryKey, WorkspaceInFlightPageEntry>,
    ): BarrierReclaimOutcome {
        if (barriers.isEmpty()) return BarrierReclaimOutcome(emptyMap(), emptySet())
        val context = DeletionBarrierReclaimContext(
            workspaceWatermark = workspaceWatermark,
            replayContinuous = replayContinuous,
            oldBindingsRevokedAndBaselineReplaced = oldBindingsRevokedAndBaselineReplaced,
            activeInFlightReadEpochs = inFlightPageReads.values.map { it.localMutationEpoch },
            hasRemainingOldReferences = false,
        )
        val result = reclaimDeletionBarriers(
            barriers = barriers.values,
            context = context,
            hasRemainingOldReferencesFor = { target ->
                val barrier = barriers[target]
                val hasPreDeletionInFlight = barrier?.deletedAt?.let { deletedPos ->
                    inFlightPageReads.values.any { slot -> !slot.minWatermark.coversPosition(deletedPos) }
                } ?: false
                hasPreDeletionInFlight || hasRemainingOldReferences(
                    target, agents, activeSet, schedules, queryCoverage, detailCoverage, tabs,
                )
            },
        )
        val retained = LinkedHashMap<DeletionBarrierTarget, DeletionBarrier>(result.retained.size)
        for (b in result.retained) retained[b.target] = b
        return BarrierReclaimOutcome(retained, result.reclaimed.mapTo(LinkedHashSet(result.reclaimed.size)) { it.target })
    }

    private fun hasRemainingOldReferences(
        target: DeletionBarrierTarget,
        agents: Map<AgentId, WorkspaceAgentRecord>,
        activeSet: Set<AgentId>,
        schedules: Map<Long, ScheduleProjection>,
        queryCoverage: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        detailCoverage: Map<AgentId, WorkspaceDetailCoverageEntry>,
        tabs: Map<String, WorkspaceTabEntry>,
    ): Boolean {
        if (agents.values.any { target.matchesIdentity(it.identity) }) return true
        if (activeSet.any { id -> target.matchesAgentIdHeuristic(id, agents[id]?.identity) }) return true
        if (schedules.values.any { target.matchesRootTree(it.rootAgentId) }) return true
        if (detailCoverage.keys.any { id -> target.matchesAgentIdHeuristic(id, agents[id]?.identity) }) return true
        if (tabs.values.any { tab ->
                tab.scope == WorkspaceTabScope.Personal &&
                    tab.status != WorkspaceTabLoadStatus.Missing &&
                    target.matchesAgentIdHeuristic(tab.agentId, agents[tab.agentId]?.identity)
            }
        ) return true
        for (part in queryCoverage.values) {
            when (part) {
                is WorkspaceQueryPartitionCoverage.Tasks ->
                    if (part.coverage.entries.any { target.matchesAgentIdHeuristic(it.id, agents[it.id]?.identity) }) return true
                is WorkspaceQueryPartitionCoverage.SessionGroupPage ->
                    if (part.coverage.entries.any { target.matchesAgentIdHeuristic(it.id, agents[it.id]?.identity) }) return true
                is WorkspaceQueryPartitionCoverage.SubagentsHistory -> {
                    if (target.matchesAgentIdHeuristic(part.queryKey.parentAgentId, agents[part.queryKey.parentAgentId]?.identity)) return true
                    if (part.coverage.entries.any { target.matchesAgentIdHeuristic(it.id, agents[it.id]?.identity) }) return true
                }
                is WorkspaceQueryPartitionCoverage.Schedules ->
                    if (part.coverage.entries.any { entry ->
                            val schedule = schedules[entry.id]
                            schedule != null && target.matchesRootTree(schedule.rootAgentId)
                        }
                    ) return true
                is WorkspaceQueryPartitionCoverage.SessionGroups -> Unit
            }
        }
        return false
    }

    private fun DeletionBarrierTarget.matchesAgentIdHeuristic(
        agentId: AgentId,
        knownIdentity: AgentIdentity?,
    ): Boolean = if (knownIdentity != null) {
        matchesIdentity(knownIdentity)
    } else {
        when (this) {
            is DeletionBarrierTarget.Agent -> this.agentId == agentId
            is DeletionBarrierTarget.Tree -> this.rootAgentId == agentId
        }
    }

    private fun matchesTasksPartition(durable: DurableAgentState, key: PersonalQueryKey.TasksPartition): Boolean {
        val lifecycle = durable.lifecycle ?: return false
        if (durable.durableTaskBucket() != key.bucket) return false
        if (!key.filter.matches(lifecycle.kind)) return false
        return key.environmentId == null || durable.cwd.environmentId == key.environmentId
    }

    private fun matchesSessionGroupPage(durable: DurableAgentState, key: PersonalQueryKey.SessionGroupPage): Boolean {
        val lifecycle = durable.lifecycle ?: return false
        return durable.cwd == key.cwd && key.filter.matches(lifecycle.kind)
    }

    private fun matchesSchedulesPartition(
        schedule: ScheduleProjection,
        key: PersonalQueryKey.Schedules,
        agents: Map<AgentId, WorkspaceAgentRecord>,
        durableAggregates: WorkspaceDurableAggregatesState,
    ): Boolean? {
        if (key.rootAgentId != null && schedule.rootAgentId != key.rootAgentId) return false
        val envFilter = key.environmentId ?: return true
        val rootEnv = agents[schedule.rootAgentId]?.durable?.cwd?.environmentId
            ?: durableAggregates.scheduleRootsById[schedule.rootAgentId]?.rootState?.environmentId
            ?: return null
        return rootEnv == envFilter
    }

    private fun collectAffectedSessionGroupCwds(frame: WorkspaceFrame.Delta): Map<AgentCwd, List<AgentLanePosition>> {
        val result = LinkedHashMap<AgentCwd, MutableList<AgentLanePosition>>()
        for (change in frame.agentChanges) {
            when (change) {
                is FoldedAgentChange.Upsert -> {
                    (change.firstPreviousIndexFacts as? RootIndexFacts)?.cwd?.let {
                        result.getOrPut(it) { ArrayList() }.add(change.lastPosition)
                    }
                    change.durable.toRootIndexFactsOrNull()?.cwd?.let {
                        result.getOrPut(it) { ArrayList() }.add(change.lastPosition)
                    }
                }
                is FoldedAgentChange.Removed -> {
                    (change.firstPreviousIndexFacts as? RootIndexFacts)?.cwd?.let {
                        result.getOrPut(it) { ArrayList() }.add(change.lastPosition)
                    }
                }
                is FoldedAgentChange.TurnBindingOnly -> Unit
            }
        }
        for (treeRemoval in frame.treeRemovals) {
            treeRemoval.firstPreviousRootIndexFacts?.cwd?.let {
                result.getOrPut(it) { ArrayList() }.add(treeRemoval.lastPosition)
            }
        }
        for (replacement in frame.durableAggregateReplacements.sessionGroups) {
            result.getOrPut(replacement.key.cwd) { ArrayList() }
        }
        for (key in frame.durableAggregateReplacements.monotonicSessionGroupKeys) {
            result.getOrPut(key.cwd) { ArrayList() }
        }
        return result
    }

    private fun combineDurableSessionGroupForFilter(
        cwd: AgentCwd,
        filter: RootLifecycleFilter,
        groupsByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
    ): DurableSessionGroupAggregate {
        var total = 0L
        var awaits = 0L
        var errors = 0L
        var latest: Instant? = null
        for (kind in SessionLifecycleKind.entries) {
            if (!filter.matches(kind)) continue
            val agg = groupsByKey[SessionGroupAggregateKey(cwd, kind)] ?: continue
            total += agg.total
            awaits += agg.durableAwaitCount
            errors += agg.durableErrorCount
            val candidate = agg.latestUpdatedAt
            if (candidate != null && (latest == null || candidate > latest)) latest = candidate
        }
        return DurableSessionGroupAggregate(
            total = total,
            durableAwaitCount = awaits,
            durableErrorCount = errors,
            latestUpdatedAt = if (total == 0L) null else latest,
        )
    }

    private fun extractAgentCoverages(
        queryCoverage: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
    ): Map<PersonalQueryKey, PersonalQueryCoverage<AgentId, *>> = buildMap {
        for ((key, part) in queryCoverage) {
            when (part) {
                is WorkspaceQueryPartitionCoverage.Tasks -> put(key, part.coverage)
                is WorkspaceQueryPartitionCoverage.SessionGroupPage -> put(key, part.coverage)
                is WorkspaceQueryPartitionCoverage.SubagentsHistory -> put(key, part.coverage)
                is WorkspaceQueryPartitionCoverage.SessionGroups,
                is WorkspaceQueryPartitionCoverage.Schedules,
                -> Unit
            }
        }
    }

    private fun extractRetentionMap(
        queryCoverage: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
    ): Map<PersonalQueryKey, CatalogPartitionRetention> = queryCoverage.mapValues { (_, part) -> part.retention }

    @Suppress("UNCHECKED_CAST")
    private fun mergeBudgetResultIntoCoverages(
        original: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
        budgetResult: WorkspaceCatalogBudgetResult,
    ): Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage> {
        val next = LinkedHashMap<PersonalQueryKey, WorkspaceQueryPartitionCoverage>(original.size)
        for ((key, part) in original) {
            if (key in budgetResult.releasedPartitions) continue
            val updated = budgetResult.coverages[key]
            next[key] = when (part) {
                is WorkspaceQueryPartitionCoverage.Tasks ->
                    if (updated != null) part.copy(coverage = updated as PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>) else part
                is WorkspaceQueryPartitionCoverage.SessionGroupPage ->
                    if (updated != null) part.copy(coverage = updated as PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>) else part
                is WorkspaceQueryPartitionCoverage.SubagentsHistory ->
                    if (updated != null) part.copy(coverage = updated as PersonalQueryCoverage<AgentId, DurableSortKey.ActivityAtDescAgentKey>) else part
                is WorkspaceQueryPartitionCoverage.SessionGroups,
                is WorkspaceQueryPartitionCoverage.Schedules,
                -> part
            }
        }
        return next
    }

    private fun clearInFlightReadMarkers(
        coverages: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage>,
    ): Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage> = coverages.mapValues { (_, part) -> clearInFlightReadMarker(part) }

    private fun clearInFlightReadMarker(part: WorkspaceQueryPartitionCoverage): WorkspaceQueryPartitionCoverage = when (part) {
        is WorkspaceQueryPartitionCoverage.Tasks -> part.copy(coverage = part.coverage.copy(inFlightRead = null))
        is WorkspaceQueryPartitionCoverage.SessionGroups -> part.copy(coverage = part.coverage.copy(inFlightRead = null))
        is WorkspaceQueryPartitionCoverage.SessionGroupPage -> part.copy(coverage = part.coverage.copy(inFlightRead = null))
        is WorkspaceQueryPartitionCoverage.SubagentsHistory -> part.copy(coverage = part.coverage.copy(inFlightRead = null))
        is WorkspaceQueryPartitionCoverage.Schedules -> part.copy(coverage = part.coverage.copy(inFlightRead = null))
    }

    private fun computeProtectedCatalogAgentIds(
        tabs: Map<String, WorkspaceTabEntry>,
        schedules: Map<Long, ScheduleProjection>,
        activeSet: Set<AgentId>,
        agents: Map<AgentId, WorkspaceAgentRecord>,
    ): Set<AgentId> {
        val seeds = LinkedHashSet<AgentId>()
        for (tab in tabs.values) {
            if (tab.scope == WorkspaceTabScope.Personal) seeds.add(tab.agentId)
        }
        for (schedule in schedules.values) seeds.add(schedule.rootAgentId)
        seeds.addAll(activeSet)
        val closed = LinkedHashSet<AgentId>(seeds.size)
        val queue = ArrayDeque<AgentId>(seeds.size)
        for (seed in seeds) {
            if (closed.add(seed)) queue.addLast(seed)
        }
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val identity = agents[id]?.identity ?: continue
            if (closed.add(identity.rootAgentId)) queue.addLast(identity.rootAgentId)
            val parentId = identity.parentAgentId
            if (parentId != null && closed.add(parentId)) queue.addLast(parentId)
        }
        return closed
    }

    private fun markRemovedPersonalTabs(
        tabs: MutableMap<String, WorkspaceTabEntry>,
        removedAgentIds: Set<AgentId>,
    ) {
        if (removedAgentIds.isEmpty()) return
        for ((tabId, tab) in tabs.entries.toList()) {
            if (tab.scope == WorkspaceTabScope.Personal && tab.agentId in removedAgentIds) {
                tabs[tabId] = tab.copy(status = WorkspaceTabLoadStatus.Missing, lastErrorDetail = null)
            }
        }
    }

    private fun purgeIdleDetailCoverage(
        detailCoverage: MutableMap<AgentId, WorkspaceDetailCoverageEntry>,
        removedAgentIds: Set<AgentId>,
    ) {
        if (removedAgentIds.isEmpty()) return
        for ((agentId, entry) in detailCoverage.entries.toList()) {
            if (agentId in removedAgentIds && entry.pendingBarriers.isEmpty()) {
                detailCoverage.remove(agentId)
            }
        }
    }

    private fun promoteLoadedPersonalTabs(
        tabs: MutableMap<String, WorkspaceTabEntry>,
        agents: Map<AgentId, WorkspaceAgentRecord>,
    ) {
        for ((tabId, tab) in tabs.entries.toList()) {
            if (tab.scope == WorkspaceTabScope.Personal &&
                tab.status == WorkspaceTabLoadStatus.Loading &&
                tab.agentId in agents
            ) {
                tabs[tabId] = tab.copy(status = WorkspaceTabLoadStatus.Ready, lastErrorDetail = null)
            }
        }
    }

    private fun updateNonPersonalTabStatus(
        tabs: MutableMap<String, WorkspaceTabEntry>,
        agentId: AgentId,
        status: WorkspaceTabLoadStatus,
    ) {
        for ((tabId, tab) in tabs.entries.toList()) {
            if (tab.scope == WorkspaceTabScope.NonPersonal && tab.agentId == agentId) {
                tabs[tabId] = tab.copy(status = status, lastErrorDetail = null)
            }
        }
    }

    private fun isPersonalForegroundAgent(tabs: Map<String, WorkspaceTabEntry>, agentId: AgentId): Boolean =
        tabs.values.any { it.scope == WorkspaceTabScope.Personal && it.isActiveTab && it.agentId == agentId }

    private fun syncPersonalDetailForeground(
        detailCoverage: Map<AgentId, WorkspaceDetailCoverageEntry>,
        tabs: Map<String, WorkspaceTabEntry>,
    ): Map<AgentId, WorkspaceDetailCoverageEntry> {
        val foregroundIds = tabs.values
            .filter { it.scope == WorkspaceTabScope.Personal && it.isActiveTab }
            .mapTo(HashSet()) { it.agentId }
        val next = LinkedHashMap<AgentId, WorkspaceDetailCoverageEntry>(detailCoverage.size + foregroundIds.size)
        for ((agentId, entry) in detailCoverage) {
            val updated = entry.copy(foreground = agentId in foregroundIds)
            if (updated.shouldObserve) next[agentId] = updated
        }
        for (fgId in foregroundIds) {
            if (fgId !in next) next[fgId] = WorkspaceDetailCoverageEntry(agentId = fgId, foreground = true)
        }
        return next
    }

    private fun evaluateBarriersMap(
        streamState: AgentDetailStreamState?,
        barriers: Map<String, AgentDetailCommandBarrier>,
    ): Map<String, AgentDetailBarrierDecision> =
        if (barriers.isEmpty()) emptyMap() else barriers.mapValues { (_, b) -> evaluateAgentDetailSettlementBarrier(streamState, b) }

    private fun applyDetailAcpTransition(
        current: PersonalAcpOptionsState,
        transition: AgentDetailAcpOptionsTransition,
    ): PersonalAcpOptionsState = when (transition) {
        is AgentDetailAcpOptionsTransition.Unbound -> PersonalAcpOptionsState(
            latestRevision = AcpOptionsRevision.Unbound,
            lastAvailableRevision = null,
            isFresh = false,
            confirmedUnbound = true,
        )
        is AgentDetailAcpOptionsTransition.Unavailable -> current.copy(
            latestRevision = AcpOptionsRevision.Unavailable,
            isFresh = false,
            confirmedUnbound = false,
        )
        is AgentDetailAcpOptionsTransition.InitialAvailable -> PersonalAcpOptionsState(
            latestRevision = transition.revision,
            lastAvailableRevision = transition.revision,
            isFresh = true,
            confirmedUnbound = false,
        )
        is AgentDetailAcpOptionsTransition.Unchanged -> PersonalAcpOptionsState(
            latestRevision = transition.revision,
            lastAvailableRevision = transition.revision,
            isFresh = true,
            confirmedUnbound = false,
        )
        is AgentDetailAcpOptionsTransition.Advanced -> PersonalAcpOptionsState(
            latestRevision = transition.current,
            lastAvailableRevision = transition.current,
            isFresh = true,
            confirmedUnbound = false,
        )
        is AgentDetailAcpOptionsTransition.BridgeReplaced -> PersonalAcpOptionsState(
            latestRevision = transition.current,
            lastAvailableRevision = transition.current,
            isFresh = true,
            confirmedUnbound = false,
        )
        is AgentDetailAcpOptionsTransition.Recovered -> PersonalAcpOptionsState(
            latestRevision = transition.current,
            lastAvailableRevision = transition.current,
            isFresh = true,
            confirmedUnbound = false,
        )
        is AgentDetailAcpOptionsTransition.SameBridgeRegression -> current.copy(
            isFresh = false,
            confirmedUnbound = false,
        )
    }
}
