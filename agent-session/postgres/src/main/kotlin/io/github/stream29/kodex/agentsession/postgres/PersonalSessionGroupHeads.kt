package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryReply
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant as JavaInstant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

/**
 * Validated G120 personal-workspace folded Sessions group-head keyset request
 * ([PersonalQueryKey.SessionGroups], [DurableSortKey.SessionGroupHeadKey], §5.2–§5.6, §6.3).
 *
 * Enforces `1..200` page limits (default `50`), strict segment start & continuation anchor order
 * (`latestUpdatedAt DESC NULLS LAST, environmentId ASC, cwdPath ASC`), and environment filter
 * binding for any cursor key. Never accepts `OFFSET`, live `ActiveSet` overlays, or cross-owner
 * scopes.
 */
public data class PersonalSessionGroupHeadsRequest(
    public val queryKey: PersonalQueryKey.SessionGroups = PersonalQueryKey.SessionGroups(),
    public val segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
    public val limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        validateSessionGroupHeadsBounds(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        )
    }

    /** Effective strict exclusive lower bound in `latestUpdatedAt DESC NULLS LAST, environmentId ASC, cwdPath ASC` order. */
    public val effectiveAfterExclusive: DurableSortKey.SessionGroupHeadKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive
}

/**
 * Validates a G120 personal Sessions group-head request without throwing, returning `null` if
 * [limit] is outside `1..200`, [afterKeyExclusive] does not lie strictly after a non-null
 * [QuerySegmentBounds.segmentStartExclusive], or a cursor violates [queryKey]'s environment filter.
 */
public fun validatePersonalSessionGroupHeadsRequestOrNull(
    queryKey: PersonalQueryKey.SessionGroups = PersonalQueryKey.SessionGroups(),
    segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
    afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
    limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
): PersonalSessionGroupHeadsRequest? {
    if (!areSessionGroupHeadsBoundsValid(queryKey, segment, afterKeyExclusive, limit)) {
        return null
    }
    return PersonalSessionGroupHeadsRequest(
        queryKey = queryKey,
        segment = segment,
        afterKeyExclusive = afterKeyExclusive,
        limit = limit,
    )
}

/**
 * One complete authoritative durable folded Sessions group head (`(environmentId, cwdPath)`)
 * captured inside a primary `REPEATABLE READ READ ONLY` snapshot (§5.2, §5.4, §6.3).
 *
 * Carries:
 * - canonical group identity [cwd] and frozen total-order [sortKey];
 * - filtered durable group aggregate [aggregate] across all lifecycles matching the query's
 *   [RootLifecycleFilter] (`total > 0`, independent `durableAwaitCount`, `durableErrorCount`, and
 *   `latestUpdatedAt`);
 * - complete per-lifecycle atomic [aggregatesByLifecycle] resolved via [RootDurableAggregates] in
 *   the exact same RR snapshot for every lifecycle matched by [RootLifecycleFilter], enabling
 *   exact downstream `applySessionGroupLiveCorrection` without fabricating unknown counts.
 */
public data class PersonalSessionGroupHead(
    public val cwd: AgentCwd,
    public val sortKey: DurableSortKey.SessionGroupHeadKey,
    public val aggregate: DurableSessionGroupAggregate,
    public val aggregatesByLifecycle: Map<SessionLifecycleKind, DurableSessionGroupAggregate>,
) {
    init {
        require(sortKey.cwd == cwd) {
            "PersonalSessionGroupHead sortKey.cwd (${sortKey.cwd}) must match cwd ($cwd)."
        }
        require(aggregate.total > 0L) {
            "PersonalSessionGroupHead for $cwd must have total > 0 (got ${aggregate.total})."
        }
        require(aggregate.latestUpdatedAt == sortKey.latestUpdatedAt) {
            "PersonalSessionGroupHead aggregate.latestUpdatedAt (${aggregate.latestUpdatedAt}) must match " +
                "sortKey.latestUpdatedAt (${sortKey.latestUpdatedAt})."
        }
        require(aggregatesByLifecycle.isNotEmpty()) {
            "PersonalSessionGroupHead.aggregatesByLifecycle must not be empty for $cwd."
        }
        val folded = foldLifecycleAggregatesOrNull(aggregatesByLifecycle.values)
        require(folded != null && folded == aggregate) {
            "PersonalSessionGroupHead per-lifecycle aggregates ($aggregatesByLifecycle) disagree with " +
                "filtered aggregate ($aggregate) for $cwd."
        }
    }

    /** Contiguous prefix entry matching `PersonalQueryCoverage` over `(AgentCwd, SessionGroupHeadKey)`. */
    public val prefixEntry: QueryPrefixEntry<AgentCwd, DurableSortKey.SessionGroupHeadKey>
        get() = QueryPrefixEntry(id = cwd, sortKey = sortKey)

    /** Atomic [SessionGroupAggregateKey] map derived directly from [aggregatesByLifecycle]. */
    public val aggregatesByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>
        get() = buildMap(aggregatesByLifecycle.size) {
            for ((lifecycleKind, durableAggregate) in aggregatesByLifecycle) {
                put(SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind), durableAggregate)
            }
        }
}

