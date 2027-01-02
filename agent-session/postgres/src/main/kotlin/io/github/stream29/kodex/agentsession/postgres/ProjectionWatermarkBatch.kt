package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionLaneBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.eventbus.postgres.CollateCComparator
import io.github.stream29.kodex.identity.TenantRole
import java.sql.Array as SqlArray
import java.sql.Connection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Default bounded owner count per set-based personal watermark SQL query (§2.6). */
public const val DefaultPersonalWatermarkBatchSize: Int = 128

/** Upper bound on owners per set-based personal watermark SQL query (§2.6). */
public const val MaxPersonalWatermarkBatchSize: Int = 256

/**
 * Bounded set-based primary `REPEATABLE READ READ ONLY` reader for personal 8-lane watermarks
 * (`H_agent`) across currently registered [ProjectionOwner]s on one API process (§2.6, U11).
 *
 * Invariants:
 * - Queries strictly the supplied [ProjectionOwner] set in bounded chunks (`<= MaxPersonalWatermarkBatchSize`);
 *   never opens per-owner transactions, never scans catalog/history, and never touches tenant resource lanes.
 * - Preserves exact [PersonalProjectionReader] / [ProjectionJournalReader] semantics: verifies primary
 *   `REPEATABLE READ READ ONLY`, checks active non-deleting user/tenant and valid `tenant_role`, and
 *   validates all 8 personal `projection_lane` rows (`0..7`, `scope_kind = 'personal'`, `0 <= retained_from <= tail`).
 * - Never advances any consumer watermark and never masks missing rows, corruption, or unavailable
 *   principals as equal watermarks.
 */
public object ProjectionWatermarkBatch {
    /**
     * Reads personal 8-lane watermark results for every distinct owner in [owners] on the caller's
     * active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readPersonalWatermarks(
        connection: Connection,
        owners: Collection<ProjectionOwner>,
        batchSize: Int = DefaultPersonalWatermarkBatchSize,
    ): Map<ProjectionOwner, PersonalWatermarkReadResult> {
        requireValidBatchSize(batchSize)
        requirePrimaryRepeatableReadOnly(connection)
        if (owners.isEmpty()) return emptyMap()
        val orderedOwners = prepareDistinctOrderedOwners(owners)
        val results = LinkedHashMap<ProjectionOwner, PersonalWatermarkReadResult>(orderedOwners.size)
        for (chunk in orderedOwners.chunked(batchSize)) {
            readPersonalWatermarkChunk(connection, chunk, results)
        }
        return results
    }

    /**
     * Reads personal 8-lane watermark results for every distinct owner in [owners], opening at most
     * one primary `REPEATABLE READ READ ONLY` transaction per bounded chunk of [batchSize] owners.
     */
    public suspend fun readPersonalWatermarks(
        database: PostgresDatabase,
        owners: Collection<ProjectionOwner>,
        batchSize: Int = DefaultPersonalWatermarkBatchSize,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): Map<ProjectionOwner, PersonalWatermarkReadResult> {
        requireValidBatchSize(batchSize)
        currentCoroutineContext().ensureActive()
        if (owners.isEmpty()) return emptyMap()
        val orderedOwners = prepareDistinctOrderedOwners(owners)
        val results = LinkedHashMap<ProjectionOwner, PersonalWatermarkReadResult>(orderedOwners.size)
        for (chunk in orderedOwners.chunked(batchSize)) {
            currentCoroutineContext().ensureActive()
            withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
                requirePrimaryRepeatableReadOnly(connection)
                readPersonalWatermarkChunk(connection, chunk, results)
            }
        }
        return results
    }
}

private data class OrderedOwnerScope(
    val owner: ProjectionOwner,
    val sqlScope: String,
)

private class OwnerBatchAccumulator {
    var principalUnavailable: Boolean = false
    var corrupted: Boolean = false
    var expectedLane: Int = 0
    val lanes: ArrayList<ProjectionLaneBounds> = ArrayList(AgentProjectionLane.COUNT)
}

private fun requireValidBatchSize(batchSize: Int) {
    require(batchSize in 1..MaxPersonalWatermarkBatchSize) {
        "batchSize must be in 1..$MaxPersonalWatermarkBatchSize, got $batchSize."
    }
}

private fun prepareDistinctOrderedOwners(owners: Collection<ProjectionOwner>): List<OrderedOwnerScope> {
    val unique = LinkedHashSet<ProjectionOwner>(owners.size)
    val ordered = ArrayList<OrderedOwnerScope>(owners.size)
    for (owner in owners) {
        if (!unique.add(owner)) continue
        val sqlScope = JournalKey.formatSqlScope(ProjectionScope.Personal(owner))
        ordered.add(OrderedOwnerScope(owner = owner, sqlScope = sqlScope))
    }
    ordered.sortWith { first, second -> CollateCComparator.compare(first.sqlScope, second.sqlScope) }
    return ordered
}

