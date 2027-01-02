package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChangeSet
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.boundChangeSetForPersistence
import io.github.stream29.kodex.app.sessioncatalog.contract.personalLaneOrNull
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import java.sql.Array as SqlArray
import java.sql.Connection

private const val MaxRetainedBatchesPerLane: Long =
    ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE.toLong()

private const val TenantResourceLane: Int = 0

private val AdvanceProjectionLanesSql: String = """
    WITH req(scope, lane) AS MATERIALIZED (
        SELECT u.scope COLLATE "C", u.lane
        FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::smallint[])) AS u(scope, lane)
    ),
    locked AS MATERIALIZED (
        SELECT
            pl.scope,
            pl.lane,
            pl.tail AS previous_tail,
            pl.retained_from AS previous_retained_from
        FROM projection_lane pl
        JOIN req
          ON pl.scope = req.scope
         AND pl.lane = req.lane
        ORDER BY pl.scope COLLATE "C" ASC, pl.lane ASC
        FOR NO KEY UPDATE OF pl
    ),
    gate AS (
        SELECT
            (SELECT pg_catalog.count(*) FROM locked) = (SELECT pg_catalog.count(*) FROM req)
            AND NOT EXISTS (
                SELECT 1
                FROM locked l
                WHERE l.previous_tail < 0
                   OR l.previous_retained_from < 0
                   OR l.previous_retained_from > l.previous_tail
                   OR l.previous_tail >= 9223372036854775807
            ) AS all_ok
    ),
    updated AS (
        UPDATE projection_lane pl
        SET tail = locked.previous_tail + 1,
            retained_from = GREATEST(
                locked.previous_retained_from,
                (locked.previous_tail + 1) - ?::bigint
            )
        FROM locked, gate
        WHERE gate.all_ok
          AND pl.scope = locked.scope
          AND pl.lane = locked.lane
          AND locked.previous_tail < 9223372036854775807
        RETURNING pl.scope, pl.lane, pl.tail, pl.retained_from
    )
    SELECT
        locked.scope,
        locked.lane,
        locked.previous_tail,
        locked.previous_retained_from,
        updated.tail AS new_tail,
        updated.retained_from AS new_retained_from
    FROM locked
    LEFT JOIN updated
      ON updated.scope = locked.scope
     AND updated.lane = locked.lane
    ORDER BY locked.scope COLLATE "C" ASC, locked.lane ASC
""".trimIndent()

private val InsertProjectionChangesSql: String = """
    INSERT INTO projection_change (scope, lane, position, change_set)
    SELECT u.scope COLLATE "C", u.lane, u.position, u.change_set
    FROM ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::smallint[]), pg_catalog.unnest(?::bigint[]), pg_catalog.unnest(?::text[]))
        AS u(scope, lane, position, change_set)
""".trimIndent()

private val TrimProjectionChangesSql: String = """
    DELETE FROM projection_change pc
    USING ROWS FROM (pg_catalog.unnest(?::text[]), pg_catalog.unnest(?::smallint[]), pg_catalog.unnest(?::bigint[]))
        AS trim_req(scope, lane, retained_from)
    WHERE pc.scope = (trim_req.scope COLLATE "C")
      AND pc.lane = trim_req.lane
      AND pc.position <= trim_req.retained_from
""".trimIndent()

private data class LaneCoord(
    val sqlScope: String,
    val lane: Int,
)

private data class PreparedProjectionLaneBatch(
    val coord: LaneCoord,
    val encodedChangeSet: String,
)

private data class LockedLaneAdvanceRow(
    val coord: LaneCoord,
    val previousTail: Long,
    val previousRetainedFrom: Long,
    val newTail: Long?,
    val newRetainedFrom: Long?,
)

private data class VerifiedLaneAdvance(
    val coord: LaneCoord,
    val previousRetainedFrom: Long,
    val newTail: Long,
    val newRetainedFrom: Long,
    val encodedChangeSet: String,
)

private val PreparedBatchComparator: Comparator<PreparedProjectionLaneBatch> = Comparator { a, b ->
    val scopeCmp = compareUtf8Bytes(a.coord.sqlScope, b.coord.sqlScope)
    if (scopeCmp != 0) scopeCmp else a.coord.lane.compareTo(b.coord.lane)
}

