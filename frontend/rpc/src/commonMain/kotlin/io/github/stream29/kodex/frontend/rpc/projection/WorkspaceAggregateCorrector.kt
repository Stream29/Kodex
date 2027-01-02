package io.github.stream29.kodex.frontend.rpc.projection

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AggregateMisalignmentReason
import io.github.stream29.kodex.app.sessioncatalog.contract.AlignedAggregateResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayFourBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableFourBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.MonotonicLatestUpdatedAtResult
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.RootIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionKey
import io.github.stream29.kodex.app.sessioncatalog.contract.applyEnvironmentSessionLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.applyMonotonicLatestUpdatedAt as applyContractMonotonicLatestUpdatedAt
import io.github.stream29.kodex.app.sessioncatalog.contract.applyScheduleEnvironmentLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.applySessionGroupLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.applySubagentParentLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.applyTasksLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.isMonotonicUpdatedAtStep
import kotlin.time.Instant

/**
 * Pure personal-workspace Subagents direct-child partition (§6.3):
 * - [required] = `durable AwaitPending ∪ Active direct children`, deduplicated and ordered by `AgentId ASC`;
 * - [history] = remaining loaded direct children excluded from [required], ordered by `activityAt DESC NULLS LAST, agentId DESC`.
 */
internal data class PersonalDirectSubagentsDerivation(
    val parentAgentId: AgentId,
    val required: List<AgentProjection>,
    val history: List<AgentProjection>,
) {
    /** Unified display order: [required] followed by non-overlapping [history]. */
    val ordered: List<AgentProjection>
        get() = when {
            required.isEmpty() -> history
            history.isEmpty() -> required
            else -> ArrayList<AgentProjection>(required.size + history.size).apply {
                addAll(required)
                addAll(history)
            }
        }

    val orderedIds: List<AgentId>
        get() = ordered.map { it.identity.agentId }
}

/**
 * Pure functional live-aggregate correction and collapsed-hint derivation engine (§5.1–§5.2, §6.3).
 *
 * Performs zero I/O, holds zero mutable state, and reuses all frozen contract types and algebra
 * primitives from `ProjectionContribution.kt`.
 */
internal object WorkspaceAggregateCorrector {

    /**
     * Aggregates durable Tasks buckets for ([filter], [environmentId]) and applies aligned
     * `ActiveSet` live deltas `e_{b(i)} - e_{b_D(i)}` while preserving independent
     * `runningCount`, `durableAwaitCount`, and `durableErrorCount` in every bucket (§5.1–§5.2).
     */
    fun correctTasksFourBucketsAligned(
        durableByKey: Map<TasksAggregateKey, DurableBucketCounts>,
        activeAgents: Collection<AgentProjection>,
        aligned: Boolean,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        environmentId: String? = null,
    ): AlignedAggregateResult<DisplayFourBucketCounts> {
        if (!aligned) {
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        }
        val durableCounts = sumDurableTasksFourBuckets(
            durableByKey = durableByKey,
            filter = filter,
            environmentId = environmentId,
        ) ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
        return applyTasksLiveCorrection(
            durableCounts = durableCounts,
            activeSet = activeAgents,
            aligned = true,
            filter = filter,
            environmentId = environmentId,
        )
    }

    /**
     * Applies aligned `ActiveSet` live correction to durable Tasks buckets (§5.1–§5.2).
     * Throws [IllegalStateException] if [activeAgents] contradicts [durableByKey] or overflows,
     * never silently fabricating totals for unaligned inputs.
     */
    fun correctTasksFourBuckets(
        durableByKey: Map<TasksAggregateKey, DurableBucketCounts>,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter,
        environmentId: String? = null,
    ): DisplayFourBucketCounts = when (
        val result = correctTasksFourBucketsAligned(
            durableByKey = durableByKey,
            activeAgents = activeAgents,
            aligned = true,
            filter = filter,
            environmentId = environmentId,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Tasks durable counts and activeAgents are unaligned: ${result.reason}.",
        )
    }