private fun readPersonalWatermarkChunk(
    connection: Connection,
    chunk: List<OrderedOwnerScope>,
    resultsOut: MutableMap<ProjectionOwner, PersonalWatermarkReadResult>,
) {
    val tenantIds = Array(chunk.size) { chunk[it].owner.tenantId.value }
    val userIds = Array(chunk.size) { chunk[it].owner.ownerUserId.value }
    val scopes = Array(chunk.size) { chunk[it].sqlScope }
    val scopeToOwner = HashMap<String, ProjectionOwner>(chunk.size)
    for (item in chunk) {
        scopeToOwner[item.sqlScope] = item.owner
    }

    val accumulators = HashMap<ProjectionOwner, OwnerBatchAccumulator>(chunk.size)
    connection.withSqlArray("text", tenantIds) { tenantArray ->
        connection.withSqlArray("text", userIds) { userArray ->
            connection.withSqlArray("text", scopes) { scopeArray ->
                connection.prepareStatement(SelectPersonalWatermarksBatchSql).use { stmt ->
                    stmt.setArray(1, tenantArray)
                    stmt.setArray(2, userArray)
                    stmt.setArray(3, scopeArray)
                    stmt.executeQuery().use { rows ->
                        while (rows.next()) {
                            val rawScope = rows.getString(1)
                                ?: throw IllegalStateException("Personal watermark batch query returned NULL scope.")
                            val owner = scopeToOwner[rawScope]
                                ?: throw IllegalStateException("Personal watermark batch query returned unrequested scope.")
                            val acc = accumulators.getOrPut(owner) { OwnerBatchAccumulator() }
                            val aoTenantId = rows.getString(2)
                            val aoUserId = rows.getString(3)
                            val rawRole = rows.getString(4)
                            if (aoTenantId != owner.tenantId.value || aoUserId != owner.ownerUserId.value) {
                                acc.corrupted = true
                                continue
                            }
                            if (rawRole == null || parseTenantRoleOrNull(rawRole) == null) {
                                acc.principalUnavailable = true
                                continue
                            }
                            if (acc.principalUnavailable || acc.corrupted) {
                                continue
                            }
                            val laneInt = rows.getInt(5)
                            if (rows.wasNull()) {
                                acc.corrupted = true
                                continue
                            }
                            val scopeKind = rows.getString(6)
                            val plTenantId = rows.getString(7)
                            val plOwnerUserId = rows.getString(8)
                            val tail = rows.getLong(9)
                            val tailNull = rows.wasNull()
                            val retainedFrom = rows.getLong(10)
                            val retainedNull = rows.wasNull()
                            if (laneInt != acc.expectedLane ||
                                acc.expectedLane >= AgentProjectionLane.COUNT ||
                                scopeKind != JournalKey.PERSONAL_SCOPE_KIND ||
                                plTenantId != owner.tenantId.value ||
                                plOwnerUserId != owner.ownerUserId.value ||
                                tailNull ||
                                retainedNull ||
                                retainedFrom < 0L ||
                                tail < retainedFrom
                            ) {
                                acc.corrupted = true
                                continue
                            }
                            acc.lanes.add(ProjectionLaneBounds(retainedFrom = retainedFrom, tail = tail))
                            acc.expectedLane += 1
                        }
                    }
                }
            }
        }
    }

    for (item in chunk) {
        val owner = item.owner
        val acc = accumulators[owner]
        resultsOut[owner] = when {
            acc == null || acc.principalUnavailable ->
                PersonalWatermarkReadResult.PrincipalUnavailable(owner)
            acc.corrupted || acc.expectedLane != AgentProjectionLane.COUNT ->
                PersonalWatermarkReadResult.ResyncRequired(
                    scope = ProjectionScope.Personal(owner),
                    reason = ProjectionResyncReason.JournalCorruption,
                )
            else -> PersonalWatermarkReadResult.Ready(
                owner = owner,
                bounds = AgentWatermarkBounds.fromLanes(acc.lanes),
            )
        }
    }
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

private fun parseTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private const val SelectPersonalWatermarksBatchSql: String = """
    WITH req(tenant_id, user_id, scope) AS (
        SELECT r.tenant_id, r.user_id, r.scope COLLATE "C"
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::text[])) AS r(tenant_id, user_id, scope)
    ),
    active_owners AS (
        SELECT req.tenant_id, req.user_id, req.scope, u.tenant_role
        FROM req
        JOIN users u
          ON u.tenant_id = req.tenant_id
         AND u.user_id = req.user_id
        JOIN tenants t
          ON t.tenant_id = u.tenant_id
        WHERE u.deleting_at IS NULL
          AND t.deleting_at IS NULL
    )
    SELECT
        ao.scope,
        ao.tenant_id,
        ao.user_id,
        ao.tenant_role,
        pl.lane,
        pl.scope_kind,
        pl.tenant_id,
        pl.owner_user_id,
        pl.tail,
        pl.retained_from
    FROM active_owners ao
    LEFT JOIN projection_lane pl
      ON pl.scope = ao.scope
    ORDER BY ao.scope COLLATE "C" ASC, pl.lane ASC NULLS FIRST
"""
