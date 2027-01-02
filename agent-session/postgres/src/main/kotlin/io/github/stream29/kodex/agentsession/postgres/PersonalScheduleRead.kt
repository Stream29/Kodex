package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection

/**
 * Validated G73 personal-workspace same-RR Schedule query request (§2.6, §5.1–§5.6, U13).
 *
 * Wraps [PersonalScheduleKeysetPageRequest] (`1..200`, default `50`, frozen [QuerySegmentBounds]
 * and strict exclusive cursor in `schedule_id ASC`) together with bounded aggregate budgets for
 * [ScheduleDurableAggregates.readForKeys]. Strictly independent from CLI full `summaries` and
 * `ScheduleOrder`.
 */
public data class PersonalScheduleReadRequest(
    public val page: PersonalScheduleKeysetPageRequest = PersonalScheduleKeysetPageRequest(),
    public val maxAggregateRoots: Int = DefaultMaxScheduleAggregateRoots,
    public val maxAggregateEnvironments: Int = DefaultMaxScheduleAggregateEnvironments,
    public val aggregateBatchSize: Int = ScheduleDurableAggregateBatchSize,
) {
    init {
        require(maxAggregateRoots >= 1) {
            "PersonalScheduleReadRequest.maxAggregateRoots must be >= 1, got $maxAggregateRoots."
        }
        require(maxAggregateEnvironments >= 1) {
            "PersonalScheduleReadRequest.maxAggregateEnvironments must be >= 1, got $maxAggregateEnvironments."
        }
        require(aggregateBatchSize in 1..ScheduleDurableAggregateBatchSize) {
            "PersonalScheduleReadRequest.aggregateBatchSize must be in 1..$ScheduleDurableAggregateBatchSize, got $aggregateBatchSize."
        }
    }

    public val queryKey: PersonalQueryKey.Schedules
        get() = page.queryKey

    public val segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey>
        get() = page.segment

    public val afterKeyExclusive: DurableSortKey.ScheduleIdAscKey?
        get() = page.afterKeyExclusive

    public val limit: Int
        get() = page.limit
}

/**
 * Authoritative whole-query durable totals for one personal [PersonalQueryKey.Schedules] filter
 * captured in the exact same primary `REPEATABLE READ READ ONLY` snapshot `Hq` (§5.2, §5.4, U13).
 *
 * Computed directly over the complete filtered durable set independent of `segment`,
 * `afterKeyExclusive`, and `limit` — never inferred from a single page slice. Root-level totals
 * ([distinctRootCount], [durableAwaitCount], [durableErrorCount]) deduplicate strictly by
 * scheduled root so multiple schedules on one root never double-count that root.
 */
public data class PersonalScheduleQueryTotals(
    public val totalScheduleCount: Long,
    public val distinctRootCount: Long,
    public val distinctEnvironmentCount: Long,
    public val durableAwaitCount: Long,
    public val durableErrorCount: Long,
) {
    init {
        require(totalScheduleCount >= 0L) {
            "PersonalScheduleQueryTotals.totalScheduleCount must be non-negative, got $totalScheduleCount."
        }
        require(distinctRootCount >= 0L) {
            "PersonalScheduleQueryTotals.distinctRootCount must be non-negative, got $distinctRootCount."
        }
        require(distinctEnvironmentCount >= 0L) {
            "PersonalScheduleQueryTotals.distinctEnvironmentCount must be non-negative, got $distinctEnvironmentCount."
        }
        require(durableAwaitCount >= 0L) {
            "PersonalScheduleQueryTotals.durableAwaitCount must be non-negative, got $durableAwaitCount."
        }
        require(durableErrorCount >= 0L) {
            "PersonalScheduleQueryTotals.durableErrorCount must be non-negative, got $durableErrorCount."
        }
        require(distinctRootCount <= totalScheduleCount) {
            "PersonalScheduleQueryTotals.distinctRootCount ($distinctRootCount) cannot exceed totalScheduleCount ($totalScheduleCount)."
        }
        require(distinctEnvironmentCount <= distinctRootCount) {
            "PersonalScheduleQueryTotals.distinctEnvironmentCount ($distinctEnvironmentCount) cannot exceed distinctRootCount ($distinctRootCount)."
        }
        if (totalScheduleCount == 0L) {
            require(distinctRootCount == 0L && distinctEnvironmentCount == 0L) {
                "Zero totalScheduleCount requires zero distinctRootCount and distinctEnvironmentCount."
            }
        } else {
            require(distinctRootCount >= 1L && distinctEnvironmentCount >= 1L) {
                "Positive totalScheduleCount ($totalScheduleCount) requires >= 1 distinct root and environment."
            }
        }
        require(durableAwaitCount <= distinctRootCount - durableErrorCount) {
            "PersonalScheduleQueryTotals.durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) " +
                "cannot exceed distinctRootCount ($distinctRootCount)."
        }
    }
}

/**
 * Authoritative G73 personal-workspace durable Schedule query snapshot captured under a single
 * primary `REPEATABLE READ READ ONLY` cut `Hq` (§2.6, §5.1–§5.6, U13).
 *
 * Combines:
 * - [page]: strictly ascending `schedule_id ASC` keyset slice and [QueryPageInfo];
 * - [queryTotals]: authoritative whole-query schedule/root/environment totals across all segments;
 * - [rootAgents]: exact 1-to-1 owned root [AgentRead] (`D + committedTurnClock`, zero fabricated `L`)
 *   for every distinct `rootAgentId` referenced by [page];
 * - [aggregates]: complete target-scoped root and environment atomic durable replacements from
 *   [ScheduleDurableAggregates.readForKeys], deduplicated by root with zero non-target leakage.
 */