    /**
     * Computes `hiddenIdleCount` strictly from authoritative full Idle total minus currently
     * loaded distinct Idle IDs (§6.3), never substituting rendered row counts.
     */
    fun computeHiddenIdleCount(
        displayIdleTotal: Long,
        loadedDistinctIdleIds: Set<AgentId>,
    ): Long {
        require(displayIdleTotal >= 0L) {
            "displayIdleTotal must be non-negative (got $displayIdleTotal)."
        }
        val loadedCount = loadedDistinctIdleIds.size.toLong()
        return if (displayIdleTotal <= loadedCount) 0L else displayIdleTotal - loadedCount
    }

    /** Overload computing `hiddenIdleCount` directly from live-corrected [DisplayFourBucketCounts]. */
    fun computeHiddenIdleCount(
        displayCounts: DisplayFourBucketCounts,
        loadedDistinctIdleIds: Set<AgentId>,
    ): Long = computeHiddenIdleCount(
        displayIdleTotal = displayCounts.idle.total,
        loadedDistinctIdleIds = loadedDistinctIdleIds,
    )

    /**
     * Applies aligned `ActiveSet` live correction to a single atomic Sessions
     * `(environmentId, cwdPath, lifecycle)` partition (§5.2).
     */
    fun correctSessionGroupAggregateAligned(
        key: SessionGroupAggregateKey,
        durableAggregate: DurableSessionGroupAggregate,
        activeAgents: Collection<AgentProjection>,
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplaySessionGroupAggregate> = applySessionGroupLiveCorrection(
        key = key,
        durableAggregate = durableAggregate,
        activeSet = activeAgents,
        aligned = aligned,
    )

    /**
     * Applies aligned `ActiveSet` live correction to a combined `(environmentId, cwdPath)`
     * [DurableSessionGroupAggregate] filtered by [filter] (§5.2).
     */
    fun correctSessionGroupAggregateAligned(
        cwd: AgentCwd,
        durableAggregate: DurableSessionGroupAggregate,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplaySessionGroupAggregate> {
        if (!aligned) {
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        }
        val deduped = deduplicateActiveAgents(activeAgents)
            ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.DuplicateConflictingActiveAgent)

        val durablePlainCapacity =
            durableAggregate.total - durableAggregate.durableAwaitCount - durableAggregate.durableErrorCount
        var activeAwait = 0L
        var activeError = 0L
        var activePlain = 0L

        for (projection in deduped) {
            if (!projection.identity.isRoot || projection.live !is LiveTurnState.Active) continue
            val lifecycleKind = projection.durable.lifecycle?.kind
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
            if (projection.durable.cwd != cwd || !filter.matches(lifecycleKind)) continue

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

    /**
     * Combines all per-lifecycle [SessionGroupAggregateKey] partitions matching ([cwd], [filter])
     * and applies per-lifecycle aligned `ActiveSet` correction without double-counting (§5.2).
     */
    fun correctSessionGroupAggregateAligned(
        cwd: AgentCwd,
        durableByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplaySessionGroupAggregate> {
        if (!aligned) {
            return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.NotAligned)
        }
        var total = 0L
        var runningCount = 0L
        var durableAwaitCount = 0L
        var durableErrorCount = 0L
        var latestUpdatedAt: Instant? = null

        for (lifecycleKind in SessionLifecycleKind.entries) {
            if (!filter.matches(lifecycleKind)) continue
            val key = SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind)
            val durablePart = durableByKey[key] ?: DurableSessionGroupAggregate.Zero
            val displayPart = when (
                val partResult = applySessionGroupLiveCorrection(
                    key = key,
                    durableAggregate = durablePart,
                    activeSet = activeAgents,
                    aligned = true,
                )
            ) {
                is AlignedAggregateResult.Exact -> partResult.value
                is AlignedAggregateResult.Unaligned -> return partResult
            }
            total = checkedAddNonNegative(total, displayPart.total)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            runningCount = checkedAddNonNegative(runningCount, displayPart.runningCount)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            durableAwaitCount = checkedAddNonNegative(durableAwaitCount, displayPart.durableAwaitCount)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            durableErrorCount = checkedAddNonNegative(durableErrorCount, displayPart.durableErrorCount)
                ?: return AlignedAggregateResult.Unaligned(AggregateMisalignmentReason.CountOverflow)
            latestUpdatedAt = maxInstantOrNull(latestUpdatedAt, displayPart.latestUpdatedAt)
        }

        return AlignedAggregateResult.Exact(
            DisplaySessionGroupAggregate(
                total = total,
                runningCount = runningCount,
                durableAwaitCount = durableAwaitCount,
                durableErrorCount = durableErrorCount,
                latestUpdatedAt = if (total == 0L) null else latestUpdatedAt,
            ),
        )
    }

    /** Direct aligned [DisplaySessionGroupAggregate] derivation for a single `(cwd, filter)` aggregate (§5.2). */
    fun correctSessionGroupAggregate(
        cwd: AgentCwd,
        durableAggregate: DurableSessionGroupAggregate,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): DisplaySessionGroupAggregate = when (
        val result = correctSessionGroupAggregateAligned(
            cwd = cwd,
            durableAggregate = durableAggregate,
            activeAgents = activeAgents,
            filter = filter,
            aligned = true,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Session group durable aggregate and activeAgents are unaligned for $cwd: ${result.reason}.",
        )
    }

    /** Direct aligned [DisplaySessionGroupAggregate] derivation from per-lifecycle map (§5.2). */
    fun correctSessionGroupAggregate(
        cwd: AgentCwd,
        durableByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): DisplaySessionGroupAggregate = when (
        val result = correctSessionGroupAggregateAligned(
            cwd = cwd,
            durableByKey = durableByKey,
            activeAgents = activeAgents,
            filter = filter,
            aligned = true,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Session group durable aggregates and activeAgents are unaligned for $cwd: ${result.reason}.",
        )
    }

    /**
     * Derives collapsed environment-parent display aggregate without expanding all session pages
     * or summing `distinctCwdCount` across lifecycles (§5.2).
     */
    fun correctEnvironmentSessionAggregateAligned(
        environmentId: String,
        durableAggregate: DurableEnvironmentSessionAggregate,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplayEnvironmentSessionAggregate> = applyEnvironmentSessionLiveCorrection(
        environmentId = environmentId,
        durableAggregate = durableAggregate,
        activeSet = activeAgents,
        aligned = aligned,
        filter = filter,
    )

    /** Lookup overload resolving [WorkspaceEnvironmentSessionKey] from durable replacements map (§5.2). */
    fun correctEnvironmentSessionAggregateAligned(
        environmentId: String,
        durableByKey: Map<WorkspaceEnvironmentSessionKey, DurableEnvironmentSessionAggregate>,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplayEnvironmentSessionAggregate> {
        val durableAggregate = durableByKey[WorkspaceEnvironmentSessionKey(environmentId, filter)]
            ?: DurableEnvironmentSessionAggregate.Zero
        return correctEnvironmentSessionAggregateAligned(
            environmentId = environmentId,
            durableAggregate = durableAggregate,
            activeAgents = activeAgents,
            filter = filter,
            aligned = aligned,
        )
    }

    /** Direct aligned [DisplayEnvironmentSessionAggregate] derivation for a collapsed environment (§5.2). */
    fun correctEnvironmentSessionAggregate(
        environmentId: String,
        durableAggregate: DurableEnvironmentSessionAggregate,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): DisplayEnvironmentSessionAggregate = when (
        val result = correctEnvironmentSessionAggregateAligned(
            environmentId = environmentId,
            durableAggregate = durableAggregate,
            activeAgents = activeAgents,
            filter = filter,
            aligned = true,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Environment session aggregate and activeAgents are unaligned for '$environmentId': ${result.reason}.",
        )
    }

    /** Direct aligned [DisplayEnvironmentSessionAggregate] lookup overload (§5.2). */
    fun correctEnvironmentSessionAggregate(
        environmentId: String,
        durableByKey: Map<WorkspaceEnvironmentSessionKey, DurableEnvironmentSessionAggregate>,
        activeAgents: Collection<AgentProjection>,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): DisplayEnvironmentSessionAggregate = when (
        val result = correctEnvironmentSessionAggregateAligned(
            environmentId = environmentId,
            durableByKey = durableByKey,
            activeAgents = activeAgents,
            filter = filter,
            aligned = true,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Environment session aggregate and activeAgents are unaligned for '$environmentId': ${result.reason}.",
        )
    }

    /** Applies aligned `ActiveSet` live correction to a Subagents direct-parent aggregate (§5.2, §6.3). */
    fun correctSubagentParentAggregateAligned(
        parentAgentId: AgentId,
        durableAggregate: DurableSubagentParentAggregate,
        activeAgents: Collection<AgentProjection>,
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplaySubagentParentAggregate> = applySubagentParentLiveCorrection(
        parentAgentId = parentAgentId,
        durableAggregate = durableAggregate,
        activeSet = activeAgents,
        aligned = aligned,
    )

    /** Direct aligned [DisplaySubagentParentAggregate] derivation (§5.2, §6.3). */
    fun correctSubagentParentAggregate(
        parentAgentId: AgentId,
        durableAggregate: DurableSubagentParentAggregate,
        activeAgents: Collection<AgentProjection>,
    ): DisplaySubagentParentAggregate = when (
        val result = correctSubagentParentAggregateAligned(
            parentAgentId = parentAgentId,
            durableAggregate = durableAggregate,
            activeAgents = activeAgents,
            aligned = true,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Subagent parent aggregate and activeAgents are unaligned for $parentAgentId: ${result.reason}.",
        )
    }

    /**
     * Derives personal direct subagents for [parentAgentId] strictly per §6.3:
     * - `required = durable AwaitPending ∪ Active direct children`, deduplicated and sorted by `AgentId ASC`;
     * - `history` = remaining entries from [historyEntries] resolved in [agentsById], excluding
     *   items already placed in `required`, deduplicated and sorted by `activityAt DESC NULLS LAST, agentId DESC`.
     */
    fun derivePersonalDirectSubagents(
        parentAgentId: AgentId,
        activeAgents: Collection<AgentProjection>,
        historyEntries: List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>,
        agentsById: Map<AgentId, AgentProjection>,
    ): PersonalDirectSubagentsDerivation {
        val requiredById = LinkedHashMap<AgentId, AgentProjection>()

        for (projection in activeAgents) {
            if (projection.identity.parentAgentId != parentAgentId) continue
            val normalized = agentsById[projection.identity.agentId] ?: projection
            if (normalized.identity.parentAgentId != parentAgentId) continue
            if (normalized.live is LiveTurnState.Active || normalized.durable.awaitingEvent) {
                requiredById[normalized.identity.agentId] = normalized
            }
        }
        for (projection in agentsById.values) {
            if (projection.identity.parentAgentId != parentAgentId) continue
            if (projection.durable.awaitingEvent || projection.live is LiveTurnState.Active) {
                requiredById[projection.identity.agentId] = projection
            }
        }

        val required = requiredById.values.sortedBy { it.identity.agentId }

        val historyById = LinkedHashMap<AgentId, AgentProjection>(historyEntries.size)
        for (entry in historyEntries) {
            if (entry.id in requiredById) continue
            val projection = agentsById[entry.id] ?: continue
            if (projection.identity.parentAgentId != parentAgentId) continue
            if (projection.durable.awaitingEvent || projection.live is LiveTurnState.Active) continue
            historyById[entry.id] = projection
        }

        val history = historyById.values.sortedBy { projection ->
            DurableSortKey.ActivityAtDescAgentKey.fromDurable(projection.durable)
        }

        return PersonalDirectSubagentsDerivation(
            parentAgentId = parentAgentId,
            required = required,
            history = history,
        )
    }

    /**
     * Applies aligned `ActiveSet` live correction to a Schedules environment parent aggregate
     * deduplicated strictly by scheduled root (§5.2).
     */
    fun correctScheduleEnvironmentAggregateAligned(
        environmentId: String,
        durableAggregate: DurableScheduleEnvironmentAggregate,
        activeAgents: Collection<AgentProjection>,
        aligned: Boolean = true,
    ): AlignedAggregateResult<DisplayScheduleEnvironmentAggregate> = applyScheduleEnvironmentLiveCorrection(
        environmentId = environmentId,
        durableAggregate = durableAggregate,
        activeSet = activeAgents,
        aligned = aligned,
    )

    /** Direct aligned [DisplayScheduleEnvironmentAggregate] derivation deduplicated by root (§5.2). */
    fun correctScheduleEnvironmentAggregate(
        environmentId: String,
        durableAggregate: DurableScheduleEnvironmentAggregate,
        activeAgents: Collection<AgentProjection>,
    ): DisplayScheduleEnvironmentAggregate = when (
        val result = correctScheduleEnvironmentAggregateAligned(
            environmentId = environmentId,
            durableAggregate = durableAggregate,
            activeAgents = activeAgents,
            aligned = true,
        )
    ) {
        is AlignedAggregateResult.Exact -> result.value
        is AlignedAggregateResult.Unaligned -> throw IllegalStateException(
            "Schedule environment aggregate and activeAgents are unaligned for '$environmentId': ${result.reason}.",
        )
    }

    /**
     * Enforces §5.2 monotonic `max(updatedAt)` hot path for a Sessions group: updates only when
     * [memberRemainedInGroup] is true, [newUpdatedAt] is non-decreasing relative to [previousUpdatedAt],
     * and [current] is complete, non-empty, continuous, and aligned; otherwise returns
     * [MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate].
     */
    fun applyMonotonicLatestUpdatedAt(
        current: DurableSessionGroupAggregate?,
        previousUpdatedAt: Instant?,
        newUpdatedAt: Instant?,
        memberRemainedInGroup: Boolean,
        hasCompleteContinuousAlignedAggregate: Boolean,
    ): MonotonicLatestUpdatedAtResult<DurableSessionGroupAggregate> {
        if (!memberRemainedInGroup || !isUpdatedAtNonDecreasing(previousUpdatedAt, newUpdatedAt)) {
            return MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate
        }
        return applyContractMonotonicLatestUpdatedAt(
            current = current,
            candidateUpdatedAt = newUpdatedAt,
            hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
        )
    }

    /**
     * Enforces §5.2 monotonic `max(updatedAt)` hot path for a Sessions group from pre/post
     * [RootIndexFacts], verifying bucket/group/lifecycle/indicator stability and non-decreasing
     * `updatedAt` via [isMonotonicUpdatedAtStep].
     */
    fun applyMonotonicLatestUpdatedAt(
        current: DurableSessionGroupAggregate?,
        before: RootIndexFacts?,
        after: RootIndexFacts?,
        hasCompleteContinuousAlignedAggregate: Boolean,
    ): MonotonicLatestUpdatedAtResult<DurableSessionGroupAggregate> {
        if (!isMonotonicUpdatedAtStep(before, after)) {
            return MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate
        }
        return applyContractMonotonicLatestUpdatedAt(
            current = current,
            candidateUpdatedAt = after?.updatedAt,
            hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
        )
    }

    /**
     * Enforces §5.2 monotonic `max(updatedAt)` hot path for a Sessions environment parent: updates
     * only when [memberRemainedInEnvironment] is true, [newUpdatedAt] is non-decreasing relative to
     * [previousUpdatedAt], and [current] is complete, non-empty, continuous, and aligned.
     */
    fun applyMonotonicLatestUpdatedAt(
        current: DurableEnvironmentSessionAggregate?,
        previousUpdatedAt: Instant?,
        newUpdatedAt: Instant?,
        memberRemainedInEnvironment: Boolean,
        hasCompleteContinuousAlignedAggregate: Boolean,
    ): MonotonicLatestUpdatedAtResult<DurableEnvironmentSessionAggregate> {
        if (!memberRemainedInEnvironment || !isUpdatedAtNonDecreasing(previousUpdatedAt, newUpdatedAt)) {
            return MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate
        }
        return applyContractMonotonicLatestUpdatedAt(
            current = current,
            candidateUpdatedAt = newUpdatedAt,
            hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
        )
    }

    /**
     * Enforces §5.2 monotonic `max(updatedAt)` hot path for a Sessions environment parent from
     * pre/post [RootIndexFacts], disqualifying cross-cwd or count-changing transitions.
     */
    fun applyMonotonicLatestUpdatedAt(
        current: DurableEnvironmentSessionAggregate?,
        before: RootIndexFacts?,
        after: RootIndexFacts?,
        hasCompleteContinuousAlignedAggregate: Boolean,
    ): MonotonicLatestUpdatedAtResult<DurableEnvironmentSessionAggregate> {
        if (!isMonotonicUpdatedAtStep(before, after)) {
            return MonotonicLatestUpdatedAtResult.RequiresAuthoritativeAggregate
        }
        return applyContractMonotonicLatestUpdatedAt(
            current = current,
            candidateUpdatedAt = after?.updatedAt,
            hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
        )
    }
}

internal fun correctTasksFourBuckets(
    durableByKey: Map<TasksAggregateKey, DurableBucketCounts>,
    activeAgents: Collection<AgentProjection>,
    filter: RootLifecycleFilter,
    environmentId: String? = null,
): DisplayFourBucketCounts = WorkspaceAggregateCorrector.correctTasksFourBuckets(
    durableByKey = durableByKey,
    activeAgents = activeAgents,
    filter = filter,
    environmentId = environmentId,
)

internal fun correctTasksFourBucketsAligned(
    durableByKey: Map<TasksAggregateKey, DurableBucketCounts>,
    activeAgents: Collection<AgentProjection>,
    aligned: Boolean,
    filter: RootLifecycleFilter = RootLifecycleFilter(),
    environmentId: String? = null,
): AlignedAggregateResult<DisplayFourBucketCounts> = WorkspaceAggregateCorrector.correctTasksFourBucketsAligned(
    durableByKey = durableByKey,
    activeAgents = activeAgents,
    aligned = aligned,
    filter = filter,
    environmentId = environmentId,
)

internal fun computeHiddenIdleCount(
    displayIdleTotal: Long,
    loadedDistinctIdleIds: Set<AgentId>,
): Long = WorkspaceAggregateCorrector.computeHiddenIdleCount(
    displayIdleTotal = displayIdleTotal,
    loadedDistinctIdleIds = loadedDistinctIdleIds,
)

internal fun correctSessionGroupAggregate(
    cwd: AgentCwd,
    durableAggregate: DurableSessionGroupAggregate,
    activeAgents: Collection<AgentProjection>,
    filter: RootLifecycleFilter = RootLifecycleFilter(),
): DisplaySessionGroupAggregate = WorkspaceAggregateCorrector.correctSessionGroupAggregate(
    cwd = cwd,
    durableAggregate = durableAggregate,
    activeAgents = activeAgents,
    filter = filter,
)

internal fun correctSessionGroupAggregate(
    cwd: AgentCwd,
    durableByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
    activeAgents: Collection<AgentProjection>,
    filter: RootLifecycleFilter = RootLifecycleFilter(),
): DisplaySessionGroupAggregate = WorkspaceAggregateCorrector.correctSessionGroupAggregate(
    cwd = cwd,
    durableByKey = durableByKey,
    activeAgents = activeAgents,
    filter = filter,
)

internal fun correctEnvironmentSessionAggregate(
    environmentId: String,
    durableAggregate: DurableEnvironmentSessionAggregate,
    activeAgents: Collection<AgentProjection>,
    filter: RootLifecycleFilter = RootLifecycleFilter(),
): DisplayEnvironmentSessionAggregate = WorkspaceAggregateCorrector.correctEnvironmentSessionAggregate(
    environmentId = environmentId,
    durableAggregate = durableAggregate,
    activeAgents = activeAgents,
    filter = filter,
)

internal fun correctSubagentParentAggregate(
    parentAgentId: AgentId,
    durableAggregate: DurableSubagentParentAggregate,
    activeAgents: Collection<AgentProjection>,
): DisplaySubagentParentAggregate = WorkspaceAggregateCorrector.correctSubagentParentAggregate(
    parentAgentId = parentAgentId,
    durableAggregate = durableAggregate,
    activeAgents = activeAgents,
)

internal fun derivePersonalDirectSubagents(
    parentAgentId: AgentId,
    activeAgents: Collection<AgentProjection>,
    historyEntries: List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>,
    agentsById: Map<AgentId, AgentProjection>,
): PersonalDirectSubagentsDerivation = WorkspaceAggregateCorrector.derivePersonalDirectSubagents(
    parentAgentId = parentAgentId,
    activeAgents = activeAgents,
    historyEntries = historyEntries,
    agentsById = agentsById,
)

internal fun correctScheduleEnvironmentAggregate(
    environmentId: String,
    durableAggregate: DurableScheduleEnvironmentAggregate,
    activeAgents: Collection<AgentProjection>,
): DisplayScheduleEnvironmentAggregate = WorkspaceAggregateCorrector.correctScheduleEnvironmentAggregate(
    environmentId = environmentId,
    durableAggregate = durableAggregate,
    activeAgents = activeAgents,
)

internal fun applyMonotonicLatestUpdatedAt(
    current: DurableSessionGroupAggregate?,
    previousUpdatedAt: Instant?,
    newUpdatedAt: Instant?,
    memberRemainedInGroup: Boolean,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableSessionGroupAggregate> =
    WorkspaceAggregateCorrector.applyMonotonicLatestUpdatedAt(
        current = current,
        previousUpdatedAt = previousUpdatedAt,
        newUpdatedAt = newUpdatedAt,
        memberRemainedInGroup = memberRemainedInGroup,
        hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
    )

internal fun applyMonotonicLatestUpdatedAt(
    current: DurableSessionGroupAggregate?,
    before: RootIndexFacts?,
    after: RootIndexFacts?,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableSessionGroupAggregate> =
    WorkspaceAggregateCorrector.applyMonotonicLatestUpdatedAt(
        current = current,
        before = before,
        after = after,
        hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
    )

internal fun applyMonotonicLatestUpdatedAt(
    current: DurableEnvironmentSessionAggregate?,
    previousUpdatedAt: Instant?,
    newUpdatedAt: Instant?,
    memberRemainedInEnvironment: Boolean,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableEnvironmentSessionAggregate> =
    WorkspaceAggregateCorrector.applyMonotonicLatestUpdatedAt(
        current = current,
        previousUpdatedAt = previousUpdatedAt,
        newUpdatedAt = newUpdatedAt,
        memberRemainedInEnvironment = memberRemainedInEnvironment,
        hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
    )

internal fun applyMonotonicLatestUpdatedAt(
    current: DurableEnvironmentSessionAggregate?,
    before: RootIndexFacts?,
    after: RootIndexFacts?,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableEnvironmentSessionAggregate> =
    WorkspaceAggregateCorrector.applyMonotonicLatestUpdatedAt(
        current = current,
        before = before,
        after = after,
        hasCompleteContinuousAlignedAggregate = hasCompleteContinuousAlignedAggregate,
    )

private fun sumDurableTasksFourBuckets(
    durableByKey: Map<TasksAggregateKey, DurableBucketCounts>,
    filter: RootLifecycleFilter,
    environmentId: String?,
): DurableFourBucketCounts? {
    val totals = LongArray(4)
    val awaits = LongArray(4)
    val errors = LongArray(4)

    for ((key, counts) in durableByKey) {
        if (!filter.matches(key.lifecycleKind)) continue
        if (environmentId != null && key.environmentId != environmentId) continue
        val idx = key.bucket.bucketIndex()
        totals[idx] = checkedAddNonNegative(totals[idx], counts.total) ?: return null
        awaits[idx] = checkedAddNonNegative(awaits[idx], counts.durableAwaitCount) ?: return null
        errors[idx] = checkedAddNonNegative(errors[idx], counts.durableErrorCount) ?: return null
    }

    return DurableFourBucketCounts(
        awaitingReply = DurableBucketCounts(
            total = totals[0],
            durableAwaitCount = awaits[0],
            durableErrorCount = errors[0],
        ),
        running = DurableBucketCounts(
            total = totals[1],
            durableAwaitCount = awaits[1],
            durableErrorCount = errors[1],
        ),
        error = DurableBucketCounts(
            total = totals[2],
            durableAwaitCount = awaits[2],
            durableErrorCount = errors[2],
        ),
        idle = DurableBucketCounts(
            total = totals[3],
            durableAwaitCount = awaits[3],
            durableErrorCount = errors[3],
        ),
    )
}

private fun TaskSessionStatus.bucketIndex(): Int = when (this) {
    TaskSessionStatus.AwaitingReply -> 0
    TaskSessionStatus.Running -> 1
    TaskSessionStatus.Error -> 2
    TaskSessionStatus.Idle -> 3
}

private fun deduplicateActiveAgents(activeAgents: Collection<AgentProjection>): List<AgentProjection>? {
    val byId = LinkedHashMap<AgentId, AgentProjection>(activeAgents.size)
    for (entry in activeAgents) {
        val previous = byId.put(entry.identity.agentId, entry)
        if (previous != null && previous != entry) {
            return null
        }
    }
    return byId.values.toList()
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