/**
 * Flushes at most one bounded `projection_change` batch per actually affected `(scope, lane)` at the
 * end of the caller's active PostgreSQL transaction (R5 §2.1–2.3, §2.6).
 *
 * Contract and lock order:
 * - Runs exclusively on the caller's already-open read-write transaction (`connection`); never opens,
 *   commits, rolls back, saves, closes, or retains `connection`, and never reaches back for upstream
 *   business locks (`users`, `tenants`, `agents`, `schedules`, `pending_events`, `pg_wakeup_outbox`,
 *   or `scheduled_jobs`).
 * - Locks and advances all target `projection_lane` rows in one batched deterministic
 *   `(scope COLLATE "C" ASC, lane ASC)` pass via `UPDATE projection_lane ... RETURNING` only (never
 *   `INSERT`/`UPSERT` backfilling missing lanes). Missing or corrupted lanes fail the transaction;
 *   exhausted lanes (`tail == Long.MAX_VALUE`) fail with [DynamicEventErrorCode.GenerationExhausted]
 *   without wrapping around.
 * - Inserts exactly one `projection_change` row per affected lane at its newly allocated `tail`,
 *   encoded exclusively through [JournalCodec] and capped to [ProjectionJournalLimits.MAX_CHANGE_SET_BYTES]
 *   via [boundChangeSetForPersistence] (preserving whole-batch resync markers rather than truncating).
 * - Under the same held `projection_lane` locks, trims any excess continuous prefix
 *   `position <= newRetainedFrom` to retain at most [ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE]
 *   (128) batches per lane while advancing `retained_from` atomically with the deleted prefix.
 */
internal fun appendProjectionBatch(
    connection: Connection,
    batches: Map<JournalKey, ProjectionChangeSet>,
) {
    if (batches.isEmpty()) return
    check(!connection.isClosed) {
        "appendProjectionBatch requires an open PostgreSQL Connection."
    }
    check(!connection.autoCommit) {
        "appendProjectionBatch requires an active caller transaction (autoCommit must be false)."
    }
    check(!connection.isReadOnly) {
        "appendProjectionBatch requires a read-write PostgreSQL transaction."
    }

    val prepared = prepareOrderedBatches(batches)
    val advanced = lockAndAdvanceProjectionLanes(connection, prepared)
    insertProjectionChanges(connection, advanced)
    trimExcessContinuousPrefix(connection, advanced)
}

private fun prepareOrderedBatches(
    batches: Map<JournalKey, ProjectionChangeSet>,
): List<PreparedProjectionLaneBatch> {
    val prepared = ArrayList<PreparedProjectionLaneBatch>(batches.size)
    for ((key, changeSet) in batches) {
        validateKeyAndChangeSet(key, changeSet)
        val sqlScope = key.sqlScope
        require(sqlScope.isNotBlank() && '\u0000' !in sqlScope) {
            "Invalid projection lane sqlScope for $key."
        }
        val encoded = encodeBoundedChangeSet(key, sqlScope, changeSet)
        prepared.add(
            PreparedProjectionLaneBatch(
                coord = LaneCoord(sqlScope = sqlScope, lane = key.lane),
                encodedChangeSet = encoded,
            ),
        )
    }
    prepared.sortWith(PreparedBatchComparator)
    for (index in 1 until prepared.size) {
        val previous = prepared[index - 1].coord
        val current = prepared[index].coord
        require(previous != current) {
            "Duplicate projection lane coordinate (${current.sqlScope}, ${current.lane}) in one transaction batch."
        }
    }
    return prepared
}

private fun validateKeyAndChangeSet(
    key: JournalKey,
    changeSet: ProjectionChangeSet,
) {
    require(changeSet.scope == key.scope) {
        "ProjectionChangeSet scope (${changeSet.scope}) must match JournalKey scope (${key.scope})."
    }
    when (key.scope) {
        is ProjectionScope.Personal -> {
            require(key.lane in 0 until ProjectionJournalLimits.PERSONAL_LANE_COUNT) {
                "Personal projection lane must be in 0 until ${ProjectionJournalLimits.PERSONAL_LANE_COUNT} (got ${key.lane})."
            }
            for (change in changeSet.changes) {
                val changeLane = change.personalLaneOrNull()
                if (changeLane != null) {
                    require(changeLane.index == key.lane) {
                        "Personal change lane (${changeLane.index}) must match JournalKey lane (${key.lane})."
                    }
                }
            }
        }
        is ProjectionScope.TenantResource -> {
            require(key.lane == TenantResourceLane) {
                "TenantResource projection lane must be $TenantResourceLane (got ${key.lane})."
            }
        }
    }
}

