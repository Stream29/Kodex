package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import kotlin.time.Instant

private sealed interface ActiveSetDeduplication {
    data class Ready(val entries: List<AgentProjection>) : ActiveSetDeduplication
    data object Conflict : ActiveSetDeduplication
}

private fun deduplicateActiveSet(activeSet: Collection<AgentProjection>): ActiveSetDeduplication {
    val byId = LinkedHashMap<AgentId, AgentProjection>(activeSet.size)
    for (entry in activeSet) {
        val previous = byId.put(entry.identity.agentId, entry)
        if (previous != null && previous != entry) {
            return ActiveSetDeduplication.Conflict
        }
    }
    return ActiveSetDeduplication.Ready(byId.values.toList())
}

private fun checkedAddNonNegative(a: Long, b: Long): Long? =
    if (a > Long.MAX_VALUE - b) null else a + b

private fun isUpdatedAtNonDecreasing(old: Instant?, new: Instant?): Boolean = when {
    old == null -> true
    new == null -> false
    else -> new >= old
}

private fun maxInstantOrNull(current: Instant?, candidate: Instant?): Instant? = when {
    current == null -> candidate
    candidate == null -> current
    candidate > current -> candidate
    else -> current
}

private fun TaskSessionStatus.bucketOrdinal(): Int = when (this) {
    TaskSessionStatus.AwaitingReply -> 0
    TaskSessionStatus.Running -> 1
    TaskSessionStatus.Error -> 2
    TaskSessionStatus.Idle -> 3
}