public data class PersonalScheduleSnapshot(
    public val page: PersonalScheduleKeysetSlice,
    public val queryTotals: PersonalScheduleQueryTotals,
    public val rootAgents: Map<AgentId, AgentRead>,
    public val aggregates: ScheduleDurableAggregateReplacements,
) {
    init {
        val filter = page.queryKey
        val filterEnvId = filter.environmentId
        val filterRootId = filter.rootAgentId
        val pageSize = page.schedules.size.toLong()
        require(pageSize <= queryTotals.totalScheduleCount) {
            "Page schedule size ($pageSize) cannot exceed authoritative totalScheduleCount (${queryTotals.totalScheduleCount})."
        }
        require(page.distinctRootAgentIds.size.toLong() <= queryTotals.distinctRootCount) {
            "Page distinctRootAgentIds (${page.distinctRootAgentIds.size}) cannot exceed authoritative distinctRootCount (${queryTotals.distinctRootCount})."
        }
        if (page.pageInfo.hasMore) {
            require(pageSize < queryTotals.totalScheduleCount) {
                "hasMore == true requires page size ($pageSize) < totalScheduleCount (${queryTotals.totalScheduleCount})."
            }
        }
        val effectiveAfter = page.afterKeyExclusive ?: page.segment.segmentStartExclusive
        if (effectiveAfter == null && !page.pageInfo.hasMore) {
            require(pageSize == queryTotals.totalScheduleCount) {
                "Complete initial page without hasMore must match totalScheduleCount (${queryTotals.totalScheduleCount}), got $pageSize."
            }
            require(page.distinctRootAgentIds.size.toLong() == queryTotals.distinctRootCount) {
                "Complete initial page without hasMore must match distinctRootCount (${queryTotals.distinctRootCount}), got ${page.distinctRootAgentIds.size}."
            }
        }
        if (filterRootId != null) {
            require(queryTotals.distinctRootCount <= 1L && queryTotals.distinctEnvironmentCount <= 1L) {
                "Root-filtered schedule query cannot exceed 1 distinct root/environment (got roots=${queryTotals.distinctRootCount}, envs=${queryTotals.distinctEnvironmentCount})."
            }
        }
        if (filterEnvId != null) {
            require(queryTotals.distinctEnvironmentCount <= 1L) {
                "Environment-filtered schedule query cannot exceed 1 distinct environment (got ${queryTotals.distinctEnvironmentCount})."
            }
            require(aggregates.environments.keys == setOf(filterEnvId)) {
                "Environment-filtered schedule snapshot must carry exact environment replacement for '$filterEnvId', got ${aggregates.environments.keys}."
            }
        }
        require(rootAgents.keys == page.distinctRootAgentIds) {
            "PersonalScheduleSnapshot.rootAgents keys (${rootAgents.keys}) must equal page.distinctRootAgentIds (${page.distinctRootAgentIds})."
        }
        val pageCountByRoot = HashMap<AgentId, Long>(page.distinctRootAgentIds.size)
        for (schedule in page.schedules) {
            pageCountByRoot[schedule.rootAgentId] = (pageCountByRoot[schedule.rootAgentId] ?: 0L) + 1L
        }
        for (rootId in page.distinctRootAgentIds) {
            val read = rootAgents.getValue(rootId)
            require(read.identity.isRoot && read.identity.agentId == rootId && read.identity.rootAgentId == rootId) {
                "Root AgentRead for schedule root $rootId must be a self-rooted root identity (got ${read.identity})."
            }
            require(read.durable.lifecycle == SessionLifecycle.Scheduled) {
                "Schedule root $rootId must carry SessionLifecycle.Scheduled (got ${read.durable.lifecycle})."
            }
            if (filterEnvId != null) {
                require(read.durable.cwd.environmentId == filterEnvId) {
                    "Schedule root $rootId environment '${read.durable.cwd.environmentId}' != filtered '$filterEnvId'."
                }
            }
            if (filterRootId != null) {
                require(rootId == filterRootId) {
                    "Schedule root $rootId != filtered $filterRootId."
                }
            }
            val replacement = aggregates.roots[rootId]
            require(replacement is ScheduleRootAggregateReplacement.Scheduled) {
                "Schedule root $rootId on page must have Scheduled aggregate replacement (got $replacement)."
            }
            require(matchesRootDurableState(read, replacement.rootState)) {
                "Schedule root $rootId AgentRead durable state drifted from ScheduleDurableAggregates rootState in same RR."
            }
            val pageRootSchedules = pageCountByRoot.getValue(rootId)
            require(replacement.scheduleCount >= pageRootSchedules) {
                "Schedule root $rootId aggregate scheduleCount (${replacement.scheduleCount}) < page schedule count ($pageRootSchedules)."
            }
            val envAggregate = aggregates.environments[read.durable.cwd.environmentId]
            require(envAggregate != null && envAggregate.distinctRootCount >= 1L) {
                "Schedule root $rootId environment '${read.durable.cwd.environmentId}' must have a non-empty environment aggregate."
            }
        }
        for ((rootId, replacement) in aggregates.roots) {
            if (filterRootId != null) {
                require(rootId == filterRootId) {
                    "Root-filtered snapshot leaked unexpected root replacement $rootId (expected $filterRootId)."
                }
            }
            if (filterEnvId != null) {
                val rootEnv = replacement.rootState?.environmentId
                require(rootEnv == null || rootEnv == filterEnvId) {
                    "Environment-filtered snapshot leaked root $rootId from environment '$rootEnv' (expected '$filterEnvId')."
                }
            }
        }
    }

    public val queryKey: PersonalQueryKey.Schedules
        get() = page.queryKey

    public val segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey>
        get() = page.segment

    public val afterKeyExclusive: DurableSortKey.ScheduleIdAscKey?
        get() = page.afterKeyExclusive

    public val schedules: List<ScheduleProjection>
        get() = page.schedules

    public val pageInfo: QueryPageInfo<DurableSortKey.ScheduleIdAscKey>
        get() = page.pageInfo

    public val prefixEntries: List<QueryPrefixEntry<Long, DurableSortKey.ScheduleIdAscKey>>
        get() = page.prefixEntries
}

