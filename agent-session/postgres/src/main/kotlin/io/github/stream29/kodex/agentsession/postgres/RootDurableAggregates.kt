package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAffectedScopes
import io.github.stream29.kodex.app.sessioncatalog.contract.HotPathEligibility
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksAggregateKey
import java.sql.Array as SqlArray
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant

/** Maximum bounded root aggregate keys per set-based PostgreSQL `unnest` query (§5.2, M4). */
public const val RootDurableAggregateQueryBatchSize: Int = 128

/**
 * Hard upper bound on affected keys per root aggregate dimension resolved per folded batch before
 * failing closed with [PersonalDurableAggregateReadResult.ResyncRequired] and
 * [ProjectionResyncReason.DeltaBudgetExceeded] without truncation (§4.2, §5.2).
 */
public const val RootDurableAggregateMaxKeysPerDimension: Int = 256

/** Closed set of all four personal root lifecycle filter combinations (§5.2). */
public val AllRootLifecycleFilters: Set<RootLifecycleFilter> = linkedSetOf(
    RootLifecycleFilter(includeArchived = false, includeScheduled = false),
    RootLifecycleFilter(includeArchived = false, includeScheduled = true),
    RootLifecycleFilter(includeArchived = true, includeScheduled = false),
    RootLifecycleFilter(includeArchived = true, includeScheduled = true),
)

/** Validated bounded query and key limits for [RootDurableAggregates]. */
public data class RootDurableAggregateBudget(
    public val maxTasksKeys: Int = RootDurableAggregateMaxKeysPerDimension,
    public val maxSessionGroupKeys: Int = RootDurableAggregateMaxKeysPerDimension,
    public val maxEnvironmentIds: Int = RootDurableAggregateMaxKeysPerDimension,
    public val batchSize: Int = RootDurableAggregateQueryBatchSize,
) {
    init {
        require(maxTasksKeys > 0) { "maxTasksKeys must be positive, got $maxTasksKeys." }
        require(maxSessionGroupKeys > 0) { "maxSessionGroupKeys must be positive, got $maxSessionGroupKeys." }
        require(maxEnvironmentIds > 0) { "maxEnvironmentIds must be positive, got $maxEnvironmentIds." }
        require(batchSize in 1..RootDurableAggregateQueryBatchSize) {
            "batchSize must be in 1..$RootDurableAggregateQueryBatchSize, got $batchSize."
        }
    }
}

/**
 * Atomic key for a durable Sessions environment parent aggregate `(environmentId, filter)` (§5.2).
 *
 * `distinctCwdCount` is computed with true SQL `COUNT(DISTINCT cwd_path)` under [filter] rather
 * than summing across overlapping lifecycles.
 */
public data class EnvironmentSessionAggregateKey(
    public val environmentId: String,
    public val filter: RootLifecycleFilter,
) {
    init {
        require(environmentId.isNotBlank()) { "environmentId must not be blank." }
    }
}

/**
 * Caller-supplied completeness proof for the §5.2 monotonic `max(updatedAt)` hot path.
 *
 * Defaults to [None] (fail-closed: every affected Sessions group and environment parent receives
 * an authoritative same-RR replacement). A key enters `monotonicSessionGroupKeys` /
 * `monotonicEnvironmentKeys` ONLY when BOTH:
 * 1. Pre-fold [FoldedAffectedScopes] classified every intermediate transition touching that key as
 *    [HotPathEligibility.MonotonicUpdatedAtOnly], AND
 * 2. This proof confirms complete, continuous, aligned coverage for that key.
 */
public interface RootHotPathCompletenessProof {
    public fun isSessionGroupComplete(key: SessionGroupAggregateKey): Boolean
    public fun isEnvironmentComplete(key: EnvironmentSessionAggregateKey): Boolean

    public data object None : RootHotPathCompletenessProof {
        public override fun isSessionGroupComplete(key: SessionGroupAggregateKey): Boolean = false
        public override fun isEnvironmentComplete(key: EnvironmentSessionAggregateKey): Boolean = false
    }
}

/**
 * Authoritative durable root aggregate absolute replacements and proven-complete monotonic hot-path
 * keys resolved inside one primary `REPEATABLE READ READ ONLY` snapshot (§5.1, §5.2).
 *
 * Covers strictly `tasksKeys`, `sessionGroupHotPaths`, and `environmentHotPaths`:
 * - Every requested `TasksAggregateKey` appears in [tasksByKey] (including emptied/deleted keys
 *   mapped explicitly to [DurableBucketCounts.Zero]) with independent `durableAwaitCount` and
 *   `durableErrorCount` preserved even inside `AwaitingReply`.
 * - Every requested `SessionGroupAggregateKey` appears in exactly one of [sessionGroupsByKey]
 *   (authoritative replacement, including [DurableSessionGroupAggregate.Zero]) or
 *   [monotonicSessionGroupKeys] (proven-complete monotonic `max(updatedAt)` hot path only).
 * - Every requested `EnvironmentSessionAggregateKey` appears in exactly one of
 *   [environmentSessionsByKey] (authoritative replacement with deduplicated `distinctCwdCount`,
 *   including [DurableEnvironmentSessionAggregate.Zero]) or [monotonicEnvironmentKeys].
 */