/**
 * One bounded, strictly ordered G120 personal folded Sessions group-head slice captured inside a
 * single primary `REPEATABLE READ READ ONLY` snapshot (§5.2–§5.6, §6.3).
 *
 * Pairs:
 * - strictly ordered complete [heads] (`latestUpdatedAt DESC NULLS LAST, environmentId ASC, cwdPath ASC`),
 * - authoritative [environmentAggregates] for every corresponding environment parent (computed via
 *   [RootDurableAggregates] with true SQL `COUNT(DISTINCT cwd_path)` under [queryKey]'s
 *   [RootLifecycleFilter], never summing `distinctCwdCount` across lifecycles), and
 * - [pageInfo] determined via `LIMIT + 1` (never `OFFSET`).
 *
 * Never carries group-item rows (`SessionGroupPage`), `ActiveSet` overlays, live state `L`, or
 * fabricated partial headers.
 */
public data class PersonalSessionGroupHeadsSlice(
    public val queryKey: PersonalQueryKey.SessionGroups,
    public val segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey>,
    public val afterKeyExclusive: DurableSortKey.SessionGroupHeadKey?,
    public val heads: List<PersonalSessionGroupHead>,
    public val environmentAggregates: Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>,
    public val pageInfo: QueryPageInfo<DurableSortKey.SessionGroupHeadKey>,
) {
    init {
        validateSessionGroupHeadsBounds(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = pageInfo.requestedLimit,
        )
        require(heads.size <= pageInfo.requestedLimit) {
            "PersonalSessionGroupHeadsSlice heads size (${heads.size}) exceeds requestedLimit (${pageInfo.requestedLimit})."
        }
        val expectedLifecycles = matchingLifecyclesForFilter(queryKey.filter)
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val seenCwds = HashSet<AgentCwd>(heads.size)
        val expectedEnvKeys = LinkedHashSet<EnvironmentSessionAggregateKey>()
        queryKey.environmentId?.let { envId ->
            expectedEnvKeys.add(EnvironmentSessionAggregateKey(environmentId = envId, filter = queryKey.filter))
        }
        for (index in heads.indices) {
            val head = heads[index]
            require(head.aggregatesByLifecycle.keys == expectedLifecycles) {
                "Head ${head.cwd} lifecycle keys (${head.aggregatesByLifecycle.keys}) must equal " +
                    "filter lifecycles ($expectedLifecycles)."
            }
            if (queryKey.environmentId != null) {
                require(head.cwd.environmentId == queryKey.environmentId) {
                    "Head ${head.cwd} environmentId disagrees with filtered ${queryKey.environmentId}."
                }
            }
            require(seenCwds.add(head.cwd)) {
                "PersonalSessionGroupHeadsSlice contains duplicate cwd=${head.cwd}."
            }
            if (effectiveAfter != null) {
                require(head.sortKey > effectiveAfter) {
                    "Head sortKey (${head.sortKey}) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                require(heads[index - 1].sortKey < head.sortKey) {
                    "Heads must be strictly ordered: ${heads[index - 1].sortKey} vs ${head.sortKey}."
                }
            }
            expectedEnvKeys.add(
                EnvironmentSessionAggregateKey(environmentId = head.cwd.environmentId, filter = queryKey.filter),
            )
        }
        require(heads.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match last head sortKey " +
                "(${heads.lastOrNull()?.sortKey})."
        }
        if (pageInfo.hasMore) {
            require(heads.size == pageInfo.requestedLimit) {
                "hasMore == true requires full page (${pageInfo.requestedLimit}), got ${heads.size}."
            }
        }
        require(environmentAggregates.keys == expectedEnvKeys) {
            "environmentAggregates keys (${environmentAggregates.keys}) must match expected environment keys ($expectedEnvKeys)."
        }
        val isCompleteUnfilteredPrefix = effectiveAfter == null && !pageInfo.hasMore
        require(
            areEnvironmentAggregatesConsistentWithHeads(
                heads = heads,
                filter = queryKey.filter,
                environmentAggregates = environmentAggregates,
                exactFullCoverage = isCompleteUnfilteredPrefix,
            ),
        ) {
            "environmentAggregates are inconsistent with returned session group heads."
        }
    }

    /** Strictly ordered contiguous prefix entries for `PersonalQueryCoverage`. */
    public val prefixEntries: List<QueryPrefixEntry<AgentCwd, DurableSortKey.SessionGroupHeadKey>>
        get() = heads.map(PersonalSessionGroupHead::prefixEntry)

    /** Strictly ordered group identities (`(environmentId, cwdPath)`) in this page. */
    public val orderedCwds: List<AgentCwd>
        get() = heads.map(PersonalSessionGroupHead::cwd)

    /** Distinct environment IDs covered by [environmentAggregates] in deterministic encounter order. */
    public val distinctEnvironmentIds: Set<String>
        get() = environmentAggregates.keys.mapTo(LinkedHashSet(environmentAggregates.size)) { it.environmentId }

    /** Flat map of all atomic `(cwd, lifecycleKind)` durable group aggregates present in [heads]. */
    public val sessionGroupAggregatesByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>
        get() = buildMap {
            for (head in heads) {
                for ((lifecycleKind, durableAggregate) in head.aggregatesByLifecycle) {
                    put(SessionGroupAggregateKey(cwd = head.cwd, lifecycleKind = lifecycleKind), durableAggregate)
                }
            }
        }

    /** Returns the authoritative durable environment parent aggregate for [environmentId] under [queryKey.filter], if present. */
    public fun environmentAggregateFor(environmentId: String): DurableEnvironmentSessionAggregate? =
        if (environmentId.isBlank()) {
            null
        } else {
            environmentAggregates[EnvironmentSessionAggregateKey(environmentId = environmentId, filter = queryKey.filter)]
        }

    /** Wraps this same-RR slice and its personal 8-lane durable cut [cut] (`Hq`) into a U02 [QueryReply] (§5.3). */
    public fun toQueryReply(
        cut: AgentWatermark,
    ): QueryReply<PersonalSessionGroupHeadsSlice, QueryPageInfo<DurableSortKey.SessionGroupHeadKey>> = QueryReply(
        snapshot = this,
        cut = cut,
        pageInfo = pageInfo,
    )
}