/**
 * Lossless outcome of composing one G73 personal Schedule durable read inside an already-open
 * [PersonalQueryContext] (§5.3, U13).
 *
 * Preserves [Unauthorized], [PrincipalUnavailable], and [Corrupted] (including exact
 * [ProjectionResyncReason]) without collapsing missing proof, unauthorized callers, or corruption
 * into an empty [Ready] page.
 */
public sealed interface PersonalScheduleContextReadOutcome {
    public data class Ready(
        public val owner: ProjectionOwner,
        public val snapshot: PersonalScheduleSnapshot,
    ) : PersonalScheduleContextReadOutcome

    /** Caller is not authorized for self-only personal + schedule domain reads (§4.5, §5.3). */
    public data class Unauthorized(
        public val owner: ProjectionOwner,
    ) : PersonalScheduleContextReadOutcome

    /** Owner user or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalScheduleContextReadOutcome

    /** Aggregate budget exceeded or durable consistency violation detected; fail closed to Resync. */
    public data class Corrupted(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason = ProjectionResyncReason.JournalCorruption,
    ) : PersonalScheduleContextReadOutcome
}

/**
 * Same-RR G73 personal-workspace durable Schedule query composer built strictly on top of
 * [PersonalQuerySnapshot.execute], [PersonalScheduleKeysetReader], [ScheduleDurableAggregates.readForKeys],
 * and [PersonalQueryContext.readOwnedAgents] (§2.6, §5.1–§5.6, U13).
 *
 * Invariants:
 * - Executes every read (`Hq`, keyset page, whole-query totals, deduplicated root `D + committedTurnClock`,
 *   and atomic root/environment durable replacements) inside the single primary `REPEATABLE READ READ ONLY`
 *   snapshot managed by [PersonalQuerySnapshot.execute]; never opens secondary transactions, never fabricates
 *   `H` or `L`, never touches `h_resource` or Redis, and never creates caches.
 * - Enforces self-only [AgentAction.Personal] (`AgentScope.Self`) and [AgentAction.Schedule] domain
 *   permissions and routes all sub-readers through their authenticated `caller: UserContext` overloads.
 * - Guarantees every schedule returned on the page has a verified matching owned root `AgentRead`
 *   (`D + committedTurnClock`) and `Scheduled` root/environment aggregate at the same `Hq`; missing,
 *   mismatched, or unauthorized roots fail closed instead of dropping rows or succeeding with an empty list.
 * - Strictly separate from CLI full `summaries` (`ScheduleOrder`), RPC/routing, and client reducers.
 */
public object PersonalScheduleRead {
    /**
     * Returns a composable [PersonalQueryReader] that executes [readInContext] on the caller's active
     * [PersonalQueryContext] while propagating corruption directly to [PersonalQueryReadOutcome.Corrupted]
     * and preserving [PersonalScheduleContextReadOutcome.Unauthorized] /
     * [PersonalScheduleContextReadOutcome.PrincipalUnavailable] losslessly.
     */
    public fun asPersonalQueryReader(
        request: PersonalScheduleReadRequest = PersonalScheduleReadRequest(),
    ): PersonalQueryReader<PersonalScheduleContextReadOutcome> = PersonalQueryReader { context ->
        when (val outcome = readInContext(context, request)) {
            is PersonalScheduleContextReadOutcome.Corrupted ->
                PersonalQueryReadOutcome.Corrupted(outcome.reason)
            is PersonalScheduleContextReadOutcome.Ready,
            is PersonalScheduleContextReadOutcome.Unauthorized,
            is PersonalScheduleContextReadOutcome.PrincipalUnavailable,
            -> PersonalQueryReadOutcome.Ready(outcome)
        }
    }

    /**
     * Composes the G73 personal durable Schedule page, authoritative whole-query totals, deduplicated
     * root [AgentRead]s (`D + committedTurnClock`), and atomic root/environment durable replacements
     * inside an already-verified primary RR RO [context].
     */
    public fun readInContext(
        context: PersonalQueryContext,
        request: PersonalScheduleReadRequest = PersonalScheduleReadRequest(),
    ): PersonalScheduleContextReadOutcome {
        val owner = context.owner
        val caller = context.caller
        if (caller.tenantId != owner.tenantId || caller.userId != owner.ownerUserId) {
            return PersonalScheduleContextReadOutcome.Unauthorized(owner)
        }
        if (!isAuthorizedPersonalScheduleReadCaller(caller)) {
            return PersonalScheduleContextReadOutcome.Unauthorized(owner)
        }
        val scope = ProjectionScope.Personal(owner)
        val queryKey = request.queryKey

        val slice = when (
            val pageResult = PersonalScheduleKeysetReader.readSchedulePage(
                connection = context.connection,
                caller = caller,
                request = request.page,
            )
        ) {
            is PersonalScheduleKeysetResult.Ready -> pageResult.value
            is PersonalScheduleKeysetResult.Unauthorized ->
                return PersonalScheduleContextReadOutcome.Unauthorized(owner)
            is PersonalScheduleKeysetResult.PrincipalUnavailable ->
                return PersonalScheduleContextReadOutcome.PrincipalUnavailable(owner)
            is PersonalScheduleKeysetResult.Corrupted ->
                return PersonalScheduleContextReadOutcome.Corrupted(pageResult.scope, pageResult.reason)
        }

        val queryTotals = readAuthoritativeScheduleQueryTotalsOrNull(
            connection = context.connection,
            owner = owner,
            queryKey = queryKey,
        ) ?: return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)

