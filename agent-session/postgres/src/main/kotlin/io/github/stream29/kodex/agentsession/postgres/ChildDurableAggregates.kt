package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAffectedScopes
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import java.sql.Connection

/** Maximum bounded parent IDs per set-based PostgreSQL `ANY(?)` aggregate query (§5.2, M4). */
public const val ChildDurableAggregateQueryBatchSize: Int = 128

/**
 * Hard upper bound on affected direct parents resolved per single folded batch before returning
 * [PersonalDurableAggregateReadResult.ResyncRequired] with [ProjectionResyncReason.DeltaBudgetExceeded]
 * without truncation (§4.2, §5.2).
 */
public const val ChildDurableAggregateMaxParentsPerBatch: Int = 256

/**
 * Authoritative durable direct-child replacement for one affected parent [AgentId] captured inside
 * a primary `REPEATABLE READ READ ONLY` snapshot (§5.2, M4).
 *
 * Strictly separates an existing parent with zero direct children ([Present] carrying
 * [DurableSubagentParentAggregate.Zero]) from a deleted or absent parent ([ParentRemoved]) so
 * callers never confuse clearing children with parent deletion.
 */
public sealed interface ChildDurableParentReplacement {
    /** Parent row still exists for the personal owner; [aggregate] holds exact direct-child counts. */
    public data class Present(
        public val aggregate: DurableSubagentParentAggregate,
    ) : ChildDurableParentReplacement

    /** Parent row does not exist for this personal `(tenantId, ownerUserId)` in the RR snapshot. */
    public data object ParentRemoved : ChildDurableParentReplacement
}

/**
 * Authoritative absolute durable direct-child aggregate replacements for every requested parent in
 * [FoldedAffectedScopes.subagentParentIds] (§5.2).
 *
 * Every requested `parentAgentId` appears in [byParentAgentId] as either
 * [ChildDurableParentReplacement.Present] (including zero-child parents) or
 * [ChildDurableParentReplacement.ParentRemoved] — never silently omitted.
 */
public data class ChildDurableAggregateReplacements(
    public val byParentAgentId: Map<AgentId, ChildDurableParentReplacement> = emptyMap(),
) {
    public val isEmpty: Boolean
        get() = byParentAgentId.isEmpty()

    /** Existing parents with authoritative `(childCount, durableAwaitCount)` replacements (including `Zero`). */
    public val presentAggregates: Map<AgentId, DurableSubagentParentAggregate>
        get() = buildMap {
            for ((parentId, replacement) in byParentAgentId) {
                if (replacement is ChildDurableParentReplacement.Present) {
                    put(parentId, replacement.aggregate)
                }
            }
        }

    /** Affected parent IDs confirmed absent/deleted for this owner in the RR snapshot. */
    public val removedParentIds: Set<AgentId>
        get() = buildSet {
            for ((parentId, replacement) in byParentAgentId) {
                if (replacement is ChildDurableParentReplacement.ParentRemoved) {
                    add(parentId)
                }
            }
        }

    public companion object {
        public val Empty: ChildDurableAggregateReplacements = ChildDurableAggregateReplacements()
    }
}

/**
 * Same-connection primary `REPEATABLE READ READ ONLY` reader for personal direct-parent Subagents
 * durable aggregates (`childCount`, `durableAwaitCount`) (§5.2, M4).
 *
 * Invariants:
 * - Consumes only the caller's existing primary RR RO [Connection], personal [ProjectionOwner]
 *   (`tenant_id + owner_user_id`), and pre-fold [FoldedAffectedScopes.subagentParentIds].
 * - Counts strictly direct children (`parent_agent_id = ANY(?)`) with `durable_phase = 'await_pending'`
 *   strictly independent of `has_pending_ask`, hitting M4 indexes `idx_agents_parent` and
 *   `idx_agents_subagent_await`.
 * - Never scans full owner entities, never queries row-by-row, never reads Redis running state,
 *   never emits manager cross-owner aggregates or G106 pages, never opens/commits/rolls back
 *   transactions, and never mutates or locks rows.
 * - Fails closed with [PersonalDurableAggregateReadResult.ResyncRequired] on budget overflow
 *   (without truncation), inactive/deleting owner, orphan/cross-owner child mismatch, or
 *   denormalized `agents.child_count` drift.
 */