private fun encodeBoundedChangeSet(
    key: JournalKey,
    sqlScope: String,
    changeSet: ProjectionChangeSet,
): String {
    val initialEncoded = JournalCodec.encode(key, changeSet)
    val initialBytes = initialEncoded.encodeToByteArray().size
    val bounded = boundChangeSetForPersistence(
        changeSet = changeSet,
        encodedByteSize = initialBytes,
        maxBytes = ProjectionJournalLimits.MAX_CHANGE_SET_BYTES,
    )
    val encoded = if (bounded === changeSet) {
        initialEncoded
    } else {
        JournalCodec.encode(key, bounded)
    }
    val finalBytes = encoded.encodeToByteArray().size
    require(finalBytes in 1..ProjectionJournalLimits.MAX_CHANGE_SET_BYTES) {
        "Encoded projection_change.change_set for ($sqlScope, ${key.lane}) must be " +
            "1..${ProjectionJournalLimits.MAX_CHANGE_SET_BYTES} UTF-8 bytes (got $finalBytes)."
    }
    require('\u0000' !in encoded) {
        "Encoded projection_change.change_set for ($sqlScope, ${key.lane}) must not contain NUL bytes."
    }
    return encoded
}

private fun lockAndAdvanceProjectionLanes(
    connection: Connection,
    prepared: List<PreparedProjectionLaneBatch>,
): List<VerifiedLaneAdvance> {
    val scopes = Array(prepared.size) { prepared[it].coord.sqlScope }
    val lanes = Array(prepared.size) { prepared[it].coord.lane.toShort() }

    val returnedRows = connection.withSqlArray("text", scopes) { scopeArray ->
        connection.withSqlArray("int2", lanes) { laneArray ->
            connection.prepareStatement(AdvanceProjectionLanesSql).use { stmt ->
                stmt.setArray(1, scopeArray)
                stmt.setArray(2, laneArray)
                stmt.setLong(3, MaxRetainedBatchesPerLane)
                stmt.executeQuery().use { rs ->
                    val rows = ArrayList<LockedLaneAdvanceRow>(prepared.size)
                    while (rs.next()) {
                        val scope = checkNotNull(rs.getString(1)) {
                            "projection_lane.scope unexpectedly returned NULL."
                        }
                        val lane = rs.getShort(2).toInt()
                        check(!rs.wasNull()) {
                            "projection_lane.lane unexpectedly returned NULL for scope=$scope."
                        }
                        val previousTail = rs.getLong(3)
                        check(!rs.wasNull()) {
                            "projection_lane.tail unexpectedly returned NULL for ($scope, $lane)."
                        }
                        val previousRetainedFrom = rs.getLong(4)
                        check(!rs.wasNull()) {
                            "projection_lane.retained_from unexpectedly returned NULL for ($scope, $lane)."
                        }
                        val rawNewTail = rs.getLong(5)
                        val newTail = if (rs.wasNull()) null else rawNewTail
                        val rawNewRetained = rs.getLong(6)
                        val newRetainedFrom = if (rs.wasNull()) null else rawNewRetained
                        rows.add(
                            LockedLaneAdvanceRow(
                                coord = LaneCoord(sqlScope = scope, lane = lane),
                                previousTail = previousTail,
                                previousRetainedFrom = previousRetainedFrom,
                                newTail = newTail,
                                newRetainedFrom = newRetainedFrom,
                            ),
                        )
                    }
                    rows
                }
            }
        }
    }

    val returnedByCoord = LinkedHashMap<LaneCoord, LockedLaneAdvanceRow>(returnedRows.size)
    for (row in returnedRows) {
        val duplicate = returnedByCoord.put(row.coord, row)
        check(duplicate == null) {
            "Duplicate projection_lane row returned for (${row.coord.sqlScope}, ${row.coord.lane})."
        }
    }

    val missingCoords = prepared.mapNotNull { entry ->
        entry.coord.takeIf { it !in returnedByCoord }
    }
    if (missingCoords.isNotEmpty()) {
        val summary = missingCoords.joinToString { "(${it.sqlScope}, ${it.lane})" }
        throw IllegalStateException(
            "Missing projection_lane row(s) for $summary; refusing to insert missing lanes.",
        )
    }
    check(returnedByCoord.size == prepared.size) {
        "Unexpected extra projection_lane rows returned: expected ${prepared.size}, got ${returnedByCoord.size}."
    }

    val verified = ArrayList<VerifiedLaneAdvance>(prepared.size)
    for (entry in prepared) {
        val row = checkNotNull(returnedByCoord[entry.coord]) {
            "Missing projection_lane row for (${entry.coord.sqlScope}, ${entry.coord.lane})."
        }
        if (row.previousTail < 0L ||
            row.previousRetainedFrom < 0L ||
            row.previousRetainedFrom > row.previousTail
        ) {
            throw IllegalStateException(
                "Corrupted projection_lane bounds for (${row.coord.sqlScope}, ${row.coord.lane}): " +
                    "retained_from=${row.previousRetainedFrom}, tail=${row.previousTail}.",
            )
        }
    }
    for (entry in prepared) {
        val row = checkNotNull(returnedByCoord[entry.coord]) {
            "Missing projection_lane row for (${entry.coord.sqlScope}, ${entry.coord.lane})."
        }
        if (row.previousTail == Long.MAX_VALUE) {
            throw DynamicEventException(
                DynamicEventErrorCode.GenerationExhausted,
                "Projection lane (${row.coord.sqlScope}, ${row.coord.lane}) tail sequence is exhausted.",
            )
        }
    }
    for (entry in prepared) {
        val row = checkNotNull(returnedByCoord[entry.coord]) {
            "Missing projection_lane row for (${entry.coord.sqlScope}, ${entry.coord.lane})."
        }
        val expectedTail = row.previousTail + 1L
        val retentionFloor = if (expectedTail > MaxRetainedBatchesPerLane) {
            expectedTail - MaxRetainedBatchesPerLane
        } else {
            0L
        }
        val expectedRetainedFrom = maxOf(row.previousRetainedFrom, retentionFloor)
        val actualTail = checkNotNull(row.newTail) {
            "projection_lane (${row.coord.sqlScope}, ${row.coord.lane}) did not return an updated tail."
        }
        val actualRetainedFrom = checkNotNull(row.newRetainedFrom) {
            "projection_lane (${row.coord.sqlScope}, ${row.coord.lane}) did not return an updated retained_from."
        }
        check(actualTail == expectedTail && actualRetainedFrom == expectedRetainedFrom && actualTail > actualRetainedFrom) {
            "Failed to advance projection_lane (${row.coord.sqlScope}, ${row.coord.lane}): " +
                "expected (tail=$expectedTail, retained_from=$expectedRetainedFrom), " +
                "got (tail=$actualTail, retained_from=$actualRetainedFrom)."
        }
        verified.add(
            VerifiedLaneAdvance(
                coord = entry.coord,
                previousRetainedFrom = row.previousRetainedFrom,
                newTail = actualTail,
                newRetainedFrom = actualRetainedFrom,
                encodedChangeSet = entry.encodedChangeSet,
            ),
        )
    }
    return verified
}