/**
 * Same-connection PostgreSQL keyset reader for G120 personal folded Sessions group heads
 * ([PersonalQueryKey.SessionGroups], [DurableSortKey.SessionGroupHeadKey], §2.6, §3.3, §5.2–§5.6, §6.3).
 *
 * Invariants:
 * - Runs exclusively via [PersonalQueryReader] / [PersonalQueryContext] inside the caller's single
 *   primary `REPEATABLE READ READ ONLY` transaction (or delegates directly to [PersonalQuerySnapshot.execute]);
 *   never opens secondary connections, modifies transactions, writes, locks, touches `h_resource`, or reads Redis.
 * - Enforces explicit `(tenant_id, owner_user_id)` ownership, self-only [AgentAction.Personal] authorization,
 *   and active non-deleting user/tenant guards (`users.deleting_at IS NULL`, `tenants.deleting_at IS NULL`).
 * - Computes group-head ordering in PostgreSQL with `ORDER BY latest_updated_at DESC NULLS LAST,
 *   cwd_environment COLLATE "C" ASC, cwd_path COLLATE "C" ASC LIMIT (limit + 1)` and matching `COLLATE "C"`
 *   keyset bounds, zero `OFFSET`, zero full pulls, and zero row-by-row SQL loops; isolates unarchived
 *   (`archived_at IS NULL`) traffic onto M4 partial indexes.
 * - Reuses [RootDurableAggregates] in the exact same RR snapshot to load complete per-lifecycle
 *   [DurableSessionGroupAggregate] partitions and deduplicated [DurableEnvironmentSessionAggregate]
 *   parent aggregates (`COUNT(DISTINCT cwd_path)`, never summing distinct counts across lifecycles).
 * - Fails closed on unauthorized callers, unavailable principals, missing/inconsistent aggregates,
 *   or contract sort-order violations without returning partial or fabricated headers.
 */
public object PersonalSessionGroupHeadsReader {
    /** Returns a composable [PersonalQueryReader] for one bounded G120 personal Sessions group-heads page. */
    public fun reader(
        request: PersonalSessionGroupHeadsRequest = PersonalSessionGroupHeadsRequest(),
    ): PersonalQueryReader<PersonalSessionGroupHeadsSlice> = PersonalQueryReader { context ->
        read(context = context, request = request)
    }

    /** Convenience overload constructing [PersonalSessionGroupHeadsRequest] for a composable [PersonalQueryReader]. */
    public fun reader(
        queryKey: PersonalQueryKey.SessionGroups,
        segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): PersonalQueryReader<PersonalSessionGroupHeadsSlice> = reader(
        request = PersonalSessionGroupHeadsRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
    )

    /**
     * Executes one bounded G120 personal Sessions group-heads keyset read inside an already-verified
     * primary `REPEATABLE READ READ ONLY` [context], reusing [RootDurableAggregates] in the same snapshot.
     */
    public fun read(
        context: PersonalQueryContext,
        request: PersonalSessionGroupHeadsRequest = PersonalSessionGroupHeadsRequest(),
    ): PersonalQueryReadOutcome<PersonalSessionGroupHeadsSlice> {
        val expectedOwner = ProjectionOwner(
            tenantId = context.caller.tenantId,
            ownerUserId = context.caller.userId,
        )
        check(context.owner == expectedOwner) {
            "PersonalQueryContext owner (${context.owner}) disagrees with caller ($expectedOwner)."
        }
        check(isSelfPersonalCallerAuthorized(context.caller)) {
            "PersonalSessionGroupHeadsReader requires an authorized self-only personal caller."
        }
        requirePrimaryRepeatableReadOnly(context.connection)

        val fetched = executeSessionGroupHeadsQueryOrNull(
            connection = context.connection,
            owner = context.owner,
            request = request,
        ) ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)

