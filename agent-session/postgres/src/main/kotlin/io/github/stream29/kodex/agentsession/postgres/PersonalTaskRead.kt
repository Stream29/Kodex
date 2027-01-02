package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableFourBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryReply
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.durableTaskBucket
import io.github.stream29.kodex.identity.UserContext
import java.sql.Connection
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Validated G86 personal [PersonalQueryKey.TasksPartition] read request enforcing §5.4/§5.6 budgets:
 * default page size `50`, allowed `1..200`, and strict ordering of [afterKeyExclusive] after any
 * frozen [QuerySegmentBounds.segmentStartExclusive].
 */
public data class PersonalTasksPartitionReadRequest(
    public val queryKey: PersonalQueryKey.TasksPartition,
    public val segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey? = null,
    public val limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        require(limit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
            "PersonalTasksPartitionReadRequest.limit must be in " +
                "${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $limit."
        }
        val startExclusive = segment.segmentStartExclusive
        if (startExclusive != null && afterKeyExclusive != null) {
            require(afterKeyExclusive > startExclusive) {
                "afterKeyExclusive ($afterKeyExclusive) must be strictly after segmentStartExclusive ($startExclusive)."
            }
        }
    }

    /** Effective exclusive keyset lower bound in `updatedAt DESC NULLS LAST, agentId DESC` order. */
    public val effectiveAfterExclusive: DurableSortKey.UpdatedAtDescAgentKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive
}

/**
 * Validates a G86 personal [PersonalQueryKey.TasksPartition] read request without throwing,
 * returning `null` if [limit] is outside `1..200` or [afterKeyExclusive] is not strictly after
 * [QuerySegmentBounds.segmentStartExclusive] (§5.4, §5.6).
 */
public fun validatePersonalTasksPartitionReadRequestOrNull(
    queryKey: PersonalQueryKey.TasksPartition,
    segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey> = QuerySegmentBounds.initial(),
    afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey? = null,
    limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
): PersonalTasksPartitionReadRequest? {
    if (limit !in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        return null
    }
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null && afterKeyExclusive <= startExclusive) {
        return null
    }
    return PersonalTasksPartitionReadRequest(
        queryKey = queryKey,
        segment = segment,
        afterKeyExclusive = afterKeyExclusive,
        limit = limit,
    )
}

/**
 * One ordered durable root item in a G86 personal [PersonalQueryKey.TasksPartition] page (§5.3, §5.4).
 *
 * Pairs authoritative `D + committedTurnClock` ([AgentRead], never fabricated `L`) with its frozen
 * durable keyset [sortKey] (`updatedAt DESC NULLS LAST, agentId DESC`).
 */
public data class PersonalTasksPartitionItem(
    public val read: AgentRead,
    public val sortKey: DurableSortKey.UpdatedAtDescAgentKey,
) {
    init {
        require(read.identity.isRoot) {
            "PersonalTasksPartitionItem requires a root AgentRead, got ${read.identity}."
        }
        require(sortKey.agentId == read.identity.agentId && sortKey.updatedAt == read.durable.updatedAt) {
            "PersonalTasksPartitionItem sortKey ($sortKey) must match AgentRead (${read.identity.agentId}, ${read.durable.updatedAt})."
        }
    }

    public val agentId: AgentId
        get() = read.identity.agentId

    public val durable: DurableAgentState
        get() = read.durable

    public val committedTurnClock: TurnClock
        get() = read.committedTurnClock
}

/**
 * Authoritative durable snapshot for one G86 personal [PersonalQueryKey.TasksPartition] query
 * captured inside a single primary `REPEATABLE READ READ ONLY` cut `Hq` (§5.1–§5.4, §5.6).
 *
 * - [items]: ordered page of `D + committedTurnClock` ([AgentRead]) matching the exact keyset slice
 *   (no fabricated `L`, no live `ActiveSet` overlay correction).
 * - [durableFourBuckets]: authoritative query-wide `Count_D(q, Hq)` across all four buckets
 *   (`AwaitingReply`, `Running`, `Error`, `Idle`, preserving independent `durableAwaitCount` and
 *   `durableErrorCount` even inside `AwaitingReply`) for the entire filtered query scope (including
 *   unloaded pages/segments, never inferred from [items]).
 * - [atomicPartitionCounts]: when [queryKey.environmentId] is non-null, carries the exact atomic
 *   `(bucket, environmentId, lifecycleKind)` counts returned by [RootDurableAggregates.readTasksAggregates];
 *   empty when [queryKey.environmentId] is `null` (all-environments aggregate computed by one full-scope
 *   set-based SQL query).
 */