public data class RootDurableAggregateReplacements(
    public val tasksByKey: Map<TasksAggregateKey, DurableBucketCounts> = emptyMap(),
    public val sessionGroupsByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate> = emptyMap(),
    public val monotonicSessionGroupKeys: Set<SessionGroupAggregateKey> = emptySet(),
    public val environmentSessionsByKey: Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate> = emptyMap(),
    public val monotonicEnvironmentKeys: Set<EnvironmentSessionAggregateKey> = emptySet(),
) {
    init {
        require(sessionGroupsByKey.keys.none { it in monotonicSessionGroupKeys }) {
            "SessionGroupAggregateKey cannot appear in both sessionGroupsByKey and monotonicSessionGroupKeys."
        }
        require(environmentSessionsByKey.keys.none { it in monotonicEnvironmentKeys }) {
            "EnvironmentSessionAggregateKey cannot appear in both environmentSessionsByKey and monotonicEnvironmentKeys."
        }
    }

    public val isEmpty: Boolean
        get() = tasksByKey.isEmpty() &&
            sessionGroupsByKey.isEmpty() &&
            monotonicSessionGroupKeys.isEmpty() &&
            environmentSessionsByKey.isEmpty() &&
            monotonicEnvironmentKeys.isEmpty()

    public companion object {
        public val Empty: RootDurableAggregateReplacements = RootDurableAggregateReplacements()
    }
}

/**
 * Same-connection primary `REPEATABLE READ READ ONLY` reader for personal root durable aggregates
 * covering Tasks four-bucket partitions, Sessions `(environmentId, cwdPath, lifecycle)` groups, and
 * Sessions environment parents (§5.1, §5.2, M4).
 *
 * Invariants:
 * - Consumes strictly the caller's active primary RR RO [Connection], personal [ProjectionOwner]
 *   (`tenant_id + owner_user_id`), and pre-fold [FoldedAffectedScopes] (`tasksKeys`,
 *   `sessionGroupHotPaths`, `environmentHotPaths`).
 * - Executes bounded set-based SQL over `agents` (`parent_agent_id IS NULL`) without fetching full
 *   owner entities, without row-by-row SQL loops, without locks/writes, without Redis running state,
 *   and without legacy `catalog_frontier` / nine-value inference.
 * - Isolates unarchived (`Active`, `Scheduled`, `archived_at IS NULL`) from archived (`Root.Archived`)
 *   SQL paths so default traffic hits M4 partial indexes without scanning 8000+ archived roots;
 *   computes `latestUpdatedAt` via full index sort order `(updated_at DESC NULLS LAST, agent_id DESC) LIMIT 1`.
 * - Fails closed with [PersonalDurableAggregateReadResult.ResyncRequired] on inactive/deleting owner,
 *   budget overflow (without truncation), missing/duplicate query rows, or count invariant violations.
 */
