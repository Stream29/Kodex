package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.dynamicEventDeliveryCommandId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.eventbus.postgres.LockedAgentMetadata
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.PreparedStatement

private val PgUnquotedIdentifierPattern = Regex("^[a-z_][a-z0-9_]{0,62}$")
private val ExecutionBoundaryNonMainTrackWireTypes: Array<String> =
    CommitType.NonMainTrackCommitTypes.map { it.wireName }.toTypedArray()

/**
 * Physical PostgreSQL binding for the private per-agent K table (§7, §8). Carries NO guessed
 * table/column defaults; first-edge DDL freezes the identifiers and binds this schema at root.
 */
public data class PostgresAcpCursorSchema(
    public val tableName: String,
    public val agentIdColumn: String,
    public val clientConfigIdColumn: String,
    public val cwdEnvironmentColumn: String,
    public val cwdPathColumn: String,
    public val externalSessionIdColumn: String,
    public val throughCommitIndexColumn: String,
    public val throughPartIndexColumn: String,
) {
    init {
        val columns = listOf(
            agentIdColumn, clientConfigIdColumn, cwdEnvironmentColumn, cwdPathColumn,
            externalSessionIdColumn, throughCommitIndexColumn, throughPartIndexColumn,
        )
        for (identifier in listOf(tableName) + columns) {
            require(PgUnquotedIdentifierPattern.matches(identifier)) {
                "Invalid PostgreSQL identifier in PostgresAcpCursorSchema: '$identifier'."
            }
        }
        require(columns.toSet().size == columns.size) { "PostgresAcpCursorSchema columns must be distinct." }
    }

    internal fun exactMatchClause(): String =
        "$agentIdColumn = ? AND $clientConfigIdColumn = ? AND $cwdEnvironmentColumn = ? AND $cwdPathColumn = ? " +
            "AND $externalSessionIdColumn = ? AND $throughCommitIndexColumn = ? AND $throughPartIndexColumn = ?"

    internal fun cursorColumns(): String =
        "$clientConfigIdColumn, $cwdEnvironmentColumn, $cwdPathColumn, " +
            "$externalSessionIdColumn, $throughCommitIndexColumn, $throughPartIndexColumn"
}

internal fun requireBoundAcpCursorSchema(schema: PostgresAcpCursorSchema?): PostgresAcpCursorSchema =
    schema ?: throw IllegalStateException(
        "Private ACP session cursor schema is not bound yet; wire PostgresAcpCursorSchema after first-edge DDL freezes the K table.",
    )

private fun PreparedStatement.bindCursorFields(start: Int, cursor: AcpSessionCursor) {
    setString(start, cursor.clientConfigId)
    setString(start + 1, cursor.cwd.environmentId)
    setString(start + 2, cursor.cwd.path)
    setString(start + 3, cursor.externalSessionId)
    setLong(start + 4, cursor.through.commitIndex)
    setInt(start + 5, cursor.through.partIndex)
}

/** Reads exact `(frontier, head, status, pending)` in one RR RO snapshot or locked write tx; no history C or dispatch. */
internal fun JdbcTransaction.readExecutionBoundaryInTx(
    agentId: AgentId,
    locked: LockedAgentMetadata? = null,
): ExecutionBoundary {
    val revertClock: RevertClock
    val turnClock: TurnClock
    val status: TurnStatus
    if (locked != null) {
        require(locked.agentId == agentId) { "Locked agent ${locked.agentId} does not match requested $agentId." }
        revertClock = locked.revertClock
        turnClock = locked.turnClock
        status = locked.turnStatus
        check(status == TurnStatus.Parked || turnClock.value > 0L) {
            "Inconsistent locked agents row for $agentId: turn_status='${status.wireName}' with turn_clock=${turnClock.value}."
        }
    } else {
        val row = AgentsTable.select(AgentsTable.revertClock, AgentsTable.turnClock, AgentsTable.turnStatus)
            .where { tenantAgent(agentId) }.singleOrNull()
            ?: throw NoSuchElementException("Missing agent $agentId.")
        revertClock = RevertClock(row[AgentsTable.revertClock])
        turnClock = TurnClock(row[AgentsTable.turnClock])
        status = parsePostgresTurnStatus(row[AgentsTable.turnStatus], turnClock, agentId)
    }
    val jdbc = connection.connection as Connection
    val sqlAgentId = agentId.value
    val head = jdbc.prepareStatement(
        "SELECT commit_index, part_index FROM agent_commits WHERE agent_id = ? ORDER BY commit_index DESC, part_index DESC LIMIT 1",
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.executeQuery().use { rs -> if (rs.next()) HistoryPosition(rs.getLong(1), rs.getInt(2)) else null }
    }
    val excludedTypes = jdbc.createArrayOf("text", ExecutionBoundaryNonMainTrackWireTypes)
    val mainTrackIndex: MainTrackCommitIndex = try {
        jdbc.prepareStatement(
            "SELECT COALESCE(MAX(commit_index), 0) FROM agent_commits WHERE agent_id = ? AND commit_type <> ALL(?::text[])",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setArray(2, excludedTypes)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    } finally {
        excludedTypes.free()
    }
    val pending = jdbc.prepareStatement(
        "SELECT commit_index, part_index, payload FROM agent_commits WHERE agent_id = ? AND commit_type = ? ORDER BY commit_index DESC, part_index DESC LIMIT 1",
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.setString(2, CommitType.SnapshotPendingTools.wireName)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) PendingBoundary(null, emptyList()) else {
                val position = HistoryPosition(rs.getLong(1), rs.getInt(2))
                val snapshot = CommitType.SnapshotPendingTools
                    .decodePayloadJson(rs.getString(3), OpenAiJsonCodec) as Snapshot.PendingTools
                PendingBoundary(position, snapshot.items)
            }
        }
    }
    return ExecutionBoundary(MainTrackFrontier(revertClock, turnClock, mainTrackIndex), head, status, pending)
}