public data class PersonalTasksPartitionSnapshot(
    public val queryKey: PersonalQueryKey.TasksPartition,
    public val segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    public val afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    public val items: List<PersonalTasksPartitionItem>,
    public val pageInfo: QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>,
    public val durableFourBuckets: DurableFourBucketCounts,
    public val atomicPartitionCounts: Map<TasksAggregateKey, DurableBucketCounts> = emptyMap(),
) {
    init {
        require(items.size <= pageInfo.requestedLimit) {
            "PersonalTasksPartitionSnapshot items (${items.size}) exceed requestedLimit (${pageInfo.requestedLimit})."
        }
        require(items.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match last item sortKey " +
                "(${items.lastOrNull()?.sortKey})."
        }
        if (pageInfo.hasMore) {
            require(items.size == pageInfo.requestedLimit) {
                "hasMore == true requires full page (${pageInfo.requestedLimit}), got ${items.size}."
            }
        }
        require(items.size.toLong() <= durableFourBuckets[queryKey.bucket].total) {
            "Page items (${items.size}) cannot exceed durable bucket total " +
                "(${durableFourBuckets[queryKey.bucket].total}) for ${queryKey.bucket}."
        }
    }

    /** Authoritative durable counts for this partition's own bucket (`durableFourBuckets[queryKey.bucket]`). */
    public val partitionDurableCounts: DurableBucketCounts
        get() = durableFourBuckets[queryKey.bucket]

    /** Strictly ordered root [AgentId]s in this page. */
    public val orderedAgentIds: List<AgentId>
        get() = items.map(PersonalTasksPartitionItem::agentId)

    /** Builds the §5.3 canonical `QueryReply(snapshot, cut, pageInfo)` for cut [cut]. */
    public fun toQueryReply(
        cut: AgentWatermark,
    ): QueryReply<PersonalTasksPartitionSnapshot, QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>> =
        QueryReply(
            snapshot = this,
            cut = cut,
            pageInfo = pageInfo,
        )
}

/** Converts a ready [PersonalTasksPartitionSnapshot] result into its canonical §5.3 [QueryReply]. */
public fun PersonalQuerySnapshotResult.Ready<PersonalTasksPartitionSnapshot>.toQueryReply():
    QueryReply<PersonalTasksPartitionSnapshot, QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>> =
    value.toQueryReply(cut)

/**
 * Same-RR G86 personal [PersonalQueryKey.TasksPartition] reader combining
 * [PersonalRootKeysetReader.readTasksPartitionPage], [PersonalQueryContext.readOwnedAgents],
 * [RootDurableAggregates], and full-scope set-based four-bucket totals inside
 * [PersonalQuerySnapshot.execute] (§2.6, §5.1–§5.6, U13).
 *
 * Invariants:
 * - Strictly consumes [PersonalQuerySnapshot.execute] / [PersonalQueryContext] without opening
 *   secondary transactions, fabricating `H_agent`, guessing `L`, or applying `ActiveSet` corrections.
 * - Hydrates only the bounded keyset hit page (`<= 200` roots) via one batched `readOwnedAgents`
 *   read (never scanning all owner entities or issuing per-row follow-up SQL).
 * - Computes query-wide durable four-bucket totals (including independent `durableAwaitCount` and
 *   `durableErrorCount` inside `AwaitingReply`) over the complete filtered scope (including unloaded
 *   pages and segments): via [RootDurableAggregates.readTasksAggregates] when `environmentId != null`,
 *   and via one bounded set-based SQL query when `environmentId == null`.
 * - Fails closed on unauthorized callers, unavailable principals, `minWatermark` violations,
 *   missing/mismatched hydrated rows, or aggregate/page inconsistencies (never returning an empty
 *   list as success on corruption or denial).
 */