public object RootDurableAggregates {
    /**
     * Reads authoritative Tasks, Sessions group, and Sessions environment parent durable aggregate
     * replacements for all root dimensions in [affectedScopes] on the caller's active primary
     * `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readAffectedRootAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        affectedScopes: FoldedAffectedScopes,
        hotPathProof: RootHotPathCompletenessProof = RootHotPathCompletenessProof.None,
        environmentFilters: Set<RootLifecycleFilter> = AllRootLifecycleFilters,
        budget: RootDurableAggregateBudget = RootDurableAggregateBudget(),
    ): PersonalDurableAggregateReadResult<RootDurableAggregateReplacements> {
        require(environmentFilters.isNotEmpty()) {
            "environmentFilters must not be empty."
        }
        if (!requirePrimaryRepeatableReadOnlyAndActiveOwner(connection, owner)) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        val tasksKeys = affectedScopes.tasksKeys
        val sessionGroupHotPaths = affectedScopes.sessionGroupHotPaths
        val environmentHotPaths = affectedScopes.environmentHotPaths
        if (tasksKeys.isEmpty() && sessionGroupHotPaths.isEmpty() && environmentHotPaths.isEmpty()) {
            return PersonalDurableAggregateReadResult.Ready(RootDurableAggregateReplacements.Empty)
        }
        if (tasksKeys.size > budget.maxTasksKeys ||
            sessionGroupHotPaths.size > budget.maxSessionGroupKeys ||
            environmentHotPaths.size > budget.maxEnvironmentIds
        ) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.DeltaBudgetExceeded)
        }
        for (envId in environmentHotPaths.keys) {
            if (envId.isBlank()) {
                return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
            }
        }

        val authoritativeSessionGroups = LinkedHashSet<SessionGroupAggregateKey>()
        val monotonicSessionGroups = LinkedHashSet<SessionGroupAggregateKey>()
        for ((key, eligibility) in sessionGroupHotPaths) {
            if (eligibility == HotPathEligibility.MonotonicUpdatedAtOnly &&
                hotPathProof.isSessionGroupComplete(key)
            ) {
                monotonicSessionGroups.add(key)
            } else {
                authoritativeSessionGroups.add(key)
            }
        }

        val authoritativeEnvironmentKeys = LinkedHashSet<EnvironmentSessionAggregateKey>()
        val monotonicEnvironmentKeys = LinkedHashSet<EnvironmentSessionAggregateKey>()
        val expectedEnvironmentKeyCount = environmentHotPaths.size * environmentFilters.size
        for ((envId, eligibility) in environmentHotPaths) {
            for (filter in environmentFilters) {
                val key = EnvironmentSessionAggregateKey(environmentId = envId, filter = filter)
                if (eligibility == HotPathEligibility.MonotonicUpdatedAtOnly &&
                    hotPathProof.isEnvironmentComplete(key)
                ) {
                    monotonicEnvironmentKeys.add(key)
                } else {
                    authoritativeEnvironmentKeys.add(key)
                }
            }
        }

        val tasksByKey = if (tasksKeys.isEmpty()) {
            emptyMap()
        } else {
            queryTasksAggregatesVerified(connection, owner, tasksKeys, budget.batchSize)
                ?: return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (tasksByKey.size != tasksKeys.size || tasksByKey.keys != tasksKeys) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }

        val sessionGroupsByKey = if (authoritativeSessionGroups.isEmpty()) {
            emptyMap()
        } else {
            querySessionGroupAggregatesVerified(connection, owner, authoritativeSessionGroups, budget.batchSize)
                ?: return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (sessionGroupsByKey.size != authoritativeSessionGroups.size ||
            sessionGroupsByKey.keys != authoritativeSessionGroups ||
            sessionGroupsByKey.size + monotonicSessionGroups.size != sessionGroupHotPaths.size
        ) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }

        val environmentSessionsByKey = if (authoritativeEnvironmentKeys.isEmpty()) {
            emptyMap()
        } else {
            queryEnvironmentSessionAggregatesVerified(connection, owner, authoritativeEnvironmentKeys, budget.batchSize)
                ?: return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (environmentSessionsByKey.size != authoritativeEnvironmentKeys.size ||
            environmentSessionsByKey.keys != authoritativeEnvironmentKeys ||
            environmentSessionsByKey.size + monotonicEnvironmentKeys.size != expectedEnvironmentKeyCount
        ) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }

        return PersonalDurableAggregateReadResult.Ready(
            RootDurableAggregateReplacements(
                tasksByKey = tasksByKey,
                sessionGroupsByKey = sessionGroupsByKey,
                monotonicSessionGroupKeys = monotonicSessionGroups,
                environmentSessionsByKey = environmentSessionsByKey,
                monotonicEnvironmentKeys = monotonicEnvironmentKeys,
            ),
        )
    }

    /**
     * Reads authoritative Tasks durable four-bucket counts for the exact bounded [keys] set on the
     * caller's active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readTasksAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        keys: Set<TasksAggregateKey>,
        budget: RootDurableAggregateBudget = RootDurableAggregateBudget(),
    ): PersonalDurableAggregateReadResult<Map<TasksAggregateKey, DurableBucketCounts>> {
        if (!requirePrimaryRepeatableReadOnlyAndActiveOwner(connection, owner)) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (keys.isEmpty()) {
            return PersonalDurableAggregateReadResult.Ready(emptyMap())
        }
        if (keys.size > budget.maxTasksKeys) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.DeltaBudgetExceeded)
        }
        val result = queryTasksAggregatesVerified(connection, owner, keys, budget.batchSize)
            ?: return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        if (result.size != keys.size || result.keys != keys) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        return PersonalDurableAggregateReadResult.Ready(result)
    }

    /**
     * Reads authoritative Sessions `(environmentId, cwdPath, lifecycle)` durable group aggregates
     * for the exact bounded [keys] set on the caller's active primary `REPEATABLE READ READ ONLY`
     * [connection].
     */
    public fun readSessionGroupAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        keys: Set<SessionGroupAggregateKey>,
        budget: RootDurableAggregateBudget = RootDurableAggregateBudget(),
    ): PersonalDurableAggregateReadResult<Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>> {
        if (!requirePrimaryRepeatableReadOnlyAndActiveOwner(connection, owner)) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (keys.isEmpty()) {
            return PersonalDurableAggregateReadResult.Ready(emptyMap())
        }
        if (keys.size > budget.maxSessionGroupKeys) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.DeltaBudgetExceeded)
        }
        val result = querySessionGroupAggregatesVerified(connection, owner, keys, budget.batchSize)
            ?: return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        if (result.size != keys.size || result.keys != keys) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        return PersonalDurableAggregateReadResult.Ready(result)
    }

    /**
     * Reads authoritative Sessions environment parent durable aggregates (`distinctCwdCount`,
     * `durableAwaitCount`, `durableErrorCount`, `latestUpdatedAt`) for the exact bounded [keys] set
     * on the caller's active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readEnvironmentSessionAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        keys: Set<EnvironmentSessionAggregateKey>,
        budget: RootDurableAggregateBudget = RootDurableAggregateBudget(),
    ): PersonalDurableAggregateReadResult<Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>> {
        if (!requirePrimaryRepeatableReadOnlyAndActiveOwner(connection, owner)) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (keys.isEmpty()) {
            return PersonalDurableAggregateReadResult.Ready(emptyMap())
        }
        val distinctEnvironments = keys.mapTo(HashSet()) { it.environmentId }
        if (distinctEnvironments.size > budget.maxEnvironmentIds) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.DeltaBudgetExceeded)
        }
        val result = queryEnvironmentSessionAggregatesVerified(connection, owner, keys, budget.batchSize)
            ?: return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        if (result.size != keys.size || result.keys != keys) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        return PersonalDurableAggregateReadResult.Ready(result)
    }
}

private fun queryTasksAggregatesVerified(
    connection: Connection,
    owner: ProjectionOwner,
    keys: Set<TasksAggregateKey>,
    batchSize: Int,
): Map<TasksAggregateKey, DurableBucketCounts>? {
    val unarchived = ArrayList<TasksAggregateKey>()
    val archived = ArrayList<TasksAggregateKey>()
    for (key in keys) {
        if (key.lifecycleKind == SessionLifecycleKind.Archived) {
            archived.add(key)
        } else {
            unarchived.add(key)
        }
    }
    val results = LinkedHashMap<TasksAggregateKey, DurableBucketCounts>(keys.size)
    for (chunk in unarchived.chunked(batchSize)) {
        if (!readTasksChunkInto(connection, owner, chunk, archivedOnly = false, resultsOut = results)) {
            return null
        }
    }
    for (chunk in archived.chunked(batchSize)) {
        if (!readTasksChunkInto(connection, owner, chunk, archivedOnly = true, resultsOut = results)) {
            return null
        }
    }
    return results
}

private fun readTasksChunkInto(
    connection: Connection,
    owner: ProjectionOwner,
    chunk: List<TasksAggregateKey>,
    archivedOnly: Boolean,
    resultsOut: MutableMap<TasksAggregateKey, DurableBucketCounts>,
): Boolean {
    val bucketCodes = Array(chunk.size) { chunk[it].bucket.sqlBucketCode() }
    val envIds = Array(chunk.size) { chunk[it].environmentId }
    val seenIndices = BooleanArray(chunk.size)
    var seenCount = 0

    fun consumeRows(rows: ResultSet): Boolean {
        while (rows.next()) {
            val ord = rows.getLong(1)
            if (rows.wasNull() || ord < 1L || ord > chunk.size.toLong()) return false
            val idx = (ord - 1L).toInt()
            if (seenIndices[idx]) return false
            seenIndices[idx] = true
            seenCount += 1

            val total = rows.getLong(2)
            if (rows.wasNull() || total < 0L) return false
            val awaitCount = rows.getLong(3)
            if (rows.wasNull() || awaitCount < 0L) return false
            val errorCount = rows.getLong(4)
            if (rows.wasNull() || errorCount < 0L) return false

            val key = chunk[idx]
            val counts = buildValidatedTasksBucketCountsOrNull(key.bucket, total, awaitCount, errorCount)
                ?: return false
            if (resultsOut.put(key, counts) != null) return false
        }
        return seenCount == chunk.size
    }

    return if (!archivedOnly) {
        val sessionTypes = Array(chunk.size) { chunk[it].lifecycleKind.toRootSessionTypeWireName() }
        connection.withSqlArray("text", bucketCodes) { bucketArray ->
            connection.withSqlArray("text", envIds) { envArray ->
                connection.withSqlArray("text", sessionTypes) { typeArray ->
                    connection.prepareStatement(SelectUnarchivedTasksAggregatesSql).use { stmt ->
                        stmt.setArray(1, bucketArray)
                        stmt.setArray(2, envArray)
                        stmt.setArray(3, typeArray)
                        stmt.setString(4, owner.tenantId.value)
                        stmt.setString(5, owner.ownerUserId.value)
                        stmt.executeQuery().use(::consumeRows)
                    }
                }
            }
        }
    } else {
        connection.withSqlArray("text", bucketCodes) { bucketArray ->
            connection.withSqlArray("text", envIds) { envArray ->
                connection.prepareStatement(SelectArchivedTasksAggregatesSql).use { stmt ->
                    stmt.setArray(1, bucketArray)
                    stmt.setArray(2, envArray)
                    stmt.setString(3, owner.tenantId.value)
                    stmt.setString(4, owner.ownerUserId.value)
                    stmt.executeQuery().use(::consumeRows)
                }
            }
        }
    }
}

private fun buildValidatedTasksBucketCountsOrNull(
    bucket: TaskSessionStatus,
    total: Long,
    awaitCount: Long,
    errorCount: Long,
): DurableBucketCounts? {
    if (total < 0L || awaitCount < 0L || errorCount < 0L || awaitCount > total - errorCount) {
        return null
    }
    val bucketConsistent = when (bucket) {
        TaskSessionStatus.AwaitingReply -> true
        TaskSessionStatus.Running -> awaitCount == total && errorCount == 0L
        TaskSessionStatus.Error -> awaitCount == 0L && errorCount == total
        TaskSessionStatus.Idle -> awaitCount == 0L && errorCount == 0L
    }
    if (!bucketConsistent) return null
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

private fun querySessionGroupAggregatesVerified(
    connection: Connection,
    owner: ProjectionOwner,
    keys: Set<SessionGroupAggregateKey>,
    batchSize: Int,
): Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>? {
    val unarchived = ArrayList<SessionGroupAggregateKey>()
    val archived = ArrayList<SessionGroupAggregateKey>()
    for (key in keys) {
        if (key.lifecycleKind == SessionLifecycleKind.Archived) {
            archived.add(key)
        } else {
            unarchived.add(key)
        }
    }
    val results = LinkedHashMap<SessionGroupAggregateKey, DurableSessionGroupAggregate>(keys.size)
    for (chunk in unarchived.chunked(batchSize)) {
        if (!readSessionGroupChunkInto(connection, owner, chunk, archivedOnly = false, resultsOut = results)) {
            return null
        }
    }
    for (chunk in archived.chunked(batchSize)) {
        if (!readSessionGroupChunkInto(connection, owner, chunk, archivedOnly = true, resultsOut = results)) {
            return null
        }
    }
    return results
}

private fun readSessionGroupChunkInto(
    connection: Connection,
    owner: ProjectionOwner,
    chunk: List<SessionGroupAggregateKey>,
    archivedOnly: Boolean,
    resultsOut: MutableMap<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
): Boolean {
    val envIds = Array(chunk.size) { chunk[it].cwd.environmentId }
    val cwdPaths = Array(chunk.size) { chunk[it].cwd.path }
    val seenIndices = BooleanArray(chunk.size)
    var seenCount = 0

    fun consumeRows(rows: ResultSet): Boolean {
        while (rows.next()) {
            val ord = rows.getLong(1)
            if (rows.wasNull() || ord < 1L || ord > chunk.size.toLong()) return false
            val idx = (ord - 1L).toInt()
            if (seenIndices[idx]) return false
            seenIndices[idx] = true
            seenCount += 1

            val total = rows.getLong(2)
            if (rows.wasNull() || total < 0L) return false
            val awaitCount = rows.getLong(3)
            if (rows.wasNull() || awaitCount < 0L) return false
            val errorCount = rows.getLong(4)
            if (rows.wasNull() || errorCount < 0L) return false
            val latestUpdatedAt = rows.readInstantOrNull(5)

            if (awaitCount > total - errorCount) return false
            if (total == 0L && latestUpdatedAt != null) return false
            val aggregate = if (total == 0L) {
                DurableSessionGroupAggregate.Zero
            } else {
                DurableSessionGroupAggregate(
                    total = total,
                    durableAwaitCount = awaitCount,
                    durableErrorCount = errorCount,
                    latestUpdatedAt = latestUpdatedAt,
                )
            }
            if (resultsOut.put(chunk[idx], aggregate) != null) return false
        }
        return seenCount == chunk.size
    }

    return if (!archivedOnly) {
        val sessionTypes = Array(chunk.size) { chunk[it].lifecycleKind.toRootSessionTypeWireName() }
        connection.withSqlArray("text", envIds) { envArray ->
            connection.withSqlArray("text", cwdPaths) { cwdArray ->
                connection.withSqlArray("text", sessionTypes) { typeArray ->
                    connection.prepareStatement(SelectUnarchivedSessionGroupAggregatesSql).use { stmt ->
                        stmt.setArray(1, envArray)
                        stmt.setArray(2, cwdArray)
                        stmt.setArray(3, typeArray)
                        stmt.setString(4, owner.tenantId.value)
                        stmt.setString(5, owner.ownerUserId.value)
                        stmt.setString(6, owner.tenantId.value)
                        stmt.setString(7, owner.ownerUserId.value)
                        stmt.executeQuery().use(::consumeRows)
                    }
                }
            }
        }
    } else {
        connection.withSqlArray("text", envIds) { envArray ->
            connection.withSqlArray("text", cwdPaths) { cwdArray ->
                connection.prepareStatement(SelectArchivedSessionGroupAggregatesSql).use { stmt ->
                    stmt.setArray(1, envArray)
                    stmt.setArray(2, cwdArray)
                    stmt.setString(3, owner.tenantId.value)
                    stmt.setString(4, owner.ownerUserId.value)
                    stmt.setString(5, owner.tenantId.value)
                    stmt.setString(6, owner.ownerUserId.value)
                    stmt.executeQuery().use(::consumeRows)
                }
            }
        }
    }
}

private fun queryEnvironmentSessionAggregatesVerified(
    connection: Connection,
    owner: ProjectionOwner,
    keys: Set<EnvironmentSessionAggregateKey>,
    batchSize: Int,
): Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>? {
    val unarchived = ArrayList<EnvironmentSessionAggregateKey>()
    val includingArchived = ArrayList<EnvironmentSessionAggregateKey>()
    for (key in keys) {
        if (key.filter.includeArchived) {
            includingArchived.add(key)
        } else {
            unarchived.add(key)
        }
    }
    val results = LinkedHashMap<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>(keys.size)
    for (chunk in unarchived.chunked(batchSize)) {
        if (!readEnvironmentSessionChunkInto(connection, owner, chunk, includeArchived = false, resultsOut = results)) {
            return null
        }
    }
    for (chunk in includingArchived.chunked(batchSize)) {
        if (!readEnvironmentSessionChunkInto(connection, owner, chunk, includeArchived = true, resultsOut = results)) {
            return null
        }
    }
    return results
}

private fun readEnvironmentSessionChunkInto(
    connection: Connection,
    owner: ProjectionOwner,
    chunk: List<EnvironmentSessionAggregateKey>,
    includeArchived: Boolean,
    resultsOut: MutableMap<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>,
): Boolean {
    val envIds = Array(chunk.size) { chunk[it].environmentId }
    val filterModes = Array(chunk.size) { chunk[it].filter.sqlFilterMode() }
    val seenIndices = BooleanArray(chunk.size)
    var seenCount = 0
    val sql = if (includeArchived) {
        SelectIncludingArchivedEnvironmentSessionAggregatesSql
    } else {
        SelectUnarchivedEnvironmentSessionAggregatesSql
    }

    return connection.withSqlArray("text", envIds) { envArray ->
        connection.withSqlArray("text", filterModes) { modeArray ->
            connection.prepareStatement(sql).use { stmt ->
                stmt.setArray(1, envArray)
                stmt.setArray(2, modeArray)
                stmt.setString(3, owner.tenantId.value)
                stmt.setString(4, owner.ownerUserId.value)
                stmt.setString(5, owner.tenantId.value)
                stmt.setString(6, owner.ownerUserId.value)
                stmt.executeQuery().use { rows ->
                    while (rows.next()) {
                        val ord = rows.getLong(1)
                        if (rows.wasNull() || ord < 1L || ord > chunk.size.toLong()) return@use false
                        val idx = (ord - 1L).toInt()
                        if (seenIndices[idx]) return@use false
                        seenIndices[idx] = true
                        seenCount += 1

                        val distinctCwdCount = rows.getLong(2)
                        if (rows.wasNull() || distinctCwdCount < 0L) return@use false
                        val awaitCount = rows.getLong(3)
                        if (rows.wasNull() || awaitCount < 0L) return@use false
                        val errorCount = rows.getLong(4)
                        if (rows.wasNull() || errorCount < 0L) return@use false
                        val latestUpdatedAt = rows.readInstantOrNull(5)

                        if (distinctCwdCount == 0L && (awaitCount != 0L || errorCount != 0L || latestUpdatedAt != null)) {
                            return@use false
                        }
                        val aggregate = if (distinctCwdCount == 0L) {
                            DurableEnvironmentSessionAggregate.Zero
                        } else {
                            DurableEnvironmentSessionAggregate(
                                distinctCwdCount = distinctCwdCount,
                                durableAwaitCount = awaitCount,
                                durableErrorCount = errorCount,
                                latestUpdatedAt = latestUpdatedAt,
                            )
                        }
                        if (resultsOut.put(chunk[idx], aggregate) != null) return@use false
                    }
                    seenCount == chunk.size
                }
            }
        }
    }
}

/**
 * Verifies the caller's connection is an active primary `REPEATABLE READ READ ONLY` transaction
 * and returns whether [owner] (`users` + `tenants`) is active (`deleting_at IS NULL`) in that
 * snapshot. Throws [IllegalStateException] on transaction-mode violations (matching
 * [PersonalProjectionReader]).
 */
