package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableScheduleRootAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAffectedScopes
import io.github.stream29.kodex.app.sessioncatalog.contract.InitialDurableVersion
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.eventbus.postgres.CollateCComparator
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import java.sql.Array as SqlArray
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant

/** Maximum bounded key count per set-based SQL query when reading schedule durable aggregates (§5.2). */
public const val ScheduleDurableAggregateBatchSize: Int = 128

/** Default bounded maximum affected schedule roots per single RR read before failing closed to Resync (§4.2, §5.2). */
public const val DefaultMaxScheduleAggregateRoots: Int = 256

/** Default bounded maximum affected schedule environments per single RR read before failing closed to Resync (§4.2, §5.2). */
public const val DefaultMaxScheduleAggregateEnvironments: Int = 256

/**
 * Necessary durable root state captured alongside [DurableScheduleRootAggregate] inside one
 * primary `REPEATABLE READ READ ONLY` snapshot (§5.2).
 *
 * Preserves independent [awaitingEvent] (`durablePhase == DurablePhase.AwaitPending`) and
 * [hasError] (`CompletedFailure` / `CompletedCancelled`) without masking them under higher-priority
 * buckets such as `AwaitingReply`. Never includes Redis live state.
 */
public data class ScheduleRootDurableState(
    public val rootAgentId: AgentId,
    public val environmentId: String,
    public val lifecycleKind: SessionLifecycleKind,
    public val durableVersion: Long,
    public val durablePhase: DurablePhase,
    public val hasPendingAsk: Boolean,
    public val updatedAt: Instant? = null,
) {
    init {
        require(environmentId.isNotBlank()) {
            "ScheduleRootDurableState.environmentId must not be blank."
        }
        require(durableVersion >= InitialDurableVersion) {
            "ScheduleRootDurableState.durableVersion must be >= $InitialDurableVersion (got $durableVersion)."
        }
    }

    /** Independent durable wait indicator (`durablePhase == DurablePhase.AwaitPending`). */
    public val awaitingEvent: Boolean
        get() = durablePhase.awaitingEvent

    /** Independent durable error indicator (`CompletedFailure` or `CompletedCancelled`). */
    public val hasError: Boolean
        get() = durablePhase.hasError

    /** Durable four-bucket classification `b_D(i)` without Redis live input (§5.1). */
    public val durableTaskBucket: TaskSessionStatus
        get() = TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = false,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )

    /** True iff this root currently participates in Schedules (`SessionLifecycleKind.Scheduled`). */
    public val isScheduledRoot: Boolean
        get() = lifecycleKind == SessionLifecycleKind.Scheduled
}

/**
 * Authoritative durable absolute replacement for one affected schedule root (§5.2).
 *
 * Reuses U02 [DurableScheduleRootAggregate] (`scheduleCount == 0L` when cleared or deleted) while
 * keeping necessary durable root state when the root still exists.
 */
public sealed interface ScheduleRootAggregateReplacement {
    public val rootAgentId: AgentId
    public val aggregate: DurableScheduleRootAggregate
    public val rootState: ScheduleRootDurableState?

    public val scheduleCount: Long
        get() = aggregate.scheduleCount

    /** Active scheduled root (`SessionLifecycleKind.Scheduled`) with `scheduleCount >= 1L`. */
    public data class Scheduled(
        public override val aggregate: DurableScheduleRootAggregate,
        public override val rootState: ScheduleRootDurableState,
    ) : ScheduleRootAggregateReplacement {
        init {
            require(aggregate.rootAgentId == rootState.rootAgentId) {
                "Schedule root aggregate id (${aggregate.rootAgentId}) must match rootState (${rootState.rootAgentId})."
            }
            require(aggregate.scheduleCount > 0L) {
                "ScheduleRootAggregateReplacement.Scheduled requires scheduleCount > 0 (got ${aggregate.scheduleCount})."
            }
            require(rootState.isScheduledRoot) {
                "ScheduleRootAggregateReplacement.Scheduled requires SessionLifecycleKind.Scheduled (got ${rootState.lifecycleKind})."
            }
        }

        public override val rootAgentId: AgentId
            get() = aggregate.rootAgentId
    }