public object PersonalTaskRead {
    /**
     * Creates a composable same-connection [PersonalQueryReader] for one G86 personal
     * [PersonalQueryKey.TasksPartition] page and its query-wide durable four-bucket totals.
     */
    public fun partitionReader(
        request: PersonalTasksPartitionReadRequest,
    ): PersonalQueryReader<PersonalTasksPartitionSnapshot> = PersonalQueryReader { context ->
        readTasksPartitionInContext(context = context, request = request)
    }

    /**
     * Executes a G86 personal [PersonalQueryKey.TasksPartition] read on the caller's already-open
     * primary `REPEATABLE READ READ ONLY` [connection] via [PersonalQuerySnapshot.execute] (§5.3).
     */
    public fun readTasksPartition(
        connection: Connection,
        caller: UserContext,
        request: PersonalTasksPartitionReadRequest,
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalTasksPartitionSnapshot> = PersonalQuerySnapshot.execute(
        connection = connection,
        caller = caller,
        minWatermark = minWatermark,
        reader = partitionReader(request),
    )

    /**
     * Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] via
     * [PersonalQuerySnapshot.execute] to execute a G86 personal [PersonalQueryKey.TasksPartition]
     * read aligned to cut `Hq` (§5.3).
     */
    public suspend fun readTasksPartition(
        database: PostgresDatabase,
        caller: UserContext,
        request: PersonalTasksPartitionReadRequest,
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalTasksPartitionSnapshot> = PersonalQuerySnapshot.execute(
        database = database,
        caller = caller,
        minWatermark = minWatermark,
        dispatcher = dispatcher,
        reader = partitionReader(request),
    )
}

private fun readTasksPartitionInContext(
    context: PersonalQueryContext,
    request: PersonalTasksPartitionReadRequest,
): PersonalQueryReadOutcome<PersonalTasksPartitionSnapshot> {
    val keysetSlice = when (
        val keysetResult = PersonalRootKeysetReader.readTasksPartitionPage(
            connection = context.connection,
            owner = context.owner,
            queryKey = request.queryKey,
            segment = request.segment,
            afterKeyExclusive = request.afterKeyExclusive,
            limit = request.limit,
        )
    ) {
        is PersonalRootKeysetResult.PrincipalUnavailable ->
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        is PersonalRootKeysetResult.Ready -> keysetResult.value
    }

    val ownedReads = when (val hydrated = context.readOwnedAgents(keysetSlice.distinctAgentIds)) {
        is PersonalQueryReadOutcome.Corrupted -> return hydrated
        is PersonalQueryReadOutcome.Ready -> hydrated.value
    }
    val items = hydrateAndVerifyTasksItemsOrNull(
        owner = context.owner,
        queryKey = request.queryKey,
        slice = keysetSlice,
        readsById = ownedReads,
    ) ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)

    val (durableFourBuckets, atomicCounts) = readQueryWideDurableFourBuckets(
        connection = context.connection,
        owner = context.owner,
        queryKey = request.queryKey,
    ) ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)

    val partitionTotal = durableFourBuckets[request.queryKey.bucket].total
    if (items.size.toLong() > partitionTotal) {
        return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
    }
    if (keysetSlice.pageInfo.hasMore && items.size.toLong() >= partitionTotal) {
        return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
    }
    if (request.effectiveAfterExclusive == null &&
        !keysetSlice.pageInfo.hasMore &&
        items.size.toLong() != partitionTotal
    ) {
        return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
    }

    return PersonalQueryReadOutcome.Ready(
        PersonalTasksPartitionSnapshot(
            queryKey = request.queryKey,
            segment = keysetSlice.segment,
            afterKeyExclusive = keysetSlice.afterKeyExclusive,
            items = items,
            pageInfo = keysetSlice.pageInfo,
            durableFourBuckets = durableFourBuckets,
            atomicPartitionCounts = atomicCounts,
        ),
    )
}