        val hasMore = fetched.size > request.limit
        val pageRows = if (hasMore) fetched.subList(0, request.limit).toList() else fetched
        val filter = request.queryKey.filter
        val expectedLifecycles = matchingLifecyclesForFilter(filter)

        val atomicGroupKeys = LinkedHashSet<SessionGroupAggregateKey>(pageRows.size * expectedLifecycles.size)
        val environmentKeys = LinkedHashSet<EnvironmentSessionAggregateKey>()
        request.queryKey.environmentId?.let { envId ->
            environmentKeys.add(EnvironmentSessionAggregateKey(environmentId = envId, filter = filter))
        }
        for (row in pageRows) {
            for (lifecycleKind in expectedLifecycles) {
                atomicGroupKeys.add(SessionGroupAggregateKey(cwd = row.cwd, lifecycleKind = lifecycleKind))
            }
            environmentKeys.add(EnvironmentSessionAggregateKey(environmentId = row.cwd.environmentId, filter = filter))
        }

        val aggregateBudget = RootDurableAggregateBudget(
            maxSessionGroupKeys = maxOf(RootDurableAggregateMaxKeysPerDimension, atomicGroupKeys.size),
            maxEnvironmentIds = maxOf(RootDurableAggregateMaxKeysPerDimension, environmentKeys.size),
        )