private fun requirePrimaryRepeatableReadOnlyAndActiveOwner(
    connection: Connection,
    owner: ProjectionOwner,
): Boolean {
    check(!connection.isClosed) {
        "Root durable aggregate read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Root durable aggregate read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
    connection.prepareStatement(VerifyPrimaryRrRoAndActiveOwnerSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) {
                "Expected primary REPEATABLE READ READ ONLY and owner liveness verification row."
            }
            val isolation = rows.getString(1)
            val readOnly = rows.getString(2)
            val inRecovery = rows.getBoolean(3)
            val recoveryWasNull = rows.wasNull()
            val ownerActive = rows.getBoolean(4)
            val ownerActiveWasNull = rows.wasNull()
            check(isolation == "repeatable read" && readOnly == "on") {
                "Root durable aggregate read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Root durable aggregate read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }
            return !ownerActiveWasNull && ownerActive
        }
    }
}

private fun TaskSessionStatus.sqlBucketCode(): String = when (this) {
    TaskSessionStatus.AwaitingReply -> BucketAwaitingReply
    TaskSessionStatus.Running -> BucketRunning
    TaskSessionStatus.Error -> BucketError
    TaskSessionStatus.Idle -> BucketIdle
}

private fun SessionLifecycleKind.toRootSessionTypeWireName(): String = when (this) {
    SessionLifecycleKind.Active -> AgentSessionType.Active.wireName
    SessionLifecycleKind.Scheduled -> AgentSessionType.Scheduled.wireName
    SessionLifecycleKind.Archived -> AgentSessionType.Archived.wireName
}