public actual fun applyTasksLiveCorrection(
    durableCounts: DurableFourBucketCounts,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
    filter: RootLifecycleFilter,
    environmentId: String?,
): AlignedAggregateResult<DisplayFourBucketCounts> {
    if (!aligned) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
    }
    val deduped = when (val result = deduplicateActiveSet(activeSet)) {
        ActiveSetDeduplication.Conflict ->
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DuplicateConflictingActiveAgent)
        is ActiveSetDeduplication.Ready -> result.entries
    }

    val totals = longArrayOf(
        durableCounts.awaitingReply.total,
        durableCounts.running.total,
        durableCounts.error.total,
        durableCounts.idle.total,
    )
    val runningCounts = longArrayOf(
        durableCounts.awaitingReply.durableAwaitCount,
        durableCounts.running.durableAwaitCount,
        durableCounts.error.durableAwaitCount,
        durableCounts.idle.durableAwaitCount,
    )
    val awaitCounts = longArrayOf(
        durableCounts.awaitingReply.durableAwaitCount,
        durableCounts.running.durableAwaitCount,
        durableCounts.error.durableAwaitCount,
        durableCounts.idle.durableAwaitCount,
    )
    val errorCounts = longArrayOf(
        durableCounts.awaitingReply.durableErrorCount,
        durableCounts.running.durableErrorCount,
        durableCounts.error.durableErrorCount,
        durableCounts.idle.durableErrorCount,
    )
    val durablePlainCapacities = longArrayOf(
        durableCounts.awaitingReply.total - durableCounts.awaitingReply.durableAwaitCount - durableCounts.awaitingReply.durableErrorCount,
        durableCounts.running.total - durableCounts.running.durableAwaitCount - durableCounts.running.durableErrorCount,
        durableCounts.error.total - durableCounts.error.durableAwaitCount - durableCounts.error.durableErrorCount,
        durableCounts.idle.total - durableCounts.idle.durableAwaitCount - durableCounts.idle.durableErrorCount,
    )
    val activeAwaitSeen = LongArray(4)
    val activeErrorSeen = LongArray(4)
    val activePlainSeen = LongArray(4)

    for (projection in deduped) {
        if (!projection.identity.isRoot || projection.live !is LiveTurnState.Active) continue
        val lifecycleKind = projection.durable.lifecycle?.kind
            ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        if (!filter.matches(lifecycleKind)) continue
        if (environmentId != null && projection.durable.cwd.environmentId != environmentId) continue

        val durableBucket = projection.durable.durableTaskBucket()
            ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        val displayBucket = projection.displayTaskBucket()
            ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)

        val fromIdx = durableBucket.bucketOrdinal()
        val toIdx = displayBucket.bucketOrdinal()
        val isAwait = projection.durable.awaitingEvent
        val isError = projection.durable.hasError

        when {
            isAwait -> {
                val seen = checkedAddNonNegative(activeAwaitSeen[fromIdx], 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (seen > durableCounts[durableBucket].durableAwaitCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
                activeAwaitSeen[fromIdx] = seen
            }
            isError -> {
                val seen = checkedAddNonNegative(activeErrorSeen[fromIdx], 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (seen > durableCounts[durableBucket].durableErrorCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
                activeErrorSeen[fromIdx] = seen
            }
            else -> {
                val seen = checkedAddNonNegative(activePlainSeen[fromIdx], 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (seen > durablePlainCapacities[fromIdx]) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
                activePlainSeen[fromIdx] = seen
            }
        }

        if (fromIdx != toIdx) {
            if (totals[fromIdx] == 0L) {
                return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableCountUnderflow)
            }
            totals[fromIdx] -= 1L
            if (isError) {
                if (errorCounts[fromIdx] == 0L) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableCountUnderflow)
                }
                errorCounts[fromIdx] -= 1L
                errorCounts[toIdx] = checkedAddNonNegative(errorCounts[toIdx], 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            }
            totals[toIdx] = checkedAddNonNegative(totals[toIdx], 1L)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            runningCounts[toIdx] = checkedAddNonNegative(runningCounts[toIdx], 1L)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
        } else if (!isAwait) {
            val nextRunning = checkedAddNonNegative(runningCounts[toIdx], 1L)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            if (nextRunning > totals[toIdx]) {
                return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
            }
            runningCounts[toIdx] = nextRunning
        }
    }

    return AlignedAggregateResult.Exact(
        DisplayFourBucketCounts(
            awaitingReply = DisplayBucketCounts(
                total = totals[0],
                runningCount = runningCounts[0],
                durableAwaitCount = awaitCounts[0],
                durableErrorCount = errorCounts[0],
            ),
            running = DisplayBucketCounts(
                total = totals[1],
                runningCount = runningCounts[1],
                durableAwaitCount = awaitCounts[1],
                durableErrorCount = errorCounts[1],
            ),
            error = DisplayBucketCounts(
                total = totals[2],
                runningCount = runningCounts[2],
                durableAwaitCount = awaitCounts[2],
                durableErrorCount = errorCounts[2],
            ),
            idle = DisplayBucketCounts(
                total = totals[3],
                runningCount = runningCounts[3],
                durableAwaitCount = awaitCounts[3],
                durableErrorCount = errorCounts[3],
            ),
        ),
    )
}

public actual fun applySessionGroupLiveCorrection(
    key: SessionGroupAggregateKey,
    durableAggregate: DurableSessionGroupAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
): AlignedAggregateResult<DisplaySessionGroupAggregate> {
    if (!aligned) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
    }
    val deduped = when (val result = deduplicateActiveSet(activeSet)) {
        ActiveSetDeduplication.Conflict ->
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DuplicateConflictingActiveAgent)
        is ActiveSetDeduplication.Ready -> result.entries
    }

    val durablePlainCapacity =
        durableAggregate.total - durableAggregate.durableAwaitCount - durableAggregate.durableErrorCount
    var activeAwait = 0L
    var activeError = 0L
    var activePlain = 0L

    for (projection in deduped) {
        if (!projection.identity.isRoot || projection.live !is LiveTurnState.Active) continue
        val lifecycleKind = projection.durable.lifecycle?.kind
            ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        if (projection.durable.cwd != key.cwd || lifecycleKind != key.lifecycleKind) continue

        when {
            projection.durable.awaitingEvent -> {
                activeAwait = checkedAddNonNegative(activeAwait, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activeAwait > durableAggregate.durableAwaitCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
            projection.durable.hasError -> {
                activeError = checkedAddNonNegative(activeError, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activeError > durableAggregate.durableErrorCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
            else -> {
                activePlain = checkedAddNonNegative(activePlain, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activePlain > durablePlainCapacity) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
        }
    }

    val activeNonAwait = checkedAddNonNegative(activeError, activePlain)
        ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
    val runningCount = checkedAddNonNegative(durableAggregate.durableAwaitCount, activeNonAwait)
        ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
    if (runningCount > durableAggregate.total) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
    }

    return AlignedAggregateResult.Exact(
        DisplaySessionGroupAggregate(
            total = durableAggregate.total,
            runningCount = runningCount,
            durableAwaitCount = durableAggregate.durableAwaitCount,
            durableErrorCount = durableAggregate.durableErrorCount,
            latestUpdatedAt = durableAggregate.latestUpdatedAt,
        ),
    )
}

public actual fun applyEnvironmentSessionLiveCorrection(
    environmentId: String,
    durableAggregate: DurableEnvironmentSessionAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
    filter: RootLifecycleFilter,
): AlignedAggregateResult<DisplayEnvironmentSessionAggregate> {
    if (!aligned) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
    }
    val deduped = when (val result = deduplicateActiveSet(activeSet)) {
        ActiveSetDeduplication.Conflict ->
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DuplicateConflictingActiveAgent)
        is ActiveSetDeduplication.Ready -> result.entries
    }

    val distinctActiveCwds = HashSet<String>()
    var activeAwait = 0L
    var activeError = 0L
    var activeNonAwait = 0L

    for (projection in deduped) {
        if (!projection.identity.isRoot || projection.live !is LiveTurnState.Active) continue
        val lifecycleKind = projection.durable.lifecycle?.kind
            ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        if (projection.durable.cwd.environmentId != environmentId || !filter.matches(lifecycleKind)) continue

        distinctActiveCwds.add(projection.durable.cwd.path)
        if (distinctActiveCwds.size.toLong() > durableAggregate.distinctCwdCount) {
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
        }

        when {
            projection.durable.awaitingEvent -> {
                activeAwait = checkedAddNonNegative(activeAwait, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activeAwait > durableAggregate.durableAwaitCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
            projection.durable.hasError -> {
                activeError = checkedAddNonNegative(activeError, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activeError > durableAggregate.durableErrorCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
                activeNonAwait = checkedAddNonNegative(activeNonAwait, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            }
            else -> {
                activeNonAwait = checkedAddNonNegative(activeNonAwait, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            }
        }
    }

    val runningCount = checkedAddNonNegative(durableAggregate.durableAwaitCount, activeNonAwait)
        ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)

    return AlignedAggregateResult.Exact(
        DisplayEnvironmentSessionAggregate(
            distinctCwdCount = durableAggregate.distinctCwdCount,
            runningCount = runningCount,
            durableAwaitCount = durableAggregate.durableAwaitCount,
            durableErrorCount = durableAggregate.durableErrorCount,
            latestUpdatedAt = durableAggregate.latestUpdatedAt,
        ),
    )
}

public actual fun applySubagentParentLiveCorrection(
    parentAgentId: AgentId,
    durableAggregate: DurableSubagentParentAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
): AlignedAggregateResult<DisplaySubagentParentAggregate> {
    if (!aligned) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
    }
    val deduped = when (val result = deduplicateActiveSet(activeSet)) {
        ActiveSetDeduplication.Conflict ->
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DuplicateConflictingActiveAgent)
        is ActiveSetDeduplication.Ready -> result.entries
    }

    val durableNonAwaitCapacity = durableAggregate.childCount - durableAggregate.durableAwaitCount
    var activeAwait = 0L
    var activeNonAwait = 0L

    for (projection in deduped) {
        if (projection.identity.parentAgentId != parentAgentId || projection.live !is LiveTurnState.Active) continue
        if (projection.durable.awaitingEvent) {
            activeAwait = checkedAddNonNegative(activeAwait, 1L)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            if (activeAwait > durableAggregate.durableAwaitCount) {
                return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
            }
        } else {
            activeNonAwait = checkedAddNonNegative(activeNonAwait, 1L)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            if (activeNonAwait > durableNonAwaitCapacity) {
                return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
            }
        }
    }

    val runningCount = checkedAddNonNegative(durableAggregate.durableAwaitCount, activeNonAwait)
        ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
    if (runningCount > durableAggregate.childCount) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
    }

    return AlignedAggregateResult.Exact(
        DisplaySubagentParentAggregate(
            childCount = durableAggregate.childCount,
            runningCount = runningCount,
            durableAwaitCount = durableAggregate.durableAwaitCount,
        ),
    )
}

public actual fun applyScheduleEnvironmentLiveCorrection(
    environmentId: String,
    durableAggregate: DurableScheduleEnvironmentAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
): AlignedAggregateResult<DisplayScheduleEnvironmentAggregate> {
    if (!aligned) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
    }
    val deduped = when (val result = deduplicateActiveSet(activeSet)) {
        ActiveSetDeduplication.Conflict ->
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DuplicateConflictingActiveAgent)
        is ActiveSetDeduplication.Ready -> result.entries
    }

    val durablePlainCapacity =
        durableAggregate.distinctRootCount - durableAggregate.durableAwaitCount - durableAggregate.durableErrorCount
    var activeAwait = 0L
    var activeError = 0L
    var activePlain = 0L

    for (projection in deduped) {
        if (!projection.identity.isRoot || projection.live !is LiveTurnState.Active) continue
        if (projection.durable.cwd.environmentId != environmentId) continue
        if (projection.durable.lifecycle?.kind != SessionLifecycleKind.Scheduled) continue

        when {
            projection.durable.awaitingEvent -> {
                activeAwait = checkedAddNonNegative(activeAwait, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activeAwait > durableAggregate.durableAwaitCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
            projection.durable.hasError -> {
                activeError = checkedAddNonNegative(activeError, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activeError > durableAggregate.durableErrorCount) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
            else -> {
                activePlain = checkedAddNonNegative(activePlain, 1L)
                    ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
                if (activePlain > durablePlainCapacity) {
                    return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
                }
            }
        }
    }

    val activeNonAwait = checkedAddNonNegative(activeError, activePlain)
        ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
    val runningCount = checkedAddNonNegative(durableAggregate.durableAwaitCount, activeNonAwait)
        ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
    if (runningCount > durableAggregate.distinctRootCount) {
        return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DurableBoundExceeded)
    }

    return AlignedAggregateResult.Exact(
        DisplayScheduleEnvironmentAggregate(
            distinctRootCount = durableAggregate.distinctRootCount,
            runningCount = runningCount,
            durableAwaitCount = durableAggregate.durableAwaitCount,
            durableErrorCount = durableAggregate.durableErrorCount,
        ),
    )
}

public actual fun isMonotonicUpdatedAtStep(
    before: RootIndexFacts?,
    after: RootIndexFacts?,
): Boolean = before != null &&
    after != null &&
    before.durableBucket == after.durableBucket &&
    before.cwd == after.cwd &&
    before.lifecycleKind == after.lifecycleKind &&
    before.hasPendingAsk == after.hasPendingAsk &&
    before.awaitingEvent == after.awaitingEvent &&
    before.hasError == after.hasError &&
    isUpdatedAtNonDecreasing(before.updatedAt, after.updatedAt)

public actual fun evaluateMonotonicUpdatedAtHotPath(
    transitions: List<RootIndexTransition>,
): HotPathEligibility =
    if (transitions.isNotEmpty() && transitions.all { isMonotonicUpdatedAtStep(it.before, it.after) }) {
        HotPathEligibility.MonotonicUpdatedAtOnly
    } else {
        HotPathEligibility.RequiresAuthoritativeReplacement
    }

public actual fun classifyAffectedSessionGroupHotPaths(
    transitions: List<RootIndexTransition>,
): Map<SessionGroupAggregateKey, HotPathEligibility> {
    if (transitions.isEmpty()) return emptyMap()
    val result = LinkedHashMap<SessionGroupAggregateKey, HotPathEligibility>()
    for (transition in transitions) {
        val eligible = isMonotonicUpdatedAtStep(transition.before, transition.after)
        val beforeKey = transition.before?.sessionGroupKey
        val afterKey = transition.after?.sessionGroupKey
        if (beforeKey != null) {
            val previous = result[beforeKey]
            result[beforeKey] = if (eligible && previous != HotPathEligibility.RequiresAuthoritativeReplacement) {
                HotPathEligibility.MonotonicUpdatedAtOnly
            } else {
                HotPathEligibility.RequiresAuthoritativeReplacement
            }
        }
        if (afterKey != null && afterKey != beforeKey) {
            result[afterKey] = HotPathEligibility.RequiresAuthoritativeReplacement
        }
    }
    return result
}

public actual fun classifyAffectedEnvironmentHotPaths(
    transitions: List<RootIndexTransition>,
): Map<String, HotPathEligibility> {
    if (transitions.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, HotPathEligibility>()
    for (transition in transitions) {
        val eligible = isMonotonicUpdatedAtStep(transition.before, transition.after)
        val beforeEnv = transition.before?.cwd?.environmentId
        val afterEnv = transition.after?.cwd?.environmentId
        if (beforeEnv != null) {
            val previous = result[beforeEnv]
            result[beforeEnv] = if (eligible && previous != HotPathEligibility.RequiresAuthoritativeReplacement) {
                HotPathEligibility.MonotonicUpdatedAtOnly
            } else {
                HotPathEligibility.RequiresAuthoritativeReplacement
            }
        }
        if (afterEnv != null && afterEnv != beforeEnv) {
            result[afterEnv] = HotPathEligibility.RequiresAuthoritativeReplacement
        }
    }
    return result
}

public actual fun applyMonotonicLatestUpdatedAt(
    current: DurableSessionGroupAggregate?,
    candidateUpdatedAt: Instant?,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableSessionGroupAggregate> {
    if (current == null || !hasCompleteContinuousAlignedAggregate || current.total == 0L) {
        return MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate
    }
    val nextLatest = maxInstantOrNull(current.latestUpdatedAt, candidateUpdatedAt)
    val updated = if (nextLatest == current.latestUpdatedAt) current else current.copy(latestUpdatedAt = nextLatest)
    return MonotonicLatestUpdatedAtResult.Applied(updated)
}

public actual fun applyMonotonicLatestUpdatedAt(
    current: DurableEnvironmentSessionAggregate?,
    candidateUpdatedAt: Instant?,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableEnvironmentSessionAggregate> {
    if (current == null || !hasCompleteContinuousAlignedAggregate || current.distinctCwdCount == 0L) {
        return MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate
    }
    val nextLatest = maxInstantOrNull(current.latestUpdatedAt, candidateUpdatedAt)
    val updated = if (nextLatest == current.latestUpdatedAt) current else current.copy(latestUpdatedAt = nextLatest)
    return MonotonicLatestUpdatedAtResult.Applied(updated)
}