        val sessionGroupsByKey = if (atomicGroupKeys.isEmpty()) {
            emptyMap()
        } else {
            when (
                val groupAggRead = RootDurableAggregates.readSessionGroupAggregates(
                    connection = context.connection,
                    owner = context.owner,
                    keys = atomicGroupKeys,
                    budget = aggregateBudget,
                )
            ) {
                is PersonalDurableAggregateReadResult.Ready -> groupAggRead.replacements
                is PersonalDurableAggregateReadResult.ResyncRequired ->
                    return PersonalQueryReadOutcome.Corrupted(groupAggRead.reason)
            }
        }
        if (sessionGroupsByKey.size != atomicGroupKeys.size || sessionGroupsByKey.keys != atomicGroupKeys) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }

        val environmentAggregates = when (
            val envAggRead = RootDurableAggregates.readEnvironmentSessionAggregates(
                connection = context.connection,
                owner = context.owner,
                keys = environmentKeys,
                budget = aggregateBudget,
            )
        ) {
            is PersonalDurableAggregateReadResult.Ready -> envAggRead.replacements
            is PersonalDurableAggregateReadResult.ResyncRequired ->
                return PersonalQueryReadOutcome.Corrupted(envAggRead.reason)
        }
        if (environmentAggregates.size != environmentKeys.size || environmentAggregates.keys != environmentKeys) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }

        val heads = ArrayList<PersonalSessionGroupHead>(pageRows.size)
        for (row in pageRows) {
            val byLifecycle = LinkedHashMap<SessionLifecycleKind, DurableSessionGroupAggregate>(expectedLifecycles.size)
            for (lifecycleKind in expectedLifecycles) {
                val atomicKey = SessionGroupAggregateKey(cwd = row.cwd, lifecycleKind = lifecycleKind)
                val lifecycleAggregate = sessionGroupsByKey[atomicKey]
                    ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                byLifecycle[lifecycleKind] = lifecycleAggregate
            }
            val foldedAggregate = foldLifecycleAggregatesOrNull(byLifecycle.values)
                ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            if (foldedAggregate != row.aggregate || foldedAggregate.total <= 0L) {
                return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            }
            heads.add(
                PersonalSessionGroupHead(
                    cwd = row.cwd,
                    sortKey = row.sortKey,
                    aggregate = foldedAggregate,
                    aggregatesByLifecycle = byLifecycle,
                ),
            )
        }

        val isCompleteUnfilteredPrefix = request.effectiveAfterExclusive == null && !hasMore
        if (
            !areEnvironmentAggregatesConsistentWithHeads(
                heads = heads,
                filter = filter,
                environmentAggregates = environmentAggregates,
                exactFullCoverage = isCompleteUnfilteredPrefix,
            )
        ) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }

        val pageInfo = QueryPageInfo(
            hasMore = hasMore,
            tailKeyInclusive = heads.lastOrNull()?.sortKey,
            requestedLimit = request.limit,
        )
        return PersonalQueryReadOutcome.Ready(
            PersonalSessionGroupHeadsSlice(
                queryKey = request.queryKey,
                segment = request.segment,
                afterKeyExclusive = request.afterKeyExclusive,
                heads = heads,
                environmentAggregates = environmentAggregates,
                pageInfo = pageInfo,
            ),
        )
    }

    /** Convenience overload executing inside an active verified [PersonalQueryContext]. */
    public fun read(
        context: PersonalQueryContext,
        queryKey: PersonalQueryKey.SessionGroups,
        segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): PersonalQueryReadOutcome<PersonalSessionGroupHeadsSlice> = read(
        context = context,
        request = PersonalSessionGroupHeadsRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
    )

    /**
     * Executes one authorized G120 personal Sessions group-heads keyset read on the caller's
     * already-open primary `REPEATABLE READ READ ONLY` [connection], bound to personal 8-lane cut
     * `Hq` via [PersonalQuerySnapshot.execute] (§5.3).
     */
    public fun execute(
        connection: Connection,
        caller: UserContext,
        request: PersonalSessionGroupHeadsRequest = PersonalSessionGroupHeadsRequest(),
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalSessionGroupHeadsSlice> = PersonalQuerySnapshot.execute(
        connection = connection,
        caller = caller,
        minWatermark = minWatermark,
        reader = reader(request),
    )

    /** Convenience overload executing on an already-open primary `REPEATABLE READ READ ONLY` [connection]. */
    public fun execute(
        connection: Connection,
        caller: UserContext,
        queryKey: PersonalQueryKey.SessionGroups,
        segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalSessionGroupHeadsSlice> = execute(
        connection = connection,
        caller = caller,
        request = PersonalSessionGroupHeadsRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
        minWatermark = minWatermark,
    )

    /**
     * Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] via
     * [PersonalQuerySnapshot.execute] to read one bounded G120 personal Sessions group-heads page
     * aligned to personal cut `Hq` (§5.3).
     */
    public suspend fun execute(
        database: PostgresDatabase,
        caller: UserContext,
        request: PersonalSessionGroupHeadsRequest = PersonalSessionGroupHeadsRequest(),
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalSessionGroupHeadsSlice> = PersonalQuerySnapshot.execute(
        database = database,
        caller = caller,
        minWatermark = minWatermark,
        dispatcher = dispatcher,
        reader = reader(request),
    )

    /** Convenience overload opening one primary `REPEATABLE READ READ ONLY` transaction on [database]. */
    public suspend fun execute(
        database: PostgresDatabase,
        caller: UserContext,
        queryKey: PersonalQueryKey.SessionGroups,
        segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalSessionGroupHeadsSlice> = execute(
        database = database,
        caller = caller,
        request = PersonalSessionGroupHeadsRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
        minWatermark = minWatermark,
        dispatcher = dispatcher,
    )
}

/**
 * Same-RR extension on [PersonalQueryContext] for composing G120 personal Sessions group-head
 * reads alongside other personal durable queries inside one [PersonalQuerySnapshot.execute] call.
 */
public fun PersonalQueryContext.readSessionGroupHeads(
    request: PersonalSessionGroupHeadsRequest = PersonalSessionGroupHeadsRequest(),
): PersonalQueryReadOutcome<PersonalSessionGroupHeadsSlice> = PersonalSessionGroupHeadsReader.read(
    context = this,
    request = request,
)

/** Convenience same-RR extension on [PersonalQueryContext] taking explicit [PersonalQueryKey.SessionGroups] bounds. */
public fun PersonalQueryContext.readSessionGroupHeads(
    queryKey: PersonalQueryKey.SessionGroups,
    segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey> = QuerySegmentBounds.initial(),
    afterKeyExclusive: DurableSortKey.SessionGroupHeadKey? = null,
    limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
): PersonalQueryReadOutcome<PersonalSessionGroupHeadsSlice> = PersonalSessionGroupHeadsReader.read(
    context = this,
    queryKey = queryKey,
    segment = segment,
    afterKeyExclusive = afterKeyExclusive,
    limit = limit,
)

private data class RawSessionGroupHeadRow(
    val cwd: AgentCwd,
    val sortKey: DurableSortKey.SessionGroupHeadKey,
    val aggregate: DurableSessionGroupAggregate,
)

private fun areSessionGroupHeadsBoundsValid(
    queryKey: PersonalQueryKey.SessionGroups,
    segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey>,
    afterKeyExclusive: DurableSortKey.SessionGroupHeadKey?,
    limit: Int,
): Boolean {
    if (limit !in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        return false
    }
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null && afterKeyExclusive <= startExclusive) {
        return false
    }
    val envFilter = queryKey.environmentId
    if (envFilter != null) {
        if (startExclusive != null && startExclusive.cwd.environmentId != envFilter) {
            return false
        }
        if (afterKeyExclusive != null && afterKeyExclusive.cwd.environmentId != envFilter) {
            return false
        }
    }
    return true
}

private fun validateSessionGroupHeadsBounds(
    queryKey: PersonalQueryKey.SessionGroups,
    segment: QuerySegmentBounds<DurableSortKey.SessionGroupHeadKey>,
    afterKeyExclusive: DurableSortKey.SessionGroupHeadKey?,
    limit: Int,
) {
    require(limit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        "PersonalSessionGroupHeads limit must be in " +
            "${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $limit."
    }
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null) {
        require(afterKeyExclusive > startExclusive) {
            "PersonalSessionGroupHeads afterKeyExclusive ($afterKeyExclusive) must be strictly after " +
                "segmentStartExclusive ($startExclusive)."
        }
    }
    val envFilter = queryKey.environmentId
    if (envFilter != null) {
        if (startExclusive != null) {
            require(startExclusive.cwd.environmentId == envFilter) {
                "PersonalSessionGroupHeads segmentStartExclusive environmentId " +
                    "(${startExclusive.cwd.environmentId}) must match queryKey.environmentId ($envFilter)."
            }
        }
        if (afterKeyExclusive != null) {
            require(afterKeyExclusive.cwd.environmentId == envFilter) {
                "PersonalSessionGroupHeads afterKeyExclusive environmentId " +
                    "(${afterKeyExclusive.cwd.environmentId}) must match queryKey.environmentId ($envFilter)."
            }
        }
    }
}

private fun isSelfPersonalCallerAuthorized(caller: UserContext): Boolean {
    if (reviewAgentAccess(caller, AgentAction.Personal) != AgentScope.Self) {
        return false
    }
    if (!caller.canAccessAgent(caller, AgentAction.Personal)) {
        return false
    }
    val bound = currentUserOrNull() ?: return true
    val original = originalAgentCaller()
    if (bound != caller || original != caller) {
        return false
    }
    return original.canAccessAgent(caller, AgentAction.Personal)
}

private fun matchingLifecyclesForFilter(filter: RootLifecycleFilter): Set<SessionLifecycleKind> =
    buildSet(3) {
        add(SessionLifecycleKind.Active)
        if (filter.includeScheduled) {
            add(SessionLifecycleKind.Scheduled)
        }
        if (filter.includeArchived) {
            add(SessionLifecycleKind.Archived)
        }
    }

private fun foldLifecycleAggregatesOrNull(
    aggregates: Collection<DurableSessionGroupAggregate>,
): DurableSessionGroupAggregate? {
    var total = 0L
    var awaitCount = 0L
    var errorCount = 0L
    var latestUpdatedAt: Instant? = null
    for (aggregate in aggregates) {
        total = addExactNonNegativeOrNull(total, aggregate.total) ?: return null
        awaitCount = addExactNonNegativeOrNull(awaitCount, aggregate.durableAwaitCount) ?: return null
        errorCount = addExactNonNegativeOrNull(errorCount, aggregate.durableErrorCount) ?: return null
        latestUpdatedAt = maxNullableInstant(latestUpdatedAt, aggregate.latestUpdatedAt)
    }
    if (awaitCount > total - errorCount) {
        return null
    }
    if (total == 0L) {
        return if (latestUpdatedAt == null) DurableSessionGroupAggregate.Zero else null
    }
    return DurableSessionGroupAggregate(
        total = total,
        durableAwaitCount = awaitCount,
        durableErrorCount = errorCount,
        latestUpdatedAt = latestUpdatedAt,
    )
}

private fun areEnvironmentAggregatesConsistentWithHeads(
    heads: List<PersonalSessionGroupHead>,
    filter: RootLifecycleFilter,
    environmentAggregates: Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>,
    exactFullCoverage: Boolean,
): Boolean {
    val countByEnv = HashMap<String, Long>()
    val awaitByEnv = HashMap<String, Long>()
    val errorByEnv = HashMap<String, Long>()
    val latestByEnv = HashMap<String, Instant?>()
    for (head in heads) {
        val envId = head.cwd.environmentId
        countByEnv[envId] = (countByEnv[envId] ?: 0L) + 1L
        awaitByEnv[envId] = addExactNonNegativeOrNull(awaitByEnv[envId] ?: 0L, head.aggregate.durableAwaitCount)
            ?: return false
        errorByEnv[envId] = addExactNonNegativeOrNull(errorByEnv[envId] ?: 0L, head.aggregate.durableErrorCount)
            ?: return false
        latestByEnv[envId] = maxNullableInstant(latestByEnv[envId], head.aggregate.latestUpdatedAt)
    }
    for ((envKey, envAggregate) in environmentAggregates) {
        if (envKey.filter != filter) {
            return false
        }
        val pageGroupCount = countByEnv[envKey.environmentId] ?: 0L
        val pageAwaitSum = awaitByEnv[envKey.environmentId] ?: 0L
        val pageErrorSum = errorByEnv[envKey.environmentId] ?: 0L
        val pageLatest = latestByEnv[envKey.environmentId]
        if (exactFullCoverage) {
            if (envAggregate.distinctCwdCount != pageGroupCount ||
                envAggregate.durableAwaitCount != pageAwaitSum ||
                envAggregate.durableErrorCount != pageErrorSum ||
                envAggregate.latestUpdatedAt != pageLatest
            ) {
                return false
            }
        } else {
            if (envAggregate.distinctCwdCount < pageGroupCount ||
                envAggregate.durableAwaitCount < pageAwaitSum ||
                envAggregate.durableErrorCount < pageErrorSum
            ) {
                return false
            }
            if (pageLatest != null) {
                val envLatest = envAggregate.latestUpdatedAt ?: return false
                if (envLatest < pageLatest) {
                    return false
                }
            }
        }
    }
    return true
}

private fun executeSessionGroupHeadsQueryOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    request: PersonalSessionGroupHeadsRequest,
): List<RawSessionGroupHeadRow>? {
    val effectiveAfter = request.effectiveAfterExclusive
    val keysetClause = sessionGroupHeadKeysetPredicateSql(effectiveAfter)
    val sql = buildString {
        append(
            """
            WITH group_heads AS (
                SELECT
                    a.cwd_environment,
                    a.cwd_path,
                    MAX(a.updated_at) AS latest_updated_at,
                    COUNT(*)::bigint AS total_count,
                    COUNT(*) FILTER (WHERE a.durable_phase = '$GroupHeadsAwaitPhaseSql')::bigint AS durable_await_count,
                    COUNT(*) FILTER (
                        WHERE a.durable_phase IN ('$GroupHeadsFailurePhaseSql', '$GroupHeadsCancelledPhaseSql')
                    )::bigint AS durable_error_count
                FROM agents AS a
                WHERE a.tenant_id = ?
                  AND a.owner_user_id = ?
                  AND a.parent_agent_id IS NULL
                  AND $GroupHeadsActiveOwnerGuardSql
                  AND ${groupHeadsLifecyclePredicateSql(request.queryKey.filter)}
            """.trimIndent(),
        )
        if (request.queryKey.environmentId != null) {
            append("\n      AND a.cwd_environment = ?")
        }
        append('\n')
        append(
            """
                GROUP BY a.cwd_environment, a.cwd_path
            )
            SELECT
                g.cwd_environment,
                g.cwd_path,
                g.latest_updated_at,
                g.total_count,
                g.durable_await_count,
                g.durable_error_count
            FROM group_heads AS g
            """.trimIndent(),
        )
        if (keysetClause.isNotEmpty()) {
            append('\n')
            append(keysetClause)
        }
        append('\n')
        append(
            """
            ORDER BY
                g.latest_updated_at DESC NULLS LAST,
                g.cwd_environment COLLATE "C" ASC,
                g.cwd_path COLLATE "C" ASC
            LIMIT ?
            """.trimIndent(),
        )
    }

    return connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, owner.tenantId.value)
        stmt.setString(param++, owner.ownerUserId.value)
        request.queryKey.environmentId?.let { envId ->
            stmt.setString(param++, envId)
        }
        param = stmt.bindSessionGroupHeadKeyset(param, effectiveAfter)
        stmt.setInt(param, request.limit + 1)
        stmt.executeQuery().use { rows ->
            collectRawSessionGroupHeadRowsOrNull(
                rows = rows,
                queryKey = request.queryKey,
                effectiveAfter = effectiveAfter,
                limit = request.limit,
            )
        }
    }
}