private fun hydrateAndVerifyTasksItemsOrNull(
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.TasksPartition,
    slice: PersonalRootKeysetSlice,
    readsById: Map<AgentId, AgentRead>,
): List<PersonalTasksPartitionItem>? {
    if (slice.entries.isEmpty()) {
        return if (readsById.isEmpty()) emptyList() else null
    }
    if (readsById.size != slice.entries.size) {
        return null
    }
    val items = ArrayList<PersonalTasksPartitionItem>(slice.entries.size)
    for (entry in slice.entries) {
        val read = readsById[entry.id] ?: return null
        val identity = read.identity
        if (!identity.isRoot ||
            identity.tenantId != owner.tenantId ||
            identity.ownerUserId != owner.ownerUserId
        ) {
            return null
        }
        val durable = read.durable
        if (durable.updatedAt != entry.sortKey.updatedAt) {
            return null
        }
        if (durable.durableTaskBucket() != queryKey.bucket) {
            return null
        }
        val lifecycleKind = durable.lifecycle?.kind ?: return null
        if (!queryKey.filter.matches(lifecycleKind)) {
            return null
        }
        val expectedEnv = queryKey.environmentId
        if (expectedEnv != null && durable.cwd.environmentId != expectedEnv) {
            return null
        }
        items.add(
            PersonalTasksPartitionItem(
                read = read,
                sortKey = entry.sortKey,
            ),
        )
    }
    return items
}

private fun readQueryWideDurableFourBuckets(
    connection: Connection,
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.TasksPartition,
): Pair<DurableFourBucketCounts, Map<TasksAggregateKey, DurableBucketCounts>>? {
    val envId = queryKey.environmentId
    if (envId != null) {
        return readEnvironmentScopedDurableFourBuckets(
            connection = connection,
            owner = owner,
            environmentId = envId,
            filter = queryKey.filter,
        )
    }
    val fourBuckets = readAllEnvironmentsDurableFourBuckets(
        connection = connection,
        owner = owner,
        filter = queryKey.filter,
    ) ?: return null
    return fourBuckets to emptyMap()
}

private fun readEnvironmentScopedDurableFourBuckets(
    connection: Connection,
    owner: ProjectionOwner,
    environmentId: String,
    filter: RootLifecycleFilter,
): Pair<DurableFourBucketCounts, Map<TasksAggregateKey, DurableBucketCounts>>? {
    val lifecycles = matchingLifecycleKinds(filter)
    val atomicKeys = LinkedHashSet<TasksAggregateKey>(TaskSessionStatus.entries.size * lifecycles.size)
    for (bucket in TaskSessionStatus.entries) {
        for (lifecycleKind in lifecycles) {
            atomicKeys.add(
                TasksAggregateKey(
                    bucket = bucket,
                    environmentId = environmentId,
                    lifecycleKind = lifecycleKind,
                ),
            )
        }
    }
    val atomicCounts = when (
        val read = RootDurableAggregates.readTasksAggregates(
            connection = connection,
            owner = owner,
            keys = atomicKeys,
        )
    ) {
        is PersonalDurableAggregateReadResult.ResyncRequired -> return null
        is PersonalDurableAggregateReadResult.Ready -> read.replacements
    }
    if (atomicCounts.size != atomicKeys.size || atomicCounts.keys != atomicKeys) {
        return null
    }
    val awaitingReply = sumBucketAcrossLifecyclesOrNull(
        atomicCounts = atomicCounts,
        bucket = TaskSessionStatus.AwaitingReply,
        environmentId = environmentId,
        lifecycles = lifecycles,
    ) ?: return null
    val running = sumBucketAcrossLifecyclesOrNull(
        atomicCounts = atomicCounts,
        bucket = TaskSessionStatus.Running,
        environmentId = environmentId,
        lifecycles = lifecycles,
    ) ?: return null
    val error = sumBucketAcrossLifecyclesOrNull(
        atomicCounts = atomicCounts,
        bucket = TaskSessionStatus.Error,
        environmentId = environmentId,
        lifecycles = lifecycles,
    ) ?: return null
    val idle = sumBucketAcrossLifecyclesOrNull(
        atomicCounts = atomicCounts,
        bucket = TaskSessionStatus.Idle,
        environmentId = environmentId,
        lifecycles = lifecycles,
    ) ?: return null

    val fourBuckets = buildDurableFourBucketCountsOrNull(
        awaitingReply = awaitingReply,
        running = running,
        error = error,
        idle = idle,
    ) ?: return null
    return fourBuckets to atomicCounts
}