private fun RootLifecycleFilter.sqlFilterMode(): String = when {
    !includeArchived && !includeScheduled -> FilterModeActiveOnly
    !includeArchived && includeScheduled -> FilterModeActiveAndScheduled
    includeArchived && !includeScheduled -> FilterModeActiveAndArchived
    else -> FilterModeAll
}

private inline fun <T> Connection.withSqlArray(
    typeName: String,
    elements: Array<out Any>,
    block: (SqlArray) -> T,
): T {
    val array = createArrayOf(typeName, elements)
    return try {
        block(array)
    } finally {
        runCatching { array.free() }
    }
}

private fun ResultSet.readInstantOrNull(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private const val BucketAwaitingReply: String = "awaiting_reply"
private const val BucketRunning: String = "running"
private const val BucketError: String = "error"
private const val BucketIdle: String = "idle"

private const val FilterModeActiveOnly: String = "active"
private const val FilterModeActiveAndScheduled: String = "active_scheduled"
private const val FilterModeActiveAndArchived: String = "active_archived"
private const val FilterModeAll: String = "all"

private val DurableAwaitPhaseSql: String = DurablePhase.AwaitPending.wireName
private val DurableFailurePhaseSql: String = DurablePhase.CompletedFailure.wireName
private val DurableCancelledPhaseSql: String = DurablePhase.CompletedCancelled.wireName
private val RootActiveTypeSql: String = AgentSessionType.Active.wireName
private val RootScheduledTypeSql: String = AgentSessionType.Scheduled.wireName
private val RootArchivedTypeSql: String = AgentSessionType.Archived.wireName

private const val VerifyPrimaryRrRoAndActiveOwnerSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        pg_catalog.pg_is_in_recovery(),
        EXISTS (
            SELECT 1
            FROM users AS u
            JOIN tenants AS t ON t.tenant_id = u.tenant_id
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
              AND t.deleting_at IS NULL
        )
"""

private val SelectUnarchivedTasksAggregatesSql: String = """
    WITH req(req_idx, bucket_code, env_id, session_type) AS (
        SELECT u.ord, u.bucket_code, u.env_id, u.session_type
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]))
            WITH ORDINALITY AS u(bucket_code, env_id, session_type, ord)
    )
    SELECT
        req.req_idx,
        COUNT(a.agent_id)::bigint AS total_count,
        COUNT(a.agent_id) FILTER (WHERE a.durable_phase = '$DurableAwaitPhaseSql')::bigint AS durable_await_count,
        COUNT(a.agent_id) FILTER (
            WHERE a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql')
        )::bigint AS durable_error_count
    FROM req
    LEFT JOIN agents AS a
      ON a.tenant_id = ?
     AND a.owner_user_id = ?
     AND a.parent_agent_id IS NULL
     AND a.archived_at IS NULL
     AND a.cwd_environment = req.env_id
     AND a.session_type = req.session_type
     AND (
         (req.bucket_code = '$BucketAwaitingReply' AND a.has_pending_ask IS TRUE)
         OR (req.bucket_code = '$BucketRunning' AND a.has_pending_ask IS FALSE AND a.durable_phase = '$DurableAwaitPhaseSql')
         OR (req.bucket_code = '$BucketError' AND a.has_pending_ask IS FALSE AND a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql'))
         OR (req.bucket_code = '$BucketIdle' AND a.has_pending_ask IS FALSE AND a.durable_phase NOT IN ('$DurableAwaitPhaseSql', '$DurableFailurePhaseSql', '$DurableCancelledPhaseSql'))
     )
    GROUP BY req.req_idx
    ORDER BY req.req_idx ASC
""".trimIndent()

private val SelectArchivedTasksAggregatesSql: String = """
    WITH req(req_idx, bucket_code, env_id) AS (
        SELECT u.ord, u.bucket_code, u.env_id
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]))
            WITH ORDINALITY AS u(bucket_code, env_id, ord)
    )
    SELECT
        req.req_idx,
        COUNT(a.agent_id)::bigint AS total_count,
        COUNT(a.agent_id) FILTER (WHERE a.durable_phase = '$DurableAwaitPhaseSql')::bigint AS durable_await_count,
        COUNT(a.agent_id) FILTER (
            WHERE a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql')
        )::bigint AS durable_error_count
    FROM req
    LEFT JOIN agents AS a
      ON a.tenant_id = ?
     AND a.owner_user_id = ?
     AND a.parent_agent_id IS NULL
     AND a.archived_at IS NOT NULL
     AND a.session_type = '$RootArchivedTypeSql'
     AND a.cwd_environment = req.env_id
     AND (
         (req.bucket_code = '$BucketAwaitingReply' AND a.has_pending_ask IS TRUE)
         OR (req.bucket_code = '$BucketRunning' AND a.has_pending_ask IS FALSE AND a.durable_phase = '$DurableAwaitPhaseSql')
         OR (req.bucket_code = '$BucketError' AND a.has_pending_ask IS FALSE AND a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql'))
         OR (req.bucket_code = '$BucketIdle' AND a.has_pending_ask IS FALSE AND a.durable_phase NOT IN ('$DurableAwaitPhaseSql', '$DurableFailurePhaseSql', '$DurableCancelledPhaseSql'))
     )
    GROUP BY req.req_idx
    ORDER BY req.req_idx ASC
""".trimIndent()

private val SelectUnarchivedSessionGroupAggregatesSql: String = """
    WITH req(req_idx, env_id, cwd_path, session_type) AS (
        SELECT u.ord, u.env_id, u.cwd_path, u.session_type
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]))
            WITH ORDINALITY AS u(env_id, cwd_path, session_type, ord)
    ),
    counts AS (
        SELECT
            req.req_idx,
            COUNT(a.agent_id)::bigint AS total_count,
            COUNT(a.agent_id) FILTER (WHERE a.durable_phase = '$DurableAwaitPhaseSql')::bigint AS durable_await_count,
            COUNT(a.agent_id) FILTER (
                WHERE a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql')
            )::bigint AS durable_error_count
        FROM req
        LEFT JOIN agents AS a
          ON a.tenant_id = ?
         AND a.owner_user_id = ?
         AND a.parent_agent_id IS NULL
         AND a.archived_at IS NULL
         AND a.cwd_environment = req.env_id
         AND a.cwd_path = req.cwd_path
         AND a.session_type = req.session_type
        GROUP BY req.req_idx
    )
    SELECT
        req.req_idx,
        counts.total_count,
        counts.durable_await_count,
        counts.durable_error_count,
        top_row.updated_at AS latest_updated_at
    FROM req
    JOIN counts ON counts.req_idx = req.req_idx
    LEFT JOIN LATERAL (
        SELECT a2.updated_at
        FROM agents AS a2
        WHERE a2.tenant_id = ?
          AND a2.owner_user_id = ?
          AND a2.parent_agent_id IS NULL
          AND a2.archived_at IS NULL
          AND a2.cwd_environment = req.env_id
          AND a2.cwd_path = req.cwd_path
          AND a2.session_type = req.session_type
        ORDER BY a2.updated_at DESC NULLS LAST, a2.agent_id DESC
        LIMIT 1
    ) AS top_row ON TRUE
    ORDER BY req.req_idx ASC