private fun collectRawSessionGroupHeadRowsOrNull(
    rows: ResultSet,
    queryKey: PersonalQueryKey.SessionGroups,
    effectiveAfter: DurableSortKey.SessionGroupHeadKey?,
    limit: Int,
): List<RawSessionGroupHeadRow>? {
    val fetched = ArrayList<RawSessionGroupHeadRow>(limit + 1)
    val seenCwds = HashSet<AgentCwd>(limit + 1)
    while (rows.next()) {
        if (fetched.size > limit) {
            return null
        }
        val envId = rows.getString(1) ?: return null
        val cwdPath = rows.getString(2) ?: return null
        if (envId.isBlank() || cwdPath.isBlank()) {
            return null
        }
        if (queryKey.environmentId != null && envId != queryKey.environmentId) {
            return null
        }
        val latestUpdatedAt = rows.readGroupHeadNullableInstant(3)
        val total = rows.getLong(4)
        if (rows.wasNull() || total <= 0L) {
            return null
        }
        val awaitCount = rows.getLong(5)
        if (rows.wasNull() || awaitCount < 0L) {
            return null
        }
        val errorCount = rows.getLong(6)
        if (rows.wasNull() || errorCount < 0L || awaitCount > total - errorCount) {
            return null
        }
        val cwd = AgentCwd(environmentId = envId, path = cwdPath)
        if (!seenCwds.add(cwd)) {
            return null
        }
        val sortKey = DurableSortKey.SessionGroupHeadKey(
            latestUpdatedAt = latestUpdatedAt,
            cwd = cwd,
        )
        if (effectiveAfter != null && sortKey <= effectiveAfter) {
            return null
        }
        val previous = fetched.lastOrNull()
        if (previous != null && previous.sortKey >= sortKey) {
            return null
        }
        val aggregate = DurableSessionGroupAggregate(
            total = total,
            durableAwaitCount = awaitCount,
            durableErrorCount = errorCount,
            latestUpdatedAt = latestUpdatedAt,
        )
        fetched.add(
            RawSessionGroupHeadRow(
                cwd = cwd,
                sortKey = sortKey,
                aggregate = aggregate,
            ),
        )
    }
    return fetched
}