internal fun requireExecutionBoundaryMatches(
    expected: ExecutionBoundary,
    actual: ExecutionBoundary,
    requireOpen: Boolean = false,
) {
    if (expected.frontier.revertClock != actual.frontier.revertClock) {
        throw RevertClockMismatchException(expected.frontier.revertClock, actual.frontier.revertClock)
    }
    val expectsOpen = requireOpen || expected.status == TurnStatus.Open
    val stopped = expectsOpen &&
        actual.frontier.turnClock == expected.frontier.turnClock &&
        expected.frontier.turnClock.value > 0L &&
        actual.status != TurnStatus.Open
    if (actual.frontier.turnClock != expected.frontier.turnClock ||
        actual.status != expected.status ||
        (requireOpen && actual.status != TurnStatus.Open) ||
        actual.frontier.mainTrackIndex != expected.frontier.mainTrackIndex
    ) {
        throw MainTrackFrontierMismatchException(
            expected.frontier.turnClock, expected.frontier.mainTrackIndex, actual.frontier, stopped = stopped,
        )
    }
    if (actual.head != expected.head || actual.pending != expected.pending) {
        throw MainTrackFrontierMismatchException(
            expected.frontier.turnClock, expected.frontier.mainTrackIndex, actual.frontier,
            expectedReplayThrough = (expected.head?.commitIndex ?: 0L).takeIf { actual.head != expected.head },
            actualHeadIndex = (actual.head?.commitIndex ?: 0L).takeIf { actual.head != expected.head },
        )
    }
}

/** Narrow §7 question-obligation lookup for [cursor.externalSessionId] bounded to exact physical [expected.head]. */
internal fun JdbcTransaction.readAcpQuestionsInTx(
    agentId: AgentId,
    expected: ExecutionBoundary,
    cursor: AcpSessionCursor,
): AcpQuestionObligations {
    val head = expected.head ?: return AcpQuestionObligations(null, emptySet(), emptySet())
    val jdbc = connection.connection as Connection
    val sqlAgentId = agentId.value
    val askEntries = jdbc.prepareStatement(
        "SELECT payload FROM agent_commits WHERE agent_id = ? AND commit_type = ? " +
            "AND (commit_index < ? OR (commit_index = ? AND part_index <= ?)) ORDER BY commit_index DESC, part_index DESC LIMIT 1",
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.setString(2, CommitType.SnapshotAskUser.wireName)
        stmt.setLong(3, head.commitIndex)
        stmt.setLong(4, head.commitIndex)
        stmt.setInt(5, head.partIndex)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) emptyList()
            else (CommitType.SnapshotAskUser.decodePayloadJson(rs.getString(1), OpenAiJsonCodec) as AskUserSnapshot).entries
        }
    }
    if (askEntries.isEmpty()) return AcpQuestionObligations(head, emptySet(), emptySet())
    val revertClock = expected.frontier.revertClock
    val unanswered = LinkedHashSet<AskId>()
    val deliveryKeys = LinkedHashMap<AskId, Pair<String, String>>()
    for (ask in askEntries) {
        val source = ask.source as? AskUserSource.AcpNative ?: continue
        if (ask.deliveryMode != AskUserDeliveryMode.SteerTurn || source.externalSessionId != cursor.externalSessionId) continue
        val answer = ask.answer
        if (answer == null) {
            unanswered += ask.askId
        } else if (answer.resolvedRevertClock == revertClock) {
            val bare = DynamicEventId.Resolved(agentId, revertClock, ask.askId).encode()
            deliveryKeys[ask.askId] = bare to dynamicEventDeliveryCommandId(bare, agentId)
        }
    }
    if (deliveryKeys.isEmpty()) return AcpQuestionObligations(head, unanswered, emptySet())
    val candidates = buildSet(deliveryKeys.size * 2) {
        for ((bare, delivery) in deliveryKeys.values) {
            add(bare)
            add(delivery)
        }
    }
    val array = jdbc.createArrayOf("text", candidates.toTypedArray())
    val delivered = try {
        jdbc.prepareStatement(
            "SELECT source_event_id FROM agent_commits WHERE agent_id = ? AND source_event_id = ANY(?::text[]) " +
                "AND (commit_index < ? OR (commit_index = ? AND part_index <= ?))",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setArray(2, array)
            stmt.setLong(3, head.commitIndex)
            stmt.setLong(4, head.commitIndex)
            stmt.setInt(5, head.partIndex)
            stmt.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
    } finally {
        array.free()
    }
    val undelivered = LinkedHashSet<AskId>()
    for ((askId, keys) in deliveryKeys) {
        val (bare, delivery) = keys
        if (delivery !in delivered && bare !in delivered) undelivered += askId
    }
    return AcpQuestionObligations(head, unanswered, undelivered)
}