private fun readAllEnvironmentsDurableFourBuckets(
    connection: Connection,
    owner: ProjectionOwner,
    filter: RootLifecycleFilter,
): DurableFourBucketCounts? {
    val sql = when {
        !filter.includeArchived && !filter.includeScheduled -> SelectAllEnvTasksActiveOnlySql
        !filter.includeArchived && filter.includeScheduled -> SelectAllEnvTasksActiveAndScheduledSql
        filter.includeArchived && !filter.includeScheduled -> SelectAllEnvTasksActiveAndArchivedSql
        else -> SelectAllEnvTasksAllLifecyclesSql
    }
    val byBucket = LinkedHashMap<TaskSessionStatus, DurableBucketCounts>(TaskSessionStatus.entries.size)
    connection.prepareStatement(sql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val bucketCode = rows.getString(1) ?: return null
                val bucket = parseTaskBucketCodeOrNull(bucketCode) ?: return null
                val total = rows.getLong(2)
                if (rows.wasNull() || total < 0L) return null
                val awaitCount = rows.getLong(3)
                if (rows.wasNull() || awaitCount < 0L) return null
                val errorCount = rows.getLong(4)
                if (rows.wasNull() || errorCount < 0L) return null
                if (awaitCount > total - errorCount) return null
                val counts = if (total == 0L) {
                    DurableBucketCounts.Zero
                } else {
                    DurableBucketCounts(
                        total = total,
                        durableAwaitCount = awaitCount,
                        durableErrorCount = errorCount,
                    )
                }
                if (byBucket.put(bucket, counts) != null) return null
            }
        }
    }
    return buildDurableFourBucketCountsOrNull(
        awaitingReply = byBucket[TaskSessionStatus.AwaitingReply] ?: DurableBucketCounts.Zero,
        running = byBucket[TaskSessionStatus.Running] ?: DurableBucketCounts.Zero,
        error = byBucket[TaskSessionStatus.Error] ?: DurableBucketCounts.Zero,
        idle = byBucket[TaskSessionStatus.Idle] ?: DurableBucketCounts.Zero,
    )
}

private fun matchingLifecycleKinds(filter: RootLifecycleFilter): List<SessionLifecycleKind> = buildList(3) {
    add(SessionLifecycleKind.Active)
    if (filter.includeScheduled) add(SessionLifecycleKind.Scheduled)
    if (filter.includeArchived) add(SessionLifecycleKind.Archived)
}

private fun sumBucketAcrossLifecyclesOrNull(
    atomicCounts: Map<TasksAggregateKey, DurableBucketCounts>,
    bucket: TaskSessionStatus,
    environmentId: String,
    lifecycles: List<SessionLifecycleKind>,
): DurableBucketCounts? {
    var total = 0L
    var awaitCount = 0L
    var errorCount = 0L
    for (lifecycleKind in lifecycles) {
        val part = atomicCounts[TasksAggregateKey(bucket, environmentId, lifecycleKind)] ?: return null
        total = checkedAddNonNegative(total, part.total) ?: return null
        awaitCount = checkedAddNonNegative(awaitCount, part.durableAwaitCount) ?: return null
        errorCount = checkedAddNonNegative(errorCount, part.durableErrorCount) ?: return null
    }
    if (awaitCount > total - errorCount) return null
    return if (total == 0L) {
        DurableBucketCounts.Zero
    } else {
        DurableBucketCounts(
            total = total,
            durableAwaitCount = awaitCount,
            durableErrorCount = errorCount,
        )
    }
}

private fun buildDurableFourBucketCountsOrNull(
    awaitingReply: DurableBucketCounts,
    running: DurableBucketCounts,
    error: DurableBucketCounts,
    idle: DurableBucketCounts,
): DurableFourBucketCounts? {
    if (running.durableAwaitCount != running.total || running.durableErrorCount != 0L) return null
    if (error.durableAwaitCount != 0L || error.durableErrorCount != error.total) return null
    if (idle.durableAwaitCount != 0L || idle.durableErrorCount != 0L) return null
    return DurableFourBucketCounts(
        awaitingReply = awaitingReply,
        running = running,
        error = error,
        idle = idle,
    )
}

