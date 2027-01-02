package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

private fun mapRebuildReason(reason: QueryCutRebuildReason): PageReadInvalidationReason = when (reason) {
    QueryCutRebuildReason.BindingChanged -> PageReadInvalidationReason.BindingOrKeyChanged
    QueryCutRebuildReason.ObservationContinuityLost -> PageReadInvalidationReason.ObservationContinuityLost
    QueryCutRebuildReason.LocalMutationEpochAdvanced -> PageReadInvalidationReason.LocalMutationEpochAdvanced
    QueryCutRebuildReason.BufferIncomplete -> PageReadInvalidationReason.BufferIncomplete
    QueryCutRebuildReason.CutBehindMinimumWatermark -> PageReadInvalidationReason.CutBehindMinimumWatermark
}

public actual fun <ID, K> invalidateInFlightPageReadOrNull(
    read: InFlightPageRead<ID, K>,
    currentQueryKey: PersonalQueryKey,
    currentSegment: QuerySegmentBounds<K>,
    currentTailEntry: QueryPrefixEntry<ID, K>?,
    workspace: QueryWorkspaceCutState,
    partitionEvicted: Boolean,
): PageReadInvalidationReason? where K : DurableSortKey, K : Comparable<K> {
    if (partitionEvicted) {
        return PageReadInvalidationReason.BudgetEvicted
    }
    if (read.queryKey != currentQueryKey || read.registration.bindingToken != workspace.currentBindingToken) {
        return PageReadInvalidationReason.BindingOrKeyChanged
    }
    if (read.segment != currentSegment) {
        return PageReadInvalidationReason.SegmentSwitched
    }
    if (read.isAnchorContinuation) {
        if (currentTailEntry == null ||
            currentTailEntry.id != read.anchorId ||
            currentTailEntry.sortKey != read.anchorSortKey
        ) {
            return PageReadInvalidationReason.AnchorInvalidated
        }
    }
    if (!workspace.currentCursor.isSameStreamAndAtOrAfter(read.registration.startCursor)) {
        return PageReadInvalidationReason.ObservationContinuityLost
    }
    if (read.registration.localMutationEpoch != workspace.currentMutationEpoch) {
        return PageReadInvalidationReason.LocalMutationEpochAdvanced
    }
    if (!workspace.bufferContinuous) {
        return PageReadInvalidationReason.BufferIncomplete
    }
    return null
}

public actual fun <ID, K> evaluateInFlightPageRead(
    read: InFlightPageRead<ID, K>,
    replyCut: AgentWatermark,
    currentQueryKey: PersonalQueryKey,
    currentSegment: QuerySegmentBounds<K>,
    currentTailEntry: QueryPrefixEntry<ID, K>?,
    workspace: QueryWorkspaceCutState,
    partitionEvicted: Boolean,
): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K> {
    invalidateInFlightPageReadOrNull(
        read = read,
        currentQueryKey = currentQueryKey,
        currentSegment = currentSegment,
        currentTailEntry = currentTailEntry,
        workspace = workspace,
        partitionEvicted = partitionEvicted,
    )?.let { reason ->
        return PageReadAuthorityDecision.Revoked(reason)
    }
    return when (val alignment = evaluateQueryCut(read.registration, replyCut, workspace)) {
        is QueryCutAlignment.ReadyToReplay -> PageReadAuthorityDecision.ReadyToApply(alignment)
        is QueryCutAlignment.DeferUntilCovered -> PageReadAuthorityDecision.DeferUntilCovered(alignment)
        is QueryCutAlignment.RebuildRequired -> PageReadAuthorityDecision.Revoked(mapRebuildReason(alignment.reason))
    }
}

public actual fun <ID, K> PersonalQueryCoverage<ID, K>.applyDurableMembershipUpdate(
    id: ID,
    newSortKey: K?,
): PrefixUpdateOutcome<ID, K> where K : DurableSortKey, K : Comparable<K> {
    val oldTail = entries.lastOrNull()
    val oldHasMore = pageInfo.hasMore
    val startExclusive = segment.segmentStartExclusive
    val withoutId = entries.filter { it.id != id }

    val belongsInKnownPrefix = when {
        newSortKey == null -> false
        startExclusive != null && newSortKey <= startExclusive -> false
        oldHasMore -> oldTail != null && newSortKey <= oldTail.sortKey
        else -> true
    }

    val candidateEntries = if (!belongsInKnownPrefix || newSortKey == null) {
        withoutId
    } else {
        val next = ArrayList<QueryPrefixEntry<ID, K>>(withoutId.size + 1)
        var inserted = false
        for (existing in withoutId) {
            if (!inserted) {
                val cmp = newSortKey.compareTo(existing.sortKey)
                require(cmp != 0) {
                    "Frozen total order violated: distinct ids $id and ${existing.id} share sortKey $newSortKey."
                }
                if (cmp < 0) {
                    next.add(QueryPrefixEntry(id = id, sortKey = newSortKey))
                    inserted = true
                }
            }
            next.add(existing)
        }
        if (!inserted) {
            next.add(QueryPrefixEntry(id = id, sortKey = newSortKey))
        }
        next
    }

    val evicted: QueryPrefixEntry<ID, K>?
    val nextEntries: List<QueryPrefixEntry<ID, K>>
    val nextHasMore: Boolean
    if (candidateEntries.size > maxEntries) {
        evicted = candidateEntries.last()
        nextEntries = candidateEntries.subList(0, maxEntries).toList()
        nextHasMore = true
    } else {
        evicted = null
        nextEntries = candidateEntries
        nextHasMore = oldHasMore
    }

    val nextTail = nextEntries.lastOrNull()
    val nextPageInfo = pageInfo.copy(
        hasMore = nextHasMore,
        tailKeyInclusive = nextTail?.sortKey,
    )

    val invalidated: PageReadInvalidationReason?
    val nextInFlight: InFlightPageRead<ID, K>?
    val currentRead = inFlightRead
    if (currentRead != null && currentRead.isAnchorContinuation) {
        val anchorIntact = nextTail != null &&
            nextTail.id == currentRead.anchorId &&
            nextTail.sortKey == currentRead.anchorSortKey
        if (anchorIntact) {
            invalidated = null
            nextInFlight = currentRead
        } else {
            invalidated = PageReadInvalidationReason.AnchorInvalidated
            nextInFlight = null
        }
    } else {
        invalidated = null
        nextInFlight = currentRead
    }

    val updatedCoverage = copy(
        entries = nextEntries,
        pageInfo = nextPageInfo,
        inFlightRead = nextInFlight,
    )
    return PrefixUpdateOutcome(
        coverage = updatedCoverage,
        evictedEntry = evicted,
        inFlightReadInvalidated = invalidated,
    )
}