        if (!arePageAndTotalsConsistent(request.page, slice, queryTotals)) {
            return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val idsToLoad = LinkedHashSet<AgentId>(slice.distinctRootAgentIds.size + 1)
        idsToLoad.addAll(slice.orderedDistinctRootAgentIds)
        queryKey.rootAgentId?.let { idsToLoad.add(it) }

        val loadedAgents = when (val agentsOutcome = context.readOwnedAgents(idsToLoad)) {
            is PersonalQueryReadOutcome.Ready -> agentsOutcome.value
            is PersonalQueryReadOutcome.Corrupted ->
                return PersonalScheduleContextReadOutcome.Corrupted(scope, agentsOutcome.reason)
        }

        val pageRootAgents = LinkedHashMap<AgentId, AgentRead>(slice.distinctRootAgentIds.size)
        for (rootId in slice.orderedDistinctRootAgentIds) {
            val read = loadedAgents[rootId]
                ?: return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
            if (!isValidPageScheduleRootRead(read, owner, rootId, queryKey)) {
                return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
            }
            pageRootAgents[rootId] = read
        }

        val aggregateRootIds = LinkedHashSet<AgentId>(slice.distinctRootAgentIds.size + 1)
        aggregateRootIds.addAll(slice.orderedDistinctRootAgentIds)
        val filteredEnvId = queryKey.environmentId
        val filteredRootId = queryKey.rootAgentId
        if (filteredRootId != null && filteredRootId !in aggregateRootIds) {
            val explicitRead = loadedAgents[filteredRootId]
            val shouldRequestExplicitRoot = when {
                explicitRead == null -> true
                !explicitRead.identity.isRoot -> false
                filteredEnvId != null && explicitRead.durable.cwd.environmentId != filteredEnvId -> false
                else -> true
            }
            if (shouldRequestExplicitRoot) {
                aggregateRootIds.add(filteredRootId)
            }
        }

        val aggregateEnvironmentIds: Set<String> = when {
            filteredEnvId != null -> setOf(filteredEnvId)
            filteredRootId != null -> emptySet()
            queryTotals.distinctEnvironmentCount == 0L -> emptySet()
            queryTotals.distinctEnvironmentCount > request.maxAggregateEnvironments.toLong() ->
                return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.DeltaBudgetExceeded)
            else -> when (
                val discovered = readUnfilteredScheduledEnvironments(
                    connection = context.connection,
                    owner = owner,
                    maxEnvironments = request.maxAggregateEnvironments,
                )
            ) {
                is DiscoveredScheduleEnvironments.Ready -> {
                    if (discovered.environmentIds.size.toLong() != queryTotals.distinctEnvironmentCount) {
                        return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                    }
                    for (read in pageRootAgents.values) {
                        if (read.durable.cwd.environmentId !in discovered.environmentIds) {
                            return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                        }
                    }
                    discovered.environmentIds
                }
                DiscoveredScheduleEnvironments.BudgetExceeded ->
                    return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.DeltaBudgetExceeded)
                DiscoveredScheduleEnvironments.Corrupted ->
                    return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
            }
        }

        val replacements = when (
            val aggregateResult = ScheduleDurableAggregates.readForKeys(
                connection = context.connection,
                caller = caller,
                scheduleRootIds = aggregateRootIds,
                scheduleEnvironmentIds = aggregateEnvironmentIds,
                maxRoots = request.maxAggregateRoots,
                maxEnvironments = request.maxAggregateEnvironments,
                batchSize = request.aggregateBatchSize,
            )
        ) {
            is ScheduleDurableAggregateReadResult.Ready -> aggregateResult.replacements
            is ScheduleDurableAggregateReadResult.PrincipalUnavailable ->
                return PersonalScheduleContextReadOutcome.PrincipalUnavailable(owner)
            is ScheduleDurableAggregateReadResult.ResyncRequired ->
                return PersonalScheduleContextReadOutcome.Corrupted(aggregateResult.scope, aggregateResult.reason)
        }

        if (
            !verifyScheduleSnapshotCrossConsistency(
                queryKey = queryKey,
                slice = slice,
                queryTotals = queryTotals,
                pageRootAgents = pageRootAgents,
                loadedAgents = loadedAgents,
                requestedRootIds = aggregateRootIds,
                replacements = replacements,
            )
        ) {
            return PersonalScheduleContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        return PersonalScheduleContextReadOutcome.Ready(
            owner = owner,
            snapshot = PersonalScheduleSnapshot(
                page = slice,
                queryTotals = queryTotals,
                rootAgents = pageRootAgents,
                aggregates = replacements,
            ),
        )
    }

    /**
     * Executes one authorized G73 personal Schedule snapshot read on the caller's already-open
     * primary `REPEATABLE READ READ ONLY` [connection] via [PersonalQuerySnapshot.execute], aligned
     * to authoritative 8-lane `Hq` and optional [minWatermark] (`H_start`) without opening a
     * transaction (§5.3, U13).
     */
    public fun read(
        connection: Connection,
        caller: UserContext,
        request: PersonalScheduleReadRequest = PersonalScheduleReadRequest(),
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalScheduleSnapshot> {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isAuthorizedPersonalScheduleReadCaller(caller)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        val executed = PersonalQuerySnapshot.execute(
            connection = connection,
            caller = caller,
            minWatermark = minWatermark,
            reader = asPersonalQueryReader(request),
        )
        return unwrapPersonalScheduleSnapshotResult(executed)
    }

    /**
     * Convenience overload constructing [PersonalScheduleReadRequest] for [caller] on an already-open
     * primary `REPEATABLE READ READ ONLY` [connection] (§5.3–§5.6, U13).
     */
    public fun read(
        connection: Connection,
        caller: UserContext,
        queryKey: PersonalQueryKey.Schedules = PersonalQueryKey.Schedules(),
        segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.ScheduleIdAscKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalScheduleSnapshot> = read(
        connection = connection,
        caller = caller,
        request = PersonalScheduleReadRequest(
            page = PersonalScheduleKeysetPageRequest(
                queryKey = queryKey,
                segment = segment,
                afterKeyExclusive = afterKeyExclusive,
                limit = limit,
            ),
        ),
        minWatermark = minWatermark,
    )

    /**
     * Delegates to [PersonalQuerySnapshot.execute] on [database] to run one authorized G73 personal
     * Schedule snapshot read inside a single primary `REPEATABLE READ READ ONLY` transaction aligned
     * to `Hq` and optional [minWatermark] (`H_start`), rejecting unauthorized callers before
     * acquiring a JDBC connection (§5.3, U13).
     */
    public suspend fun read(
        database: PostgresDatabase,
        caller: UserContext,
        request: PersonalScheduleReadRequest = PersonalScheduleReadRequest(),
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalScheduleSnapshot> {
        currentCoroutineContext().ensureActive()
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isAuthorizedPersonalScheduleReadCaller(caller)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        val executed = PersonalQuerySnapshot.execute(
            database = database,
            caller = caller,
            minWatermark = minWatermark,
            dispatcher = dispatcher,
            reader = asPersonalQueryReader(request),
        )
        return unwrapPersonalScheduleSnapshotResult(executed)
    }

    /**
     * Convenience overload constructing [PersonalScheduleReadRequest] for [caller] via
     * [PersonalQuerySnapshot.execute] on [database] (§5.3–§5.6, U13).
     */
    public suspend fun read(
        database: PostgresDatabase,
        caller: UserContext,
        queryKey: PersonalQueryKey.Schedules = PersonalQueryKey.Schedules(),
        segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.ScheduleIdAscKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalScheduleSnapshot> = read(
        database = database,
        caller = caller,
        request = PersonalScheduleReadRequest(
            page = PersonalScheduleKeysetPageRequest(
                queryKey = queryKey,
                segment = segment,
                afterKeyExclusive = afterKeyExclusive,
                limit = limit,
            ),
        ),
        minWatermark = minWatermark,
        dispatcher = dispatcher,
    )
}

private sealed interface DiscoveredScheduleEnvironments {
    data class Ready(val environmentIds: Set<String>) : DiscoveredScheduleEnvironments
    data object BudgetExceeded : DiscoveredScheduleEnvironments
    data object Corrupted : DiscoveredScheduleEnvironments
}

private fun unwrapPersonalScheduleSnapshotResult(
    executed: PersonalQuerySnapshotResult<PersonalScheduleContextReadOutcome>,
): PersonalQuerySnapshotResult<PersonalScheduleSnapshot> = when (executed) {
    is PersonalQuerySnapshotResult.Unauthorized -> executed
    is PersonalQuerySnapshotResult.PrincipalUnavailable -> executed
    is PersonalQuerySnapshotResult.BehindMinimumWatermark -> executed
    is PersonalQuerySnapshotResult.Corrupted -> executed
    is PersonalQuerySnapshotResult.Ready -> when (val outcome = executed.value) {
        is PersonalScheduleContextReadOutcome.Ready ->
            PersonalQuerySnapshotResult.Ready(
                owner = executed.owner,
                cut = executed.cut,
                bounds = executed.bounds,
                value = outcome.snapshot,
            )
        is PersonalScheduleContextReadOutcome.Unauthorized ->
            PersonalQuerySnapshotResult.Unauthorized(outcome.owner)
        is PersonalScheduleContextReadOutcome.PrincipalUnavailable ->
            PersonalQuerySnapshotResult.PrincipalUnavailable(outcome.owner)
        is PersonalScheduleContextReadOutcome.Corrupted ->
            PersonalQuerySnapshotResult.Corrupted(
                scope = outcome.scope,
                reason = outcome.reason,
                currentBounds = executed.bounds,
            )
    }
}

private fun isAuthorizedPersonalScheduleReadCaller(caller: UserContext): Boolean {
    if (reviewAgentAccess(caller, AgentAction.Personal) != AgentScope.Self) {
        return false
    }
    if (!caller.canAccessAgent(caller, AgentAction.Personal)) {
        return false
    }
    if (!caller.canAccessAgent(caller, AgentAction.Schedule)) {
        return false
    }
    val bound = currentUserOrNull() ?: return true
    val original = originalAgentCaller()
    if (bound != caller || original != caller) {
        return false
    }
    return original.canAccessAgent(caller, AgentAction.Personal) &&
        original.canAccessAgent(caller, AgentAction.Schedule)
}

private fun readAuthoritativeScheduleQueryTotalsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.Schedules,
): PersonalScheduleQueryTotals? {
    val schedulePredicates = ArrayList<String>(5)
    schedulePredicates += "a.tenant_id = ?"
    schedulePredicates += "a.owner_user_id = ?"
    schedulePredicates += ScheduleReadActiveOwnerGuardSql
    if (queryKey.environmentId != null) {
        schedulePredicates += "a.cwd_environment = ?"
    }
    if (queryKey.rootAgentId != null) {
        schedulePredicates += "s.root_agent_id = ?"
    }

    val orphanPredicates = ArrayList<String>(6)
    orphanPredicates += "a.tenant_id = ?"
    orphanPredicates += "a.owner_user_id = ?"
    orphanPredicates += ScheduleReadActiveOwnerGuardSql
    orphanPredicates += "a.session_type = 'Root.Scheduled'"
    if (queryKey.environmentId != null) {
        orphanPredicates += "a.cwd_environment = ?"
    }
    if (queryKey.rootAgentId != null) {
        orphanPredicates += "a.agent_id = ?"
    }

    val sql = """
        WITH matching_schedules AS (
            SELECT
                s.schedule_id,
                s.root_agent_id,
                a.cwd_environment AS environment_id,
                a.parent_agent_id,
                a.root_agent_id AS agent_root_id,
                a.session_type,
                a.archived_at,
                a.durable_phase
            FROM schedules AS s
            JOIN agents AS a
              ON a.agent_id = s.root_agent_id
            WHERE ${schedulePredicates.joinToString("\n              AND ")}
        ),
        matching_roots AS (
            SELECT
                root_agent_id,
                environment_id,
                parent_agent_id,
                agent_root_id,
                session_type,
                archived_at,
                durable_phase,
                COUNT(*)::bigint AS root_schedule_count
            FROM matching_schedules
            GROUP BY
                root_agent_id,
                environment_id,
                parent_agent_id,
                agent_root_id,
                session_type,
                archived_at,
                durable_phase
        ),
        orphan_scheduled_roots AS (
            SELECT COUNT(*)::bigint AS orphan_count
            FROM agents AS a
            WHERE ${orphanPredicates.joinToString("\n              AND ")}
              AND (
                  a.parent_agent_id IS NOT NULL
                  OR a.root_agent_id <> a.agent_id
                  OR a.archived_at IS NOT NULL
                  OR NOT EXISTS (
                      SELECT 1
                      FROM schedules AS s
                      WHERE s.root_agent_id = a.agent_id
                  )
              )
        )
        SELECT
            COALESCE(SUM(mr.root_schedule_count), 0)::bigint AS total_schedule_count,
            COUNT(*)::bigint AS distinct_root_count,
            COUNT(DISTINCT mr.environment_id)::bigint AS distinct_environment_count,
            COUNT(*) FILTER (WHERE mr.durable_phase = 'await_pending')::bigint AS durable_await_count,
            COUNT(*) FILTER (WHERE mr.durable_phase IN ('completed_failure', 'completed_cancelled'))::bigint AS durable_error_count,
            (
                COUNT(*) FILTER (
                    WHERE mr.parent_agent_id IS NOT NULL
                       OR mr.agent_root_id <> mr.root_agent_id
                       OR mr.session_type <> 'Root.Scheduled'
                       OR mr.archived_at IS NOT NULL
                       OR mr.environment_id IS NULL
                       OR mr.environment_id !~ '[^[:space:]]'
                       OR mr.durable_phase NOT IN (
                           'empty',
                           'user_message',
                           'assistant_commentary',
                           'completed_success',
                           'completed_failure',
                           'completed_cancelled',
                           'tool_pending',
                           'await_pending',
                           'tool_completed',
                           'resuming'
                       )
                ) + (SELECT orphan_count FROM orphan_scheduled_roots)
            )::bigint AS corrupted_count
        FROM matching_roots AS mr
    """.trimIndent()

    connection.prepareStatement(sql).use { stmt ->
        var paramIndex = 1
        stmt.setString(paramIndex++, owner.tenantId.value)
        stmt.setString(paramIndex++, owner.ownerUserId.value)
        queryKey.environmentId?.let { stmt.setString(paramIndex++, it) }
        queryKey.rootAgentId?.let { stmt.setInt(paramIndex++, it.value) }
        stmt.setString(paramIndex++, owner.tenantId.value)
        stmt.setString(paramIndex++, owner.ownerUserId.value)
        queryKey.environmentId?.let { stmt.setString(paramIndex++, it) }
        queryKey.rootAgentId?.let { stmt.setInt(paramIndex++, it.value) }
        stmt.executeQuery().use { rows ->
            if (!rows.next()) return null
            val totalScheduleCount = rows.getLong(1)
            if (rows.wasNull() || totalScheduleCount < 0L) return null
            val distinctRootCount = rows.getLong(2)
            if (rows.wasNull() || distinctRootCount < 0L) return null
            val distinctEnvironmentCount = rows.getLong(3)
            if (rows.wasNull() || distinctEnvironmentCount < 0L) return null
            val durableAwaitCount = rows.getLong(4)
            if (rows.wasNull() || durableAwaitCount < 0L) return null
            val durableErrorCount = rows.getLong(5)
            if (rows.wasNull() || durableErrorCount < 0L) return null
            val corruptedCount = rows.getLong(6)
            if (rows.wasNull() || corruptedCount != 0L) return null
            if (rows.next()) return null
            if (distinctRootCount > totalScheduleCount) return null
            if (distinctEnvironmentCount > distinctRootCount) return null
            if (totalScheduleCount == 0L && (distinctRootCount != 0L || distinctEnvironmentCount != 0L)) return null
            if (totalScheduleCount > 0L && (distinctRootCount < 1L || distinctEnvironmentCount < 1L)) return null
            if (durableAwaitCount > distinctRootCount - durableErrorCount) return null
            return PersonalScheduleQueryTotals(
                totalScheduleCount = totalScheduleCount,
                distinctRootCount = distinctRootCount,
                distinctEnvironmentCount = distinctEnvironmentCount,
                durableAwaitCount = durableAwaitCount,
                durableErrorCount = durableErrorCount,
            )
        }
    }
}

private fun readUnfilteredScheduledEnvironments(
    connection: Connection,
    owner: ProjectionOwner,
    maxEnvironments: Int,
): DiscoveredScheduleEnvironments {
    val fetchLimit = if (maxEnvironments == Int.MAX_VALUE) Int.MAX_VALUE else maxEnvironments + 1
    val environments = LinkedHashSet<String>()
    connection.prepareStatement(SelectUnfilteredScheduledEnvironmentsSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.setInt(3, fetchLimit)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val environmentId = rows.getString(1)?.takeIf { it.isNotBlank() }
                    ?: return DiscoveredScheduleEnvironments.Corrupted
                if (!environments.add(environmentId)) {
                    return DiscoveredScheduleEnvironments.Corrupted
                }
                if (environments.size > maxEnvironments) {
                    return DiscoveredScheduleEnvironments.BudgetExceeded
                }
            }
        }
    }
    return DiscoveredScheduleEnvironments.Ready(environments)
}