    /** Existing root for this owner whose schedule count transitioned to zero (`scheduleCount == 0L`). */
    public data class Cleared(
        public override val rootAgentId: AgentId,
        public override val rootState: ScheduleRootDurableState,
    ) : ScheduleRootAggregateReplacement {
        init {
            require(rootState.rootAgentId == rootAgentId) {
                "Cleared schedule root id ($rootAgentId) must match rootState (${rootState.rootAgentId})."
            }
            require(!rootState.isScheduledRoot) {
                "ScheduleRootAggregateReplacement.Cleared cannot carry SessionLifecycleKind.Scheduled."
            }
        }

        public override val aggregate: DurableScheduleRootAggregate =
            DurableScheduleRootAggregate(rootAgentId = rootAgentId, scheduleCount = 0L)
    }

    /** Root no longer exists for this owner (deleted tree/root); absolute zero count (`scheduleCount == 0L`). */
    public data class Absent(
        public override val rootAgentId: AgentId,
    ) : ScheduleRootAggregateReplacement {
        public override val aggregate: DurableScheduleRootAggregate =
            DurableScheduleRootAggregate(rootAgentId = rootAgentId, scheduleCount = 0L)

        public override val rootState: ScheduleRootDurableState?
            get() = null
    }
}

/**
 * Complete strongly-typed durable absolute replacements for all affected schedule roots and
 * schedule environment parents computed inside one primary `REPEATABLE READ READ ONLY` snapshot (§5.2).
 *
 * - [roots] contains an explicit absolute replacement for every requested `scheduleRootId`
 *   (including zero-count [ScheduleRootAggregateReplacement.Cleared] and [ScheduleRootAggregateReplacement.Absent]).
 * - [environments] contains an explicit [DurableScheduleEnvironmentAggregate] for every requested
 *   `scheduleEnvironmentId` plus every present affected root's current `environmentId` (including
 *   [DurableScheduleEnvironmentAggregate.Zero] when emptied), strictly deduplicated by scheduled root.
 */
public data class ScheduleDurableAggregateReplacements(
    public val roots: Map<AgentId, ScheduleRootAggregateReplacement> = emptyMap(),
    public val environments: Map<String, DurableScheduleEnvironmentAggregate> = emptyMap(),
) {
    init {
        for ((rootId, replacement) in roots) {
            require(replacement.rootAgentId == rootId) {
                "Schedule root replacement map key ($rootId) must match replacement.rootAgentId (${replacement.rootAgentId})."
            }
        }
        for (environmentId in environments.keys) {
            require(environmentId.isNotBlank()) {
                "Schedule environment replacement key must not be blank."
            }
        }
    }

    public val isEmpty: Boolean
        get() = roots.isEmpty() && environments.isEmpty()

    public companion object {
        public val Empty: ScheduleDurableAggregateReplacements = ScheduleDurableAggregateReplacements()
    }
}

/**
 * Result of reading affected schedule root and environment durable aggregates on one caller-owned
 * primary `REPEATABLE READ READ ONLY` connection (§2.6 step 5, §5.2, U13).
 */
public sealed interface ScheduleDurableAggregateReadResult {
    public data class Ready(
        public val owner: ProjectionOwner,
        public val replacements: ScheduleDurableAggregateReplacements,
    ) : ScheduleDurableAggregateReadResult

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : ScheduleDurableAggregateReadResult

    /**
     * Bounded key budget exceeded without truncation, invalid scope key, or structural DB
     * inconsistency (`Root.Scheduled` vs `schedules` mismatch); caller must fail closed to Resync.
     */
    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
    ) : ScheduleDurableAggregateReadResult
}