public actual fun <ID, K> mergeSegmentDisplayOrder(
    coverage: PersonalQueryCoverage<ID, K>,
    activeOverlayEntries: Collection<QueryPrefixEntry<ID, K>>,
    excludedIds: Set<ID>,
): List<ID> where K : DurableSortKey, K : Comparable<K> {
    if (!coverage.mergesActiveSet) {
        return coverage.entries
            .asSequence()
            .filter { it.id !in excludedIds }
            .map { it.id }
            .toList()
    }
    val mergedById = LinkedHashMap<ID, QueryPrefixEntry<ID, K>>(coverage.entries.size + activeOverlayEntries.size)
    for (entry in coverage.entries) {
        if (entry.id !in excludedIds) {
            mergedById[entry.id] = entry
        }
    }
    for (overlay in activeOverlayEntries) {
        if (overlay.id !in excludedIds) {
            mergedById[overlay.id] = overlay
        }
    }
    return mergedById.values
        .sortedBy { it.sortKey }
        .map { it.id }
}

public actual fun DeletionBarrierTarget.matchesAgent(
    agentId: AgentId,
    rootAgentId: AgentId,
): Boolean = when (this) {
    is DeletionBarrierTarget.Agent -> this.agentId == agentId
    is DeletionBarrierTarget.Tree -> this.rootAgentId == rootAgentId || this.rootAgentId == agentId
}

public actual fun DeletionBarrierTarget.matchesIdentity(
    identity: AgentIdentity,
): Boolean = matchesAgent(agentId = identity.agentId, rootAgentId = identity.rootAgentId)

public actual fun DeletionBarrierTarget.matchesRootTree(
    rootAgentId: AgentId,
): Boolean = when (this) {
    is DeletionBarrierTarget.Agent -> this.agentId == rootAgentId
    is DeletionBarrierTarget.Tree -> this.rootAgentId == rootAgentId
}

public actual fun isBlockedByDeletionBarriers(
    barriers: Collection<DeletionBarrier>,
    identity: AgentIdentity,
): Boolean = barriers.any { it.target.matchesIdentity(identity) }

public actual fun isBlockedByDeletionBarriers(
    barriers: Collection<DeletionBarrier>,
    agentId: AgentId,
    rootAgentId: AgentId,
): Boolean = barriers.any { it.target.matchesAgent(agentId = agentId, rootAgentId = rootAgentId) }

public actual fun canReclaimBarrier(
    barrier: DeletionBarrier,
    context: DeletionBarrierReclaimContext,
): Boolean {
    val allPreDeletionReadsSettledOrRevoked =
        context.activeInFlightReadEpochs.none { it < barrier.localMutationEpoch }
    val noRemainingOldReferences = !context.hasRemainingOldReferences
    val committedPosition = barrier.deletedAt
    return if (committedPosition != null) {
        canReclaimDeletionBarrier(
            deletedAt = committedPosition,
            workspaceWatermark = context.workspaceWatermark,
            replayContinuous = context.replayContinuous,
            oldBindingsRevokedAndBaselineReplaced = context.oldBindingsRevokedAndBaselineReplaced,
            allPreDeletionReadsSettledOrRevoked = allPreDeletionReadsSettledOrRevoked,
            noRemainingOldReferences = noRemainingOldReferences,
        )
    } else {
        allPreDeletionReadsSettledOrRevoked &&
            noRemainingOldReferences &&
            context.oldBindingsRevokedAndBaselineReplaced
    }
}

public actual fun reclaimDeletionBarriers(
    barriers: Collection<DeletionBarrier>,
    context: DeletionBarrierReclaimContext,
    hasRemainingOldReferencesFor: (DeletionBarrierTarget) -> Boolean,
): DeletionBarrierReclaimResult {
    val retained = ArrayList<DeletionBarrier>()
    val reclaimed = ArrayList<DeletionBarrier>()
    for (barrier in barriers) {
        val targetHasRefs = hasRemainingOldReferencesFor(barrier.target)
        val barrierContext = if (targetHasRefs == context.hasRemainingOldReferences) {
            context
        } else {
            context.copy(hasRemainingOldReferences = targetHasRefs)
        }
        if (canReclaimBarrier(barrier, barrierContext)) {
            reclaimed.add(barrier)
        } else {
            retained.add(barrier)
        }
    }
    return DeletionBarrierReclaimResult(
        retained = retained,
        reclaimed = reclaimed,
    )
}