public object ChildDurableAggregates {
    /**
     * Reads authoritative direct-parent `(childCount, durableAwaitCount)` absolute replacements for
     * every affected parent in [affectedScopes.subagentParentIds] on the caller's active primary
     * `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readAffectedChildAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        affectedScopes: FoldedAffectedScopes,
        maxAffectedParents: Int = ChildDurableAggregateMaxParentsPerBatch,
        batchSize: Int = ChildDurableAggregateQueryBatchSize,
    ): PersonalDurableAggregateReadResult<ChildDurableAggregateReplacements> =
        readChildAggregatesForParents(
            connection = connection,
            owner = owner,
            parentAgentIds = affectedScopes.subagentParentIds,
            maxAffectedParents = maxAffectedParents,
            batchSize = batchSize,
        )

    /**
     * Reads authoritative direct-parent `(childCount, durableAwaitCount)` absolute replacements for
     * the exact bounded [parentAgentIds] set on the caller's active primary
     * `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readChildAggregatesForParents(
        connection: Connection,
        owner: ProjectionOwner,
        parentAgentIds: Set<AgentId>,
        maxAffectedParents: Int = ChildDurableAggregateMaxParentsPerBatch,
        batchSize: Int = ChildDurableAggregateQueryBatchSize,
    ): PersonalDurableAggregateReadResult<ChildDurableAggregateReplacements> {
        require(maxAffectedParents > 0) {
            "maxAffectedParents must be positive, got $maxAffectedParents."
        }
        require(batchSize in 1..ChildDurableAggregateQueryBatchSize) {
            "batchSize must be in 1..$ChildDurableAggregateQueryBatchSize, got $batchSize."
        }
        if (!requirePrimaryRepeatableReadOnlyAndActiveOwner(connection, owner)) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        if (parentAgentIds.isEmpty()) {
            return PersonalDurableAggregateReadResult.Ready(ChildDurableAggregateReplacements.Empty)
        }
        if (parentAgentIds.size > maxAffectedParents) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.DeltaBudgetExceeded)
        }

        val replacements = LinkedHashMap<AgentId, ChildDurableParentReplacement>(parentAgentIds.size)
        val sortedParents = parentAgentIds.sortedBy { it.value }
        for (chunk in sortedParents.chunked(batchSize)) {
            val chunkSet = chunk.toHashSet()
            val seenInChunk = HashSet<AgentId>(chunk.size)
            val idArray = connection.createArrayOf("integer", chunk.map { it.value }.toTypedArray())
            try {
                connection.prepareStatement(SelectDirectParentChildAggregatesSql).use { stmt ->
                    stmt.setString(1, owner.tenantId.value)
                    stmt.setString(2, owner.ownerUserId.value)
                    stmt.setArray(3, idArray)
                    stmt.setString(4, owner.tenantId.value)
                    stmt.setString(5, owner.ownerUserId.value)
                    stmt.setArray(6, idArray)
                    stmt.setString(7, owner.tenantId.value)
                    stmt.setString(8, owner.ownerUserId.value)
                    stmt.setArray(9, idArray)
                    stmt.executeQuery().use { rows ->
                        while (rows.next()) {
                            val rawParentId = rows.getInt(1)
                            if (rows.wasNull() || rawParentId < 0) {
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            val parentId = AgentId(rawParentId)
                            if (parentId !in chunkSet || !seenInChunk.add(parentId)) {
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            val parentExists = rows.getBoolean(2)
                            if (rows.wasNull()) {
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            val storedChildCountRaw = rows.getLong(3)
                            val storedChildCountNull = rows.wasNull()
                            val actualChildCount = rows.getLong(4)
                            if (rows.wasNull() || actualChildCount < 0L) {
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            val actualAwaitCount = rows.getLong(5)
                            if (rows.wasNull() || actualAwaitCount < 0L) {
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            if (!parentExists) {
                                // Direct children exist in the owner scope without a matching owner parent row.
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            if (storedChildCountNull ||
                                storedChildCountRaw < 0L ||
                                storedChildCountRaw != actualChildCount ||
                                actualAwaitCount > actualChildCount
                            ) {
                                return PersonalDurableAggregateReadResult.ResyncRequired(
                                    ProjectionResyncReason.JournalCorruption,
                                )
                            }
                            val aggregate = if (actualChildCount == 0L) {
                                DurableSubagentParentAggregate.Zero
                            } else {
                                DurableSubagentParentAggregate(
                                    childCount = actualChildCount,
                                    durableAwaitCount = actualAwaitCount,
                                )
                            }
                            replacements[parentId] = ChildDurableParentReplacement.Present(aggregate)
                        }
                    }
                }
            } finally {
                runCatching { idArray.free() }
            }
            for (parentId in chunk) {
                if (parentId !in seenInChunk) {
                    replacements[parentId] = ChildDurableParentReplacement.ParentRemoved
                }
            }
        }
        if (replacements.size != parentAgentIds.size || replacements.keys != parentAgentIds) {
            return PersonalDurableAggregateReadResult.ResyncRequired(ProjectionResyncReason.JournalCorruption)
        }
        return PersonalDurableAggregateReadResult.Ready(
            ChildDurableAggregateReplacements(byParentAgentId = replacements),
        )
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
        "Child durable aggregate read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Child durable aggregate read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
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
                "Child durable aggregate read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Child durable aggregate read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }
            return !ownerActiveWasNull && ownerActive
        }
    }
}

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
              AND u.tenant_role IN ('owner', 'admin', 'member')
              AND u.deleting_at IS NULL
              AND t.deleting_at IS NULL
        )
"""

private val SelectDirectParentChildAggregatesSql: String = """
    WITH requested_parents AS (
        SELECT
            p.agent_id,
            p.child_count AS stored_child_count
        FROM agents AS p
        WHERE p.tenant_id = ?
          AND p.owner_user_id = ?
          AND p.agent_id = ANY(?)
    ),
    direct_child_counts AS (
        SELECT
            c.parent_agent_id AS parent_agent_id,
            COUNT(*)::bigint AS actual_child_count
        FROM agents AS c
        WHERE c.tenant_id = ?
          AND c.owner_user_id = ?
          AND c.parent_agent_id IS NOT NULL
          AND c.parent_agent_id = ANY(?)
        GROUP BY c.parent_agent_id
    ),
    direct_await_counts AS (
        SELECT
            c.parent_agent_id AS parent_agent_id,
            COUNT(*)::bigint AS actual_await_count
        FROM agents AS c
        WHERE c.tenant_id = ?
          AND c.owner_user_id = ?
          AND c.parent_agent_id IS NOT NULL
          AND c.durable_phase = '${DurablePhase.AwaitPending.wireName}'
          AND c.parent_agent_id = ANY(?)
        GROUP BY c.parent_agent_id
    )
    SELECT
        COALESCE(rp.agent_id, dc.parent_agent_id, da.parent_agent_id) AS parent_agent_id,
        (rp.agent_id IS NOT NULL) AS parent_exists,
        rp.stored_child_count,
        COALESCE(dc.actual_child_count, 0)::bigint AS actual_child_count,
        COALESCE(da.actual_await_count, 0)::bigint AS actual_await_count
    FROM requested_parents AS rp
    FULL OUTER JOIN direct_child_counts AS dc
      ON dc.parent_agent_id = rp.agent_id
    FULL OUTER JOIN direct_await_counts AS da
      ON da.parent_agent_id = COALESCE(rp.agent_id, dc.parent_agent_id)
    ORDER BY parent_agent_id ASC
""".trimIndent()