internal fun JdbcTransaction.readAcpCursorInTx(
    agentId: AgentId,
    schema: PostgresAcpCursorSchema,
    forUpdate: Boolean = false,
): AcpSessionCursor? {
    val jdbc = connection.connection as Connection
    val lockClause = if (forUpdate) " FOR UPDATE" else ""
    val sql = "SELECT ${schema.cursorColumns()} FROM ${schema.tableName} WHERE ${schema.agentIdColumn} = ?$lockClause"
    return jdbc.prepareStatement(sql).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) null else AcpSessionCursor(
                clientConfigId = checkNotNull(rs.getString(1)),
                cwd = AgentCwd(checkNotNull(rs.getString(2)), checkNotNull(rs.getString(3))),
                externalSessionId = checkNotNull(rs.getString(4)),
                through = HistoryPosition(rs.getLong(5), rs.getInt(6)),
            )
        }
    }
}

internal fun JdbcTransaction.deleteAcpCursorExactInTx(
    agentId: AgentId,
    expected: AcpSessionCursor,
    schema: PostgresAcpCursorSchema,
): Boolean {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement("DELETE FROM ${schema.tableName} WHERE ${schema.exactMatchClause()}").use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.bindCursorFields(2, expected)
        stmt.executeUpdate() == 1
    }
}

internal fun JdbcTransaction.deleteAcpCursorUnconditionalInTx(
    agentId: AgentId,
    schema: PostgresAcpCursorSchema,
): Boolean = (connection.connection as Connection)
    .prepareStatement("DELETE FROM ${schema.tableName} WHERE ${schema.agentIdColumn} = ?")
    .use { stmt -> stmt.setInt(1, agentId.value); stmt.executeUpdate() > 0 }

internal fun JdbcTransaction.applyAcpCursorChangeInTx(
    agentId: AgentId,
    change: AcpCursorChange,
    maxHead: HistoryPosition,
    expected: ExecutionBoundary,
    actualFrontier: MainTrackFrontier,
    schema: PostgresAcpCursorSchema,
) {
    val prev = change.expected
    val next = change.replacement
    if (next != null) require(next.through <= maxHead) { "AcpSessionCursor.through (${next.through}) exceeds committed head ($maxHead)." }
    val current = readAcpCursorInTx(agentId, schema, forUpdate = true)
    fun mismatch(): Nothing =
        throw MainTrackFrontierMismatchException(expected.frontier.turnClock, expected.frontier.mainTrackIndex, actualFrontier)
    if (current != prev) mismatch()
    val jdbc = connection.connection as Connection
    when {
        next == null -> if (prev != null && !deleteAcpCursorExactInTx(agentId, prev, schema)) mismatch()
        prev == null -> jdbc.prepareStatement(
            "INSERT INTO ${schema.tableName} (${schema.agentIdColumn}, ${schema.cursorColumns()}) VALUES (?, ?, ?, ?, ?, ?, ?)",
        ).use { stmt ->
            stmt.setInt(1, agentId.value); stmt.bindCursorFields(2, next); check(stmt.executeUpdate() == 1)
        }
        else -> {
            val sql = "UPDATE ${schema.tableName} SET ${schema.clientConfigIdColumn} = ?, ${schema.cwdEnvironmentColumn} = ?, " +
                "${schema.cwdPathColumn} = ?, ${schema.externalSessionIdColumn} = ?, ${schema.throughCommitIndexColumn} = ?, " +
                "${schema.throughPartIndexColumn} = ? WHERE ${schema.exactMatchClause()}"
            val updated = jdbc.prepareStatement(sql).use { stmt ->
                stmt.bindCursorFields(1, next); stmt.setInt(7, agentId.value); stmt.bindCursorFields(8, prev); stmt.executeUpdate() == 1
            }
            if (!updated) mismatch()
        }
    }
}