""".trimIndent()

private val SelectArchivedSessionGroupAggregatesSql: String = """
    WITH req(req_idx, env_id, cwd_path) AS (
        SELECT u.ord, u.env_id, u.cwd_path
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]))
            WITH ORDINALITY AS u(env_id, cwd_path, ord)
    ),
    counts AS (
        SELECT
            req.req_idx,
            COUNT(a.agent_id)::bigint AS total_count,
            COUNT(a.agent_id) FILTER (WHERE a.durable_phase = '$DurableAwaitPhaseSql')::bigint AS durable_await_count,
            COUNT(a.agent_id) FILTER (
                WHERE a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql')
            )::bigint AS durable_error_count
        FROM req
        LEFT JOIN agents AS a
          ON a.tenant_id = ?
         AND a.owner_user_id = ?
         AND a.parent_agent_id IS NULL
         AND a.archived_at IS NOT NULL
         AND a.session_type = '$RootArchivedTypeSql'
         AND a.cwd_environment = req.env_id
         AND a.cwd_path = req.cwd_path
        GROUP BY req.req_idx
    )
    SELECT
        req.req_idx,
        counts.total_count,
        counts.durable_await_count,
        counts.durable_error_count,
        top_row.updated_at AS latest_updated_at
    FROM req
    JOIN counts ON counts.req_idx = req.req_idx
    LEFT JOIN LATERAL (
        SELECT a2.updated_at
        FROM agents AS a2
        WHERE a2.tenant_id = ?
          AND a2.owner_user_id = ?
          AND a2.parent_agent_id IS NULL
          AND a2.archived_at IS NOT NULL
          AND a2.session_type = '$RootArchivedTypeSql'
          AND a2.cwd_environment = req.env_id
          AND a2.cwd_path = req.cwd_path
        ORDER BY a2.updated_at DESC NULLS LAST, a2.agent_id DESC
        LIMIT 1
    ) AS top_row ON TRUE
    ORDER BY req.req_idx ASC