/**
 * Primary `REPEATABLE READ READ ONLY` same-connection durable aggregate reader for Schedules
 * (`scheduleRootIds` and `scheduleEnvironmentIds`, §2.6 step 5, §5.2, U13).
 *
 * Invariants:
 * - Executes strictly on the caller's active primary `REPEATABLE READ READ ONLY` JDBC [Connection]
 *   without opening transactions, taking row locks, writing, querying Redis, or reading legacy
 *   catalog/nine-value columns.
 * - Consumes complete pre-fold affected keys (`FoldedAffectedScopes.scheduleRootIds` and
 *   `FoldedAffectedScopes.scheduleEnvironmentIds`), never comparing only folded endpoints.
 * - Uses bounded set-based SQL queries (`<= batchSize`) with zero per-row SQL and zero full-owner
 *   or archived-session scans.
 * - Deduplicates schedule environment counts strictly by distinct scheduled root so multiple
 *   schedules on one root contribute at most once to `distinctRootCount`, `durableAwaitCount`,
 *   and `durableErrorCount`, while preserving independent wait and error indicators regardless of
 *   `has_pending_ask`.
 * - Fails closed with [ScheduleDurableAggregateReadResult.ResyncRequired] on budget overflow or
 *   structural inconsistency (`Root.Scheduled` vs `schedules` mismatch, subagent schedules, invalid
 *   `durable_phase`, or missing/unexpected rows) without truncating or silently dropping keys.
 */
public object ScheduleDurableAggregates {
    /**
     * Reads authoritative schedule root and environment durable replacements for [affectedScopes]
     * on the caller's active primary `REPEATABLE READ READ ONLY` [connection] for [owner].
     */
    public fun readAffected(
        connection: Connection,
        owner: ProjectionOwner,
        affectedScopes: FoldedAffectedScopes,
        maxRoots: Int = DefaultMaxScheduleAggregateRoots,
        maxEnvironments: Int = DefaultMaxScheduleAggregateEnvironments,
        batchSize: Int = ScheduleDurableAggregateBatchSize,
    ): ScheduleDurableAggregateReadResult = readForKeysInternal(
        connection = connection,
        owner = owner,
        expectedRole = null,
        scheduleRootIds = affectedScopes.scheduleRootIds,
        scheduleEnvironmentIds = affectedScopes.scheduleEnvironmentIds,
        maxRoots = maxRoots,
        maxEnvironments = maxEnvironments,
        batchSize = batchSize,
    )

    /**
     * Verifies authenticated [caller] (active user + active tenant + matching role) and reads
     * authoritative schedule root and environment durable replacements for [affectedScopes] on the
     * caller's active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readAffected(
        connection: Connection,
        caller: UserContext,
        affectedScopes: FoldedAffectedScopes,
        maxRoots: Int = DefaultMaxScheduleAggregateRoots,
        maxEnvironments: Int = DefaultMaxScheduleAggregateEnvironments,
        batchSize: Int = ScheduleDurableAggregateBatchSize,
    ): ScheduleDurableAggregateReadResult = readForKeysInternal(
        connection = connection,
        owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId),
        expectedRole = caller.role,
        scheduleRootIds = affectedScopes.scheduleRootIds,
        scheduleEnvironmentIds = affectedScopes.scheduleEnvironmentIds,
        maxRoots = maxRoots,
        maxEnvironments = maxEnvironments,
        batchSize = batchSize,
    )

    /**
     * Reads authoritative schedule root and environment durable replacements for explicit key sets
     * [scheduleRootIds] and [scheduleEnvironmentIds] on the caller's active primary RR RO [connection].
     */
    public fun readForKeys(
        connection: Connection,
        owner: ProjectionOwner,
        scheduleRootIds: Set<AgentId>,
        scheduleEnvironmentIds: Set<String>,
        maxRoots: Int = DefaultMaxScheduleAggregateRoots,
        maxEnvironments: Int = DefaultMaxScheduleAggregateEnvironments,
        batchSize: Int = ScheduleDurableAggregateBatchSize,
    ): ScheduleDurableAggregateReadResult = readForKeysInternal(
        connection = connection,
        owner = owner,
        expectedRole = null,
        scheduleRootIds = scheduleRootIds,
        scheduleEnvironmentIds = scheduleEnvironmentIds,
        maxRoots = maxRoots,
        maxEnvironments = maxEnvironments,
        batchSize = batchSize,
    )