private fun checkedAddNonNegative(a: Long, b: Long): Long? {
    if (a < 0L || b < 0L || a > Long.MAX_VALUE - b) return null
    return a + b
}

private fun parseTaskBucketCodeOrNull(raw: String): TaskSessionStatus? = when (raw) {
    TaskBucketAwaitingReplySql -> TaskSessionStatus.AwaitingReply
    TaskBucketRunningSql -> TaskSessionStatus.Running
    TaskBucketErrorSql -> TaskSessionStatus.Error
    TaskBucketIdleSql -> TaskSessionStatus.Idle
    else -> null
}

private const val TaskBucketAwaitingReplySql: String = "awaiting_reply"
private const val TaskBucketRunningSql: String = "running"
private const val TaskBucketErrorSql: String = "error"
private const val TaskBucketIdleSql: String = "idle"

private val TaskAwaitPhaseWireSql: String = DurablePhase.AwaitPending.wireName
private val TaskFailurePhaseWireSql: String = DurablePhase.CompletedFailure.wireName
private val TaskCancelledPhaseWireSql: String = DurablePhase.CompletedCancelled.wireName
private val TaskRootActiveWireSql: String = AgentSessionType.Active.wireName
private val TaskRootScheduledWireSql: String = AgentSessionType.Scheduled.wireName
private val TaskRootArchivedWireSql: String = AgentSessionType.Archived.wireName

private fun buildAllEnvTasksFourBucketSql(
    archivedConditionSql: String,
    sessionTypePredicateSql: String,
): String = """
    SELECT
        CASE
            WHEN a.has_pending_ask IS TRUE THEN '$TaskBucketAwaitingReplySql'
            WHEN a.durable_phase = '$TaskAwaitPhaseWireSql' THEN '$TaskBucketRunningSql'
            WHEN a.durable_phase IN ('$TaskFailurePhaseWireSql', '$TaskCancelledPhaseWireSql') THEN '$TaskBucketErrorSql'
            ELSE '$TaskBucketIdleSql'
        END AS bucket_code,
        COUNT(*)::bigint AS total_count,
        COUNT(*) FILTER (WHERE a.durable_phase = '$TaskAwaitPhaseWireSql')::bigint AS durable_await_count,
        COUNT(*) FILTER (
            WHERE a.durable_phase IN ('$TaskFailurePhaseWireSql', '$TaskCancelledPhaseWireSql')
        )::bigint AS durable_error_count
    FROM agents AS a
    WHERE a.tenant_id = ?
      AND a.owner_user_id = ?
      AND a.parent_agent_id IS NULL
      $archivedConditionSql
      AND $sessionTypePredicateSql
    GROUP BY 1
""".trimIndent()

private val SelectAllEnvTasksActiveOnlySql: String = buildAllEnvTasksFourBucketSql(
    archivedConditionSql = "AND a.archived_at IS NULL",
    sessionTypePredicateSql = "a.session_type = '$TaskRootActiveWireSql'",
)

private val SelectAllEnvTasksActiveAndScheduledSql: String = buildAllEnvTasksFourBucketSql(
    archivedConditionSql = "AND a.archived_at IS NULL",
    sessionTypePredicateSql = "a.session_type IN ('$TaskRootActiveWireSql', '$TaskRootScheduledWireSql')",
)

private val SelectAllEnvTasksActiveAndArchivedSql: String = buildAllEnvTasksFourBucketSql(
    archivedConditionSql = "",
    sessionTypePredicateSql = "a.session_type IN ('$TaskRootActiveWireSql', '$TaskRootArchivedWireSql')",
)

private val SelectAllEnvTasksAllLifecyclesSql: String = buildAllEnvTasksFourBucketSql(
    archivedConditionSql = "",
    sessionTypePredicateSql = "a.session_type IN ('$TaskRootActiveWireSql', '$TaskRootScheduledWireSql', '$TaskRootArchivedWireSql')",
)