""".trimIndent()

private val SelectUnarchivedEnvironmentSessionAggregatesSql: String = """
    WITH req(req_idx, env_id, filter_mode) AS (
        SELECT u.ord, u.env_id, u.filter_mode
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]))
            WITH ORDINALITY AS u(env_id, filter_mode, ord)
    ),
    counts AS (
        SELECT
            req.req_idx,
            COUNT(DISTINCT a.cwd_path)::bigint AS distinct_cwd_count,
            COUNT(a.agent_id) FILTER (WHERE a.durable_phase = '$DurableAwaitPhaseSql')::bigint AS durable_await_count,
            COUNT(a.agent_id) FILTER (
                WHERE a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql')
            )::bigint AS durable_error_count
        FROM req
        LEFT JOIN agents AS a
          ON a.tenant_id = ?
         AND a.owner_user_id = ?
         AND a.parent_agent_id IS NULL
         AND a.archived_at IS NULL
         AND a.cwd_environment = req.env_id
         AND (
             a.session_type = '$RootActiveTypeSql'
             OR (req.filter_mode = '$FilterModeActiveAndScheduled' AND a.session_type = '$RootScheduledTypeSql')
         )
        GROUP BY req.req_idx
    )
    SELECT
        req.req_idx,
        counts.distinct_cwd_count,
        counts.durable_await_count,
        counts.durable_error_count,
        top_row.updated_at AS latest_updated_at
    FROM req
    JOIN counts ON counts.req_idx = req.req_idx
    LEFT JOIN LATERAL (
        SELECT a2.updated_at
        FROM agents AS a2
        WHERE a2.tenant_id = ?
          AND a2.owner_user_id = ?
          AND a2.parent_agent_id IS NULL
          AND a2.archived_at IS NULL
          AND a2.cwd_environment = req.env_id
          AND (
              a2.session_type = '$RootActiveTypeSql'
              OR (req.filter_mode = '$FilterModeActiveAndScheduled' AND a2.session_type = '$RootScheduledTypeSql')
          )
        ORDER BY a2.updated_at DESC NULLS LAST, a2.agent_id DESC
        LIMIT 1
    ) AS top_row ON TRUE
    ORDER BY req.req_idx ASC