private fun arePageAndTotalsConsistent(
    request: PersonalScheduleKeysetPageRequest,
    slice: PersonalScheduleKeysetSlice,
    totals: PersonalScheduleQueryTotals,
): Boolean {
    val pageSize = slice.schedules.size.toLong()
    if (pageSize > totals.totalScheduleCount) return false
    if (slice.distinctRootAgentIds.size.toLong() > totals.distinctRootCount) return false
    if (slice.pageInfo.hasMore && pageSize >= totals.totalScheduleCount) return false
    if (request.effectiveAfterExclusive == null && !slice.pageInfo.hasMore) {
        if (pageSize != totals.totalScheduleCount) return false
        if (slice.distinctRootAgentIds.size.toLong() != totals.distinctRootCount) return false
    }
    if (request.queryKey.rootAgentId != null) {
        if (totals.distinctRootCount > 1L || totals.distinctEnvironmentCount > 1L) return false
    }
    if (request.queryKey.environmentId != null) {
        if (totals.distinctEnvironmentCount > 1L) return false
    }
    return true
}

private fun isValidPageScheduleRootRead(
    read: AgentRead,
    owner: ProjectionOwner,
    expectedRootId: AgentId,
    queryKey: PersonalQueryKey.Schedules,
): Boolean {
    val identity = read.identity
    if (identity.tenantId != owner.tenantId || identity.ownerUserId != owner.ownerUserId) return false
    if (!identity.isRoot || identity.agentId != expectedRootId || identity.rootAgentId != expectedRootId) return false
    if (read.durable.lifecycle != SessionLifecycle.Scheduled) return false
    if (queryKey.environmentId != null && read.durable.cwd.environmentId != queryKey.environmentId) return false
    if (queryKey.rootAgentId != null && expectedRootId != queryKey.rootAgentId) return false
    return true
}

