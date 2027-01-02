package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveTurnState

public actual fun verifyAgentWatermarkContinuity(
    previous: AgentWatermark,
    bounds: AgentWatermarkBounds,
): AgentWatermarkContinuityResult {
    val trimmedGapLanes = LinkedHashSet<AgentProjectionLane>()
    val aheadOfTailLanes = LinkedHashSet<AgentProjectionLane>()
    for (lane in AgentProjectionLane.All) {
        val prev = previous[lane]
        val laneBounds = bounds[lane]
        when {
            prev < laneBounds.retainedFrom -> trimmedGapLanes.add(lane)
            prev > laneBounds.tail -> aheadOfTailLanes.add(lane)
        }
    }
    return if (trimmedGapLanes.isEmpty() && aheadOfTailLanes.isEmpty()) {
        AgentWatermarkContinuityResult.Continuous(
            previous = previous,
            current = bounds.tailWatermark,
        )
    } else {
        AgentWatermarkContinuityResult.ResyncRequired(
            trimmedGapLanes = trimmedGapLanes,
            aheadOfTailLanes = aheadOfTailLanes,
        )
    }
}

public actual fun verifyResourceWatermarkContinuity(
    previous: ResourceWatermark,
    bounds: ResourceLaneBounds,
): ResourceContinuityResult = when {
    previous < bounds.retainedFrom ->
        ResourceContinuityResult.RebuildResourceCoverageRequired(ResourceContinuityFailure.TrimmedGap)
    previous > bounds.tail ->
        ResourceContinuityResult.RebuildResourceCoverageRequired(ResourceContinuityFailure.CursorAheadOfTail)
    else ->
        ResourceContinuityResult.Continuous(previous = previous, current = bounds.tail)
}

public actual fun evaluateQueryCut(
    registration: QueryCutRegistration,
    replyCut: AgentWatermark,
    workspace: QueryWorkspaceCutState,
): QueryCutAlignment {
    if (registration.bindingToken != workspace.currentBindingToken) {
        return QueryCutAlignment.RebuildRequired(QueryCutRebuildReason.BindingChanged)
    }
    if (!workspace.currentCursor.isSameStreamAndAtOrAfter(registration.startCursor)) {
        return QueryCutAlignment.RebuildRequired(QueryCutRebuildReason.ObservationContinuityLost)
    }
    if (registration.localMutationEpoch != workspace.currentMutationEpoch) {
        return QueryCutAlignment.RebuildRequired(QueryCutRebuildReason.LocalMutationEpochAdvanced)
    }
    if (!workspace.bufferContinuous) {
        return QueryCutAlignment.RebuildRequired(QueryCutRebuildReason.BufferIncomplete)
    }
    if (!(replyCut covers registration.minWatermark)) {
        return QueryCutAlignment.RebuildRequired(QueryCutRebuildReason.CutBehindMinimumWatermark)
    }
    val uncovered = workspace.workspaceWatermark.uncoveredLanesFor(replyCut)
    return if (uncovered.isNotEmpty()) {
        QueryCutAlignment.DeferUntilCovered(
            queryCut = replyCut,
            uncoveredLanes = uncovered,
        )
    } else {
        QueryCutAlignment.ReadyToReplay(
            queryCut = replyCut,
            targetWatermark = workspace.workspaceWatermark,
        )
    }
}

public actual fun classifyBatchAgainstQueryCut(
    batchRange: AgentWatermarkRange,
    queryCut: AgentWatermark,
    hasCompleteIntermediateScopes: Boolean,
): QueryBatchReplayAction {
    if (!batchRange.hasDurableChanges || (queryCut covers batchRange.newWatermark)) {
        return QueryBatchReplayAction.SkipDurable
    }
    if (batchRange.oldWatermark covers queryCut) {
        return QueryBatchReplayAction.ReplayAllDurable
    }
    val splitLanes = LinkedHashSet<AgentProjectionLane>()
    val afterLanes = LinkedHashSet<AgentProjectionLane>()
    for (lane in AgentProjectionLane.All) {
        val oldPos = batchRange.oldWatermark[lane]
        val newPos = batchRange.newWatermark[lane]
        if (newPos <= oldPos) continue
        val cutPos = queryCut[lane]
        when {
            newPos <= cutPos -> Unit
            oldPos >= cutPos -> afterLanes.add(lane)
            else -> splitLanes.add(lane)
        }
    }
    return when {
        splitLanes.isEmpty() && afterLanes.isEmpty() -> QueryBatchReplayAction.SkipDurable
        splitLanes.isNotEmpty() && !hasCompleteIntermediateScopes ->
            QueryBatchReplayAction.RebuildQueryRequired(splitLanes)
        else -> QueryBatchReplayAction.ReplayAfterCutPositions(
            splitLanes = splitLanes,
            afterLanes = afterLanes,
        )
    }
}

public actual fun canReclaimDeletionBarrier(
    deletedAt: AgentLanePosition,
    workspaceWatermark: AgentWatermark,
    replayContinuous: Boolean,
    oldBindingsRevokedAndBaselineReplaced: Boolean,
    allPreDeletionReadsSettledOrRevoked: Boolean,
    noRemainingOldReferences: Boolean,
): Boolean {
    if (!allPreDeletionReadsSettledOrRevoked || !noRemainingOldReferences) return false
    val crossedInContinuousReplay = replayContinuous && workspaceWatermark.coversPosition(deletedAt)
    return crossedInContinuousReplay || oldBindingsRevokedAndBaselineReplaced
}

public actual fun mergeCommittedTurnClock(
    first: TurnClock,
    second: TurnClock,
): TurnClock = if (first.value >= second.value) first else second

public actual fun resolveColdAgentLiveTurn(
    read: AgentRead,
    activeEntry: IdentifiedLiveTurnState?,
    liveDiscoveryConfirmed: Boolean,
    latestCommittedTurnClock: TurnClock?,
): ColdAgentLiveResolution {
    val effectiveClock = if (latestCommittedTurnClock != null) {
        mergeCommittedTurnClock(read.committedTurnClock, latestCommittedTurnClock)
    } else {
        read.committedTurnClock
    }
    if (activeEntry != null) {
        if (activeEntry.identity != read.identity) {
            return ColdAgentLiveResolution.IdentityMismatch(
                expected = read.identity,
                actual = activeEntry.identity,
            )
        }
        return when (val liveState = activeEntry.state) {
            is LiveTurnState.Active ->
                if (liveState.turnClock.value >= effectiveClock.value) {
                    ColdAgentLiveResolution.Resolved(activeEntry)
                } else {
                    ColdAgentLiveResolution.PendingDiscovery(
                        identity = read.identity,
                        committedTurnClock = effectiveClock,
                    )
                }
            is LiveTurnState.Idle ->
                if (liveDiscoveryConfirmed) {
                    val idleClock = mergeCommittedTurnClock(effectiveClock, liveState.turnClock)
                    ColdAgentLiveResolution.Resolved(
                        IdentifiedLiveTurnState(read.identity, LiveTurnState.Idle(idleClock)),
                    )
                } else {
                    ColdAgentLiveResolution.PendingDiscovery(
                        identity = read.identity,
                        committedTurnClock = effectiveClock,
                    )
                }
        }
    }
    return if (liveDiscoveryConfirmed) {
        ColdAgentLiveResolution.Resolved(
            IdentifiedLiveTurnState(read.identity, LiveTurnState.Idle(effectiveClock)),
        )
    } else {
        ColdAgentLiveResolution.PendingDiscovery(
            identity = read.identity,
            committedTurnClock = effectiveClock,
        )
    }
}