    /**
     * Verifies authenticated [caller] and reads authoritative schedule root and environment durable
     * replacements for explicit key sets [scheduleRootIds] and [scheduleEnvironmentIds] on the
     * caller's active primary RR RO [connection].
     */
    public fun readForKeys(
        connection: Connection,
        caller: UserContext,
        scheduleRootIds: Set<AgentId>,
        scheduleEnvironmentIds: Set<String>,
        maxRoots: Int = DefaultMaxScheduleAggregateRoots,
        maxEnvironments: Int = DefaultMaxScheduleAggregateEnvironments,
        batchSize: Int = ScheduleDurableAggregateBatchSize,
    ): ScheduleDurableAggregateReadResult = readForKeysInternal(
        connection = connection,
        owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId),
        expectedRole = caller.role,
        scheduleRootIds = scheduleRootIds,
        scheduleEnvironmentIds = scheduleEnvironmentIds,
        maxRoots = maxRoots,
        maxEnvironments = maxEnvironments,
        batchSize = batchSize,
    )
}

private fun readForKeysInternal(
    connection: Connection,
    owner: ProjectionOwner,
    expectedRole: TenantRole?,
    scheduleRootIds: Set<AgentId>,
    scheduleEnvironmentIds: Set<String>,
    maxRoots: Int,
    maxEnvironments: Int,
    batchSize: Int,
): ScheduleDurableAggregateReadResult {
    require(maxRoots >= 1) { "maxRoots must be >= 1, got $maxRoots." }
    require(maxEnvironments >= 1) { "maxEnvironments must be >= 1, got $maxEnvironments." }
    require(batchSize in 1..ScheduleDurableAggregateBatchSize) {
        "batchSize must be in 1..$ScheduleDurableAggregateBatchSize, got $batchSize."
    }

    if (!verifyPrimaryRepeatableReadOnlyPersonalPrincipal(connection, owner, expectedRole)) {
        return ScheduleDurableAggregateReadResult.PrincipalUnavailable(owner)
    }

    val personalScope = ProjectionScope.Personal(owner)
    if (scheduleRootIds.isEmpty() && scheduleEnvironmentIds.isEmpty()) {
        return ScheduleDurableAggregateReadResult.Ready(
            owner = owner,
            replacements = ScheduleDurableAggregateReplacements.Empty,
        )
    }
    if (scheduleRootIds.size > maxRoots || scheduleEnvironmentIds.size > maxEnvironments) {
        return ScheduleDurableAggregateReadResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.DeltaBudgetExceeded,
        )
    }
    if (scheduleEnvironmentIds.any { it.isBlank() }) {
        return ScheduleDurableAggregateReadResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )
    }

    val rootReplacements = if (scheduleRootIds.isEmpty()) {
        emptyMap()
    } else {
        readScheduleRootsOrNull(
            connection = connection,
            owner = owner,
            rootIds = scheduleRootIds,
            batchSize = batchSize,
        ) ?: return ScheduleDurableAggregateReadResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )
    }

    val allEnvironmentIds = LinkedHashSet<String>(scheduleEnvironmentIds.size + rootReplacements.size)
    allEnvironmentIds.addAll(scheduleEnvironmentIds)
    for (replacement in rootReplacements.values) {
        val envId = replacement.rootState?.environmentId ?: continue
        allEnvironmentIds.add(envId)
    }
    if (allEnvironmentIds.size > maxEnvironments) {
        return ScheduleDurableAggregateReadResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.DeltaBudgetExceeded,
        )
    }

    val environmentReplacements = if (allEnvironmentIds.isEmpty()) {
        emptyMap()
    } else {
        readScheduleEnvironmentsOrNull(
            connection = connection,
            owner = owner,
            environmentIds = allEnvironmentIds,
            batchSize = batchSize,
        ) ?: return ScheduleDurableAggregateReadResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )
    }

    return ScheduleDurableAggregateReadResult.Ready(
        owner = owner,
        replacements = ScheduleDurableAggregateReplacements(
            roots = rootReplacements,
            environments = environmentReplacements,
        ),
    )
}