private fun matchesRootDurableState(
    read: AgentRead,
    rootState: ScheduleRootDurableState,
): Boolean =
    read.identity.isRoot &&
        read.identity.agentId == rootState.rootAgentId &&
        read.durable.cwd.environmentId == rootState.environmentId &&
        read.durable.lifecycle?.kind == rootState.lifecycleKind &&
        read.durable.durableVersion == rootState.durableVersion &&
        read.durable.durablePhase == rootState.durablePhase &&
        read.durable.hasPendingAsk == rootState.hasPendingAsk &&
        read.durable.updatedAt == rootState.updatedAt

private fun verifyScheduleSnapshotCrossConsistency(
    queryKey: PersonalQueryKey.Schedules,
    slice: PersonalScheduleKeysetSlice,
    queryTotals: PersonalScheduleQueryTotals,
    pageRootAgents: Map<AgentId, AgentRead>,
    loadedAgents: Map<AgentId, AgentRead>,
    requestedRootIds: Set<AgentId>,
    replacements: ScheduleDurableAggregateReplacements,
): Boolean {
    if (replacements.roots.keys != requestedRootIds) return false

    val pageCountByRoot = HashMap<AgentId, Long>(slice.distinctRootAgentIds.size)
    for (schedule in slice.schedules) {
        pageCountByRoot[schedule.rootAgentId] = (pageCountByRoot[schedule.rootAgentId] ?: 0L) + 1L
    }

    for (rootId in slice.distinctRootAgentIds) {
        val read = pageRootAgents[rootId] ?: return false
        val replacement = replacements.roots[rootId] as? ScheduleRootAggregateReplacement.Scheduled ?: return false
        if (!matchesRootDurableState(read, replacement.rootState)) return false
        val pageCount = pageCountByRoot[rootId] ?: return false
        if (replacement.scheduleCount < pageCount) return false
        val envAggregate = replacements.environments[read.durable.cwd.environmentId] ?: return false
        if (envAggregate.distinctRootCount < 1L) return false
    }

    for ((rootId, replacement) in replacements.roots) {
        if (queryKey.rootAgentId != null && rootId != queryKey.rootAgentId) return false
        val rootEnv = replacement.rootState?.environmentId
        if (queryKey.environmentId != null && rootEnv != null && rootEnv != queryKey.environmentId) return false
        val loadedRead = loadedAgents[rootId]
        when (replacement) {
            is ScheduleRootAggregateReplacement.Scheduled -> {
                if (loadedRead == null || !matchesRootDurableState(loadedRead, replacement.rootState)) return false
            }
            is ScheduleRootAggregateReplacement.Cleared -> {
                if (loadedRead == null || !matchesRootDurableState(loadedRead, replacement.rootState)) return false
            }
            is ScheduleRootAggregateReplacement.Absent -> {
                if (loadedRead != null) return false
            }
        }
    }

    val filteredEnvId = queryKey.environmentId
    val filteredRootId = queryKey.rootAgentId
    if (filteredEnvId == null) {
        if (filteredRootId == null) {
            if (replacements.environments.size.toLong() != queryTotals.distinctEnvironmentCount) return false
            var sumRoots = 0L
            var sumAwait = 0L
            var sumError = 0L
            for (envAggregate in replacements.environments.values) {
                if (envAggregate.distinctRootCount < 1L) return false
                sumRoots += envAggregate.distinctRootCount
                sumAwait += envAggregate.durableAwaitCount
                sumError += envAggregate.durableErrorCount
            }
            if (sumRoots != queryTotals.distinctRootCount) return false
            if (sumAwait != queryTotals.durableAwaitCount) return false
            if (sumError != queryTotals.durableErrorCount) return false
        } else {
            val replacement = replacements.roots[filteredRootId]
            when (replacement) {
                is ScheduleRootAggregateReplacement.Scheduled -> {
                    if (replacement.scheduleCount != queryTotals.totalScheduleCount) return false
                    if (queryTotals.distinctRootCount != 1L || queryTotals.distinctEnvironmentCount != 1L) return false
                    if (replacement.rootState.awaitingEvent != (queryTotals.durableAwaitCount == 1L)) return false
                    if (replacement.rootState.hasError != (queryTotals.durableErrorCount == 1L)) return false
                    val rootEnv = replacement.rootState.environmentId
                    if (replacements.environments.keys != setOf(rootEnv)) return false
                    val envAggregate = replacements.environments[rootEnv] ?: return false
                    if (envAggregate.distinctRootCount < 1L) return false
                }
                is ScheduleRootAggregateReplacement.Cleared -> {
                    if (queryTotals.totalScheduleCount != 0L || queryTotals.distinctRootCount != 0L) return false
                    if (replacements.environments.keys != setOf(replacement.rootState.environmentId)) return false
                }
                is ScheduleRootAggregateReplacement.Absent -> {
                    if (queryTotals.totalScheduleCount != 0L || queryTotals.distinctRootCount != 0L) return false
                    if (replacements.environments.isNotEmpty()) return false
                }
                null -> {
                    // Allowed strictly when filteredRootId is an owned subagent (cannot own schedules).
                    val loaded = loadedAgents[filteredRootId] ?: return false
                    if (loaded.identity.isRoot) return false
                    if (queryTotals.totalScheduleCount != 0L || queryTotals.distinctRootCount != 0L) return false
                    if (replacements.environments.isNotEmpty()) return false
                }
            }
        }
    } else {
        if (replacements.environments.keys != setOf(filteredEnvId)) return false
        val envAggregate = replacements.environments[filteredEnvId] ?: return false
        if (filteredRootId == null) {
            if (envAggregate.distinctRootCount != queryTotals.distinctRootCount) return false
            if (envAggregate.durableAwaitCount != queryTotals.durableAwaitCount) return false
            if (envAggregate.durableErrorCount != queryTotals.durableErrorCount) return false
        } else {
            val replacement = replacements.roots[filteredRootId]
            when (replacement) {
                is ScheduleRootAggregateReplacement.Scheduled -> {
                    if (replacement.rootState.environmentId != filteredEnvId) return false
                    if (replacement.scheduleCount != queryTotals.totalScheduleCount) return false
                    if (queryTotals.distinctRootCount != 1L || queryTotals.distinctEnvironmentCount != 1L) return false
                    if (replacement.rootState.awaitingEvent != (queryTotals.durableAwaitCount == 1L)) return false
                    if (replacement.rootState.hasError != (queryTotals.durableErrorCount == 1L)) return false
                    if (envAggregate.distinctRootCount < 1L) return false
                }
                is ScheduleRootAggregateReplacement.Cleared -> {
                    if (replacement.rootState.environmentId != filteredEnvId) return false
                    if (queryTotals.totalScheduleCount != 0L || queryTotals.distinctRootCount != 0L) return false
                }
                is ScheduleRootAggregateReplacement.Absent -> {
                    if (queryTotals.totalScheduleCount != 0L || queryTotals.distinctRootCount != 0L) return false
                }
                null -> {
                    // Allowed strictly when filteredRootId is an owned subagent or an owned root in another env.
                    val loaded = loadedAgents[filteredRootId] ?: return false
                    if (loaded.identity.isRoot && loaded.durable.cwd.environmentId == filteredEnvId) return false
                    if (queryTotals.totalScheduleCount != 0L || queryTotals.distinctRootCount != 0L) return false
                }
            }
        }
    }
    return true
}

private const val ScheduleReadActiveOwnerGuardSql: String = """
    EXISTS (
        SELECT 1
        FROM users AS u
        JOIN tenants AS t ON t.tenant_id = u.tenant_id
        WHERE u.tenant_id = a.tenant_id
          AND u.user_id = a.owner_user_id
          AND u.deleting_at IS NULL
          AND t.deleting_at IS NULL
    )
"""

private const val SelectUnfilteredScheduledEnvironmentsSql: String = """
    SELECT DISTINCT a.cwd_environment
    FROM schedules AS s
    JOIN agents AS a
      ON a.agent_id = s.root_agent_id
    WHERE a.tenant_id = ?
      AND a.owner_user_id = ?
      AND $ScheduleReadActiveOwnerGuardSql
    ORDER BY a.cwd_environment COLLATE "C" ASC
    LIMIT ?
"""