private fun insertProjectionChanges(
    connection: Connection,
    advanced: List<VerifiedLaneAdvance>,
) {
    val scopes = Array(advanced.size) { advanced[it].coord.sqlScope }
    val lanes = Array(advanced.size) { advanced[it].coord.lane.toShort() }
    val positions = Array(advanced.size) { advanced[it].newTail }
    val changeSets = Array(advanced.size) { advanced[it].encodedChangeSet }

    val inserted = connection.withSqlArray("text", scopes) { scopeArray ->
        connection.withSqlArray("int2", lanes) { laneArray ->
            connection.withSqlArray("int8", positions) { positionArray ->
                connection.withSqlArray("text", changeSets) { changeSetArray ->
                    connection.prepareStatement(InsertProjectionChangesSql).use { stmt ->
                        stmt.setArray(1, scopeArray)
                        stmt.setArray(2, laneArray)
                        stmt.setArray(3, positionArray)
                        stmt.setArray(4, changeSetArray)
                        stmt.executeUpdate()
                    }
                }
            }
        }
    }
    check(inserted == advanced.size) {
        "Expected to insert ${advanced.size} projection_change row(s), inserted $inserted."
    }
}

private fun trimExcessContinuousPrefix(
    connection: Connection,
    advanced: List<VerifiedLaneAdvance>,
) {
    val lanesToTrim = advanced.filter { it.newRetainedFrom > it.previousRetainedFrom }
    if (lanesToTrim.isEmpty()) return

    val scopes = Array(lanesToTrim.size) { lanesToTrim[it].coord.sqlScope }
    val lanes = Array(lanesToTrim.size) { lanesToTrim[it].coord.lane.toShort() }
    val retainedBounds = Array(lanesToTrim.size) { lanesToTrim[it].newRetainedFrom }

    connection.withSqlArray("text", scopes) { scopeArray ->
        connection.withSqlArray("int2", lanes) { laneArray ->
            connection.withSqlArray("int8", retainedBounds) { boundArray ->
                connection.prepareStatement(TrimProjectionChangesSql).use { stmt ->
                    stmt.setArray(1, scopeArray)
                    stmt.setArray(2, laneArray)
                    stmt.setArray(3, boundArray)
                    stmt.executeUpdate()
                }
            }
        }
    }
}

private fun compareUtf8Bytes(a: String, b: String): Int {
    if (a == b) return 0
    val bytesA = a.encodeToByteArray()
    val bytesB = b.encodeToByteArray()
    val limit = minOf(bytesA.size, bytesB.size)
    for (i in 0 until limit) {
        val cmp = (bytesA[i].toInt() and 0xFF).compareTo(bytesB[i].toInt() and 0xFF)
        if (cmp != 0) return cmp
    }
    return bytesA.size.compareTo(bytesB.size)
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
        array.free()
    }
}