private fun readScheduleRootsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    rootIds: Set<AgentId>,
    batchSize: Int,
): Map<AgentId, ScheduleRootAggregateReplacement>? {
    val sortedIds = rootIds.sortedBy { it.value }
    val results = LinkedHashMap<AgentId, ScheduleRootAggregateReplacement>(sortedIds.size)
    for (chunk in sortedIds.chunked(batchSize)) {
        val expectedChunkIds = LinkedHashSet<AgentId>(chunk.size)
        for (id in chunk) {
            expectedChunkIds.add(id)
        }
        val idElements = Array(chunk.size) { chunk[it].value }
        var seenInChunk = 0
        connection.withSqlArray("integer", idElements) { idArray ->
            connection.prepareStatement(SelectScheduleRootAggregatesSql).use { stmt ->
                stmt.setArray(1, idArray)
                stmt.setString(2, owner.tenantId.value)
                stmt.setString(3, owner.ownerUserId.value)
                stmt.executeQuery().use { rows ->
                    while (rows.next()) {
                        val replacement = decodeScheduleRootReplacementOrNull(rows, owner, expectedChunkIds)
                            ?: return null
                        if (results.put(replacement.rootAgentId, replacement) != null) {
                            return null
                        }
                        seenInChunk += 1
                    }
                }
            }
        }
        if (seenInChunk != chunk.size) {
            return null
        }
    }
    if (results.size != sortedIds.size) {
        return null
    }
    return results
}

private fun decodeScheduleRootReplacementOrNull(
    rows: ResultSet,
    owner: ProjectionOwner,
    expectedChunkIds: Set<AgentId>,
): ScheduleRootAggregateReplacement? {
    val reqRootRaw = rows.getInt(1)
    if (rows.wasNull() || reqRootRaw < 0) return null
    val reqRootId = AgentId(reqRootRaw)
    if (reqRootId !in expectedChunkIds) return null

    val scheduleCount = rows.getLong(13)
    if (rows.wasNull() || scheduleCount < 0L) return null

    val agentIdRaw = rows.getInt(2)
    if (rows.wasNull()) {
        if (scheduleCount != 0L) return null
        return ScheduleRootAggregateReplacement.Absent(rootAgentId = reqRootId)
    }
    if (agentIdRaw != reqRootRaw) return null

    val tenantId = rows.getString(3)
    val ownerUserId = rows.getString(4)
    if (tenantId != owner.tenantId.value || ownerUserId != owner.ownerUserId.value) {
        return null
    }

    rows.getInt(5)
    if (!rows.wasNull()) {
        // Non-null parent_agent_id means a subagent row appeared as a schedule root: structural corruption.
        return null
    }

    val rowRootIdRaw = rows.getInt(6)
    if (rows.wasNull() || rowRootIdRaw != reqRootRaw) {
        return null
    }

    val rawSessionType = rows.getString(7) ?: return null
    val lifecycleKind = parseRootLifecycleKindOrNull(rawSessionType) ?: return null

    val environmentId = rows.getString(8)?.takeIf { it.isNotBlank() } ?: return null
    val durableVersion = rows.getLong(9)
    if (rows.wasNull() || durableVersion < InitialDurableVersion) return null

    val rawDurablePhase = rows.getString(10) ?: return null
    val durablePhase = try {
        DurablePhase.fromWireName(rawDurablePhase)
    } catch (_: IllegalArgumentException) {
        return null
    }

    val hasPendingAsk = rows.getBoolean(11)
    if (rows.wasNull()) return null
    val updatedAt = rows.readInstantOrNull(12)

    val rootState = ScheduleRootDurableState(
        rootAgentId = reqRootId,
        environmentId = environmentId,
        lifecycleKind = lifecycleKind,
        durableVersion = durableVersion,
        durablePhase = durablePhase,
        hasPendingAsk = hasPendingAsk,
        updatedAt = updatedAt,
    )

    return when {
        lifecycleKind == SessionLifecycleKind.Scheduled && scheduleCount > 0L ->
            ScheduleRootAggregateReplacement.Scheduled(
                aggregate = DurableScheduleRootAggregate(
                    rootAgentId = reqRootId,
                    scheduleCount = scheduleCount,
                ),
                rootState = rootState,
            )
        lifecycleKind != SessionLifecycleKind.Scheduled && scheduleCount == 0L ->
            ScheduleRootAggregateReplacement.Cleared(
                rootAgentId = reqRootId,
                rootState = rootState,
            )
        else ->
            // Structural DB mismatch between `session_type = 'Root.Scheduled'` and `schedules` row count.
            null
    }
}