private fun groupHeadsLifecyclePredicateSql(filter: RootLifecycleFilter): String = when {
    !filter.includeArchived && !filter.includeScheduled ->
        "a.archived_at IS NULL AND a.session_type = '$GroupHeadsRootActiveTypeSql'"
    !filter.includeArchived && filter.includeScheduled ->
        "a.archived_at IS NULL AND a.session_type IN ('$GroupHeadsRootActiveTypeSql', '$GroupHeadsRootScheduledTypeSql')"
    filter.includeArchived && !filter.includeScheduled ->
        "a.session_type IN ('$GroupHeadsRootActiveTypeSql', '$GroupHeadsRootArchivedTypeSql')"
    else ->
        "a.session_type IN ('$GroupHeadsRootActiveTypeSql', '$GroupHeadsRootScheduledTypeSql', '$GroupHeadsRootArchivedTypeSql')"
}

private fun sessionGroupHeadKeysetPredicateSql(
    afterExclusive: DurableSortKey.SessionGroupHeadKey?,
): String = when {
    afterExclusive == null -> ""
    afterExclusive.latestUpdatedAt == null ->
        """
        WHERE g.latest_updated_at IS NULL
          AND (
              g.cwd_environment COLLATE "C" > ?::text COLLATE "C"
              OR (
                  g.cwd_environment COLLATE "C" = ?::text COLLATE "C"
                  AND g.cwd_path COLLATE "C" > ?::text COLLATE "C"
              )
          )
        """.trimIndent()
    else ->
        """
        WHERE (
            g.latest_updated_at IS NULL
            OR g.latest_updated_at < ?
            OR (
                g.latest_updated_at = ?
                AND (
                    g.cwd_environment COLLATE "C" > ?::text COLLATE "C"
                    OR (
                        g.cwd_environment COLLATE "C" = ?::text COLLATE "C"
                        AND g.cwd_path COLLATE "C" > ?::text COLLATE "C"
                    )
                )
            )
        )
        """.trimIndent()
}