""".trimIndent()

private val SelectIncludingArchivedEnvironmentSessionAggregatesSql: String = """
    WITH req(req_idx, env_id, filter_mode) AS (
        SELECT u.ord, u.env_id, u.filter_mode
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]))
            WITH ORDINALITY AS u(env_id, filter_mode, ord)
    ),
    counts AS (
        SELECT
            req.req_idx,
            COUNT(DISTINCT a.cwd_path)::bigint AS distinct_cwd_count,
            COUNT(a.agent_id) FILTER (WHERE a.durable_phase = '$DurableAwaitPhaseSql')::bigint AS durable_await_count,
            COUNT(a.agent_id) FILTER (
                WHERE a.durable_phase IN ('$DurableFailurePhaseSql', '$DurableCancelledPhaseSql')
            )::bigint AS durable_error_count
        FROM req
        LEFT JOIN agents AS a
          ON a.tenant_id = ?
         AND a.owner_user_id = ?
         AND a.parent_agent_id IS NULL
         AND a.cwd_environment = req.env_id
         AND (
             a.session_type IN ('$RootActiveTypeSql', '$RootArchivedTypeSql')
             OR (req.filter_mode = '$FilterModeAll' AND a.session_type = '$RootScheduledTypeSql')
         )
        GROUP BY req.req_idx
    )
    SELECT
        req.req_idx,
        counts.distinct_cwd_count,
        counts.durable_await_count,
        counts.durable_error_count,
        top_row.updated_at AS latest_updated_at
    FROM req
    JOIN counts ON counts.req_idx = req.req_idx
    LEFT JOIN LATERAL (
        SELECT a2.updated_at
        FROM agents AS a2
        WHERE a2.tenant_id = ?
          AND a2.owner_user_id = ?
          AND a2.parent_agent_id IS NULL
          AND a2.cwd_environment = req.env_id
          AND (
              a2.session_type IN ('$RootActiveTypeSql', '$RootArchivedTypeSql')
              OR (req.filter_mode = '$FilterModeAll' AND a2.session_type = '$RootScheduledTypeSql')
          )
        ORDER BY a2.updated_at DESC NULLS LAST, a2.agent_id DESC
        LIMIT 1
    ) AS top_row ON TRUE
    ORDER BY req.req_idx ASC
""".trimIndent()