private fun readScheduleEnvironmentsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    environmentIds: Set<String>,
    batchSize: Int,
): Map<String, DurableScheduleEnvironmentAggregate>? {
    val sortedEnvs = environmentIds.sortedWith(CollateCComparator)
    val results = LinkedHashMap<String, DurableScheduleEnvironmentAggregate>(sortedEnvs.size)
    for (chunk in sortedEnvs.chunked(batchSize)) {
        val expectedChunkEnvs = LinkedHashSet<String>(chunk.size)
        for (envId in chunk) {
            expectedChunkEnvs.add(envId)
        }
        val chunkResults = HashMap<String, DurableScheduleEnvironmentAggregate>(chunk.size)
        val envElements = Array(chunk.size) { chunk[it] }
        connection.withSqlArray("text", envElements) { envArray ->
            connection.prepareStatement(SelectScheduleEnvironmentAggregatesSql).use { stmt ->
                stmt.setString(1, owner.tenantId.value)
                stmt.setString(2, owner.ownerUserId.value)
                stmt.setArray(3, envArray)
                stmt.executeQuery().use { rows ->
                    while (rows.next()) {
                        val envId = rows.getString(1) ?: return null
                        if (envId !in expectedChunkEnvs) return null
                        val distinctRootCount = rows.getLong(2)
                        if (rows.wasNull() || distinctRootCount < 0L) return null
                        val durableAwaitCount = rows.getLong(3)
                        if (rows.wasNull() || durableAwaitCount < 0L) return null
                        val durableErrorCount = rows.getLong(4)
                        if (rows.wasNull() || durableErrorCount < 0L) return null
                        val corruptedCount = rows.getLong(5)
                        if (rows.wasNull() || corruptedCount != 0L) return null
                        if (durableAwaitCount > distinctRootCount - durableErrorCount) return null
                        val aggregate = DurableScheduleEnvironmentAggregate(
                            distinctRootCount = distinctRootCount,
                            durableAwaitCount = durableAwaitCount,
                            durableErrorCount = durableErrorCount,
                        )
                        if (chunkResults.put(envId, aggregate) != null) {
                            return null
                        }
                    }
                }
            }
        }
        for (envId in chunk) {
            results[envId] = chunkResults[envId] ?: DurableScheduleEnvironmentAggregate.Zero
        }
    }
    return results
}