private fun PreparedStatement.bindSessionGroupHeadKeyset(
    startParam: Int,
    afterExclusive: DurableSortKey.SessionGroupHeadKey?,
): Int {
    if (afterExclusive == null) {
        return startParam
    }
    val latestUpdatedAt = afterExclusive.latestUpdatedAt
    return if (latestUpdatedAt == null) {
        setString(startParam, afterExclusive.cwd.environmentId)
        setString(startParam + 1, afterExclusive.cwd.environmentId)
        setString(startParam + 2, afterExclusive.cwd.path)
        startParam + 3
    } else {
        val utc = latestUpdatedAt.toGroupHeadUtcOffsetDateTime()
        setObject(startParam, utc)
        setObject(startParam + 1, utc)
        setString(startParam + 2, afterExclusive.cwd.environmentId)
        setString(startParam + 3, afterExclusive.cwd.environmentId)
        setString(startParam + 4, afterExclusive.cwd.path)
        startParam + 5
    }
}

private fun addExactNonNegativeOrNull(a: Long, b: Long): Long? {
    if (a < 0L || b < 0L || a > Long.MAX_VALUE - b) {
        return null
    }
    return a + b
}

private fun maxNullableInstant(a: Instant?, b: Instant?): Instant? = when {
    a == null -> b
    b == null -> a
    a >= b -> a
    else -> b
}

private fun ResultSet.readGroupHeadNullableInstant(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private fun Instant.toGroupHeadUtcOffsetDateTime(): OffsetDateTime =
    OffsetDateTime.ofInstant(
        JavaInstant.ofEpochSecond(epochSeconds, nanosecondsOfSecond.toLong()),
        ZoneOffset.UTC,
    )

private val GroupHeadsAwaitPhaseSql: String = DurablePhase.AwaitPending.wireName
private val GroupHeadsFailurePhaseSql: String = DurablePhase.CompletedFailure.wireName
private val GroupHeadsCancelledPhaseSql: String = DurablePhase.CompletedCancelled.wireName
private val GroupHeadsRootActiveTypeSql: String = AgentSessionType.Active.wireName
private val GroupHeadsRootScheduledTypeSql: String = AgentSessionType.Scheduled.wireName
private val GroupHeadsRootArchivedTypeSql: String = AgentSessionType.Archived.wireName

private const val GroupHeadsActiveOwnerGuardSql: String = """
    EXISTS (
        SELECT 1
        FROM users AS u
        JOIN tenants AS t
          ON t.tenant_id = u.tenant_id
         AND t.deleting_at IS NULL
        WHERE u.tenant_id = a.tenant_id
          AND u.user_id = a.owner_user_id
          AND u.deleting_at IS NULL
    )
"""