private fun verifyPrimaryRepeatableReadOnlyPersonalPrincipal(
    connection: Connection,
    owner: ProjectionOwner,
    expectedRole: TenantRole?,
): Boolean {
    check(!connection.isClosed) {
        "Schedule durable aggregate read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Schedule durable aggregate read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
    connection.prepareStatement(VerifyPrimaryPersonalPrincipalSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary REPEATABLE READ READ ONLY principal verification row." }
            val isolation = rows.getString(1)
            val readOnly = rows.getString(2)
            val inRecovery = rows.getBoolean(3)
            val recoveryWasNull = rows.wasNull()
            check(isolation == "repeatable read" && readOnly == "on") {
                "Schedule durable aggregate read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Schedule durable aggregate read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }
            val roleRaw = rows.getString(4) ?: return false
            val actualRole = parseTenantRoleOrNull(roleRaw) ?: return false
            return expectedRole == null || actualRole == expectedRole
        }
    }
}

private fun parseRootLifecycleKindOrNull(rawSessionType: String): SessionLifecycleKind? = when (rawSessionType) {
    "Root.Active" -> SessionLifecycleKind.Active
    "Root.Scheduled" -> SessionLifecycleKind.Scheduled
    "Root.Archived" -> SessionLifecycleKind.Archived
    else -> null
}

private fun parseTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private fun ResultSet.readInstantOrNull(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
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

private const val VerifyPrimaryPersonalPrincipalSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        pg_catalog.pg_is_in_recovery(),
        (
            SELECT u.tenant_role
            FROM users u
            JOIN tenants t ON t.tenant_id = u.tenant_id
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
              AND t.deleting_at IS NULL
        )
"""

private const val SelectScheduleRootAggregatesSql: String = """
    WITH req(root_agent_id) AS (
        SELECT r.root_agent_id
        FROM pg_catalog.unnest(?::integer[]) AS r(root_agent_id)
    ),
    sched_counts AS (
        SELECT
            s.root_agent_id,
            COUNT(*)::bigint AS schedule_count
        FROM req
        JOIN schedules s
          ON s.root_agent_id = req.root_agent_id
        GROUP BY s.root_agent_id
    )
    SELECT
        req.root_agent_id,
        a.agent_id,
        a.tenant_id,
        a.owner_user_id,
        a.parent_agent_id,
        a.root_agent_id,
        a.session_type,
        a.cwd_environment,
        a.durable_version,
        a.durable_phase,
        a.has_pending_ask,
        a.updated_at,
        COALESCE(sc.schedule_count, 0)::bigint AS schedule_count
    FROM req
    LEFT JOIN agents a
      ON a.agent_id = req.root_agent_id
     AND a.tenant_id = ?
     AND a.owner_user_id = ?
    LEFT JOIN sched_counts sc
      ON sc.root_agent_id = a.agent_id
    ORDER BY req.root_agent_id ASC
"""

private const val SelectScheduleEnvironmentAggregatesSql: String = """
    WITH params(tenant_id, owner_user_id) AS (
        VALUES (?::text, ?::text)
    ),
    req(environment_id) AS (
        SELECT r.environment_id
        FROM pg_catalog.unnest(?::text[]) AS r(environment_id)
    ),
    candidate_roots AS (
        SELECT a.agent_id
        FROM params p
        CROSS JOIN req
        JOIN agents a
          ON a.tenant_id = p.tenant_id
         AND a.owner_user_id = p.owner_user_id
         AND a.cwd_environment = req.environment_id
        WHERE a.parent_agent_id IS NULL
          AND a.archived_at IS NULL
          AND a.session_type = 'Root.Scheduled'
        UNION
        SELECT DISTINCT s.root_agent_id AS agent_id
        FROM schedules s
        JOIN agents a
          ON a.agent_id = s.root_agent_id
        JOIN params p
          ON a.tenant_id = p.tenant_id
         AND a.owner_user_id = p.owner_user_id
        JOIN req
          ON a.cwd_environment = req.environment_id
    ),
    env_roots AS (
        SELECT
            a.cwd_environment AS environment_id,
            a.agent_id,
            a.parent_agent_id,
            a.session_type,
            a.durable_phase,
            EXISTS (
                SELECT 1
                FROM schedules s
                WHERE s.root_agent_id = a.agent_id
            ) AS has_schedules
        FROM params p
        CROSS JOIN candidate_roots cr
        JOIN agents a
          ON a.agent_id = cr.agent_id
         AND a.tenant_id = p.tenant_id
         AND a.owner_user_id = p.owner_user_id
    )
    SELECT
        er.environment_id,
        COUNT(*) FILTER (
            WHERE er.parent_agent_id IS NULL
              AND er.session_type = 'Root.Scheduled'
              AND er.has_schedules
        )::bigint AS distinct_root_count,
        COUNT(*) FILTER (
            WHERE er.parent_agent_id IS NULL
              AND er.session_type = 'Root.Scheduled'
              AND er.has_schedules
              AND er.durable_phase = 'await_pending'
        )::bigint AS durable_await_count,
        COUNT(*) FILTER (
            WHERE er.parent_agent_id IS NULL
              AND er.session_type = 'Root.Scheduled'
              AND er.has_schedules
              AND er.durable_phase IN ('completed_failure', 'completed_cancelled')
        )::bigint AS durable_error_count,
        COUNT(*) FILTER (
            WHERE er.parent_agent_id IS NOT NULL
               OR (er.session_type = 'Root.Scheduled') <> er.has_schedules
               OR er.durable_phase NOT IN (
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
        )::bigint AS corrupted_row_count
    FROM env_roots er
    GROUP BY er.environment_id
"""
