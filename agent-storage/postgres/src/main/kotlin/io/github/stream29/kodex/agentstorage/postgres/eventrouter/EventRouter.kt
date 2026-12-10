package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

public data class EventAwaitRequest(
    public val selectGroupId: UUID,
    public val eventKeys: Collection<String>,
    public val agentId: AgentId? = null,
    public val epoch: Long? = null,
    public val pendingCallId: String? = null,
    public val timeoutAt: Instant? = null,
    public val expiresAt: Instant? = null,
)

public sealed interface EventSelectResult {
    public data object Pending : EventSelectResult
    public data object Cancelled : EventSelectResult
    public data class Won(public val eventKey: String, public val payload: JsonElement) : EventSelectResult
}

/**
 * PostgreSQL is authoritative for selection and replay; notifications are only hints to reread.
 *
 * Writers acquire promises in ascending key order, then groups in PostgreSQL UUID order, then
 * waiters in PostgreSQL UUID order. A writer can omit tiers it does not need, but cannot go back
 * to a preceding tier. A caller composing a transaction-bound operation must preserve this order.
 */
public class EventRouter(private val database: PostgresDatabase) {
    private val channelSuffix = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(database.config.schema.toByteArray()),
    ).take(24)

    /** Payload: select group UUID. Includes both terminal transitions and stopped-edge hints. */
    public val groupChangedChannel: String = "kodex_event_group_$channelSuffix"

    /** Empty payload: recompute the next timeout or expiry. */
    public val deadlinesChangedChannel: String = "kodex_event_deadline_$channelSuffix"

    /** Payload: select group UUID, also the outbox row's command_id. */
    public val outboxReadyChannel: String = "kodex_event_outbox_$channelSuffix"

    public suspend fun await(request: EventAwaitRequest): EventSelectResult =
        database.suspendTransaction { awaitInTransaction(this, request) }

    /** Registers once; reattaching never adds waiters or changes deadlines on an existing group. */
    public fun awaitInTransaction(tx: JdbcTransaction, request: EventAwaitRequest): EventSelectResult {
        val jdbc = connection(tx)
        val id = request.selectGroupId
        jdbc.readGroup(id)?.let { return it }
        val keys = request.eventKeys.toSortedSet()
        keys.forEach(::requireEventKey)
        if (request.agentId != null) {
            // Revert locks the owner before the event tables. SHARE both fences registration and
            // remains compatible with the FK KEY SHARE taken by a concurrent winner/outbox insert.
            val epoch = jdbc.query(
                "SELECT cache_nonce FROM agents WHERE agent_id = ? FOR SHARE",
                request.agentId.value,
            ) { if (next()) getLong(1) else null }
            if (epoch == null || request.epoch != null && request.epoch != epoch) {
                return jdbc.readGroup(id) ?: EventSelectResult.Cancelled
            }
        }

        val expiry = request.expiresAt?.toJdbc()
        if (expiry != null) {
            val expired = jdbc.query("SELECT ? <= statement_timestamp()", expiry) {
                check(next())
                getBoolean(1)
            }
            if (expired) return jdbc.readGroup(id) ?: EventSelectResult.Cancelled
        }

        var latched: EventSelectResult.Won? = null
        for (key in keys) {
            val payload = jdbc.lockPromise(key)
            if (latched == null && payload != null && !stoppedEdge.matches(key)) {
                latched = EventSelectResult.Won(key, payload)
            }
        }
        val alreadyDue = jdbc.query(
            """
            INSERT INTO await_select_groups
                (select_group_id, agent_id, expected_cache_nonce, pending_call_id, status,
                 timeout_at, expires_at, created_at, updated_at)
            SELECT ?, ?, ?, ?, 'PENDING', ?, ?, statement_timestamp(), statement_timestamp()
            WHERE CAST(? AS timestamptz) IS NULL OR CAST(? AS timestamptz) > statement_timestamp()
            ON CONFLICT (select_group_id) DO NOTHING
            RETURNING coalesce(timeout_at <= statement_timestamp(), false)
            """.trimIndent(),
            id, request.agentId?.value, request.epoch, request.pendingCallId,
            request.timeoutAt?.toJdbc(), expiry, expiry, expiry,
        ) { if (next()) getBoolean(1) else null }
            ?: return jdbc.readGroup(id) ?: EventSelectResult.Cancelled

        val winner = latched ?: if (alreadyDue) EventSelectResult.Won(TIMEOUT_EVENT_KEY, JsonNull) else null
        if (winner != null) {
            jdbc.win(listOf(id), winner)
            return winner
        }
        jdbc.insertWaiters(id, keys, request.agentId)
        if (request.timeoutAt != null || request.expiresAt != null) jdbc.notify(deadlinesChangedChannel)
        return EventSelectResult.Pending
    }

    public suspend fun read(selectGroupId: UUID): EventSelectResult? =
        database.suspendTransaction { connection(this).readGroup(selectGroupId) }

    public suspend fun emit(eventKey: String, payload: JsonElement): Unit =
        database.suspendTransaction { emitInTransaction(this, eventKey, payload) }

    /** Latches the first payload. A turn-specific stopped edge asks the group to recheck its level. */
    public fun emitInTransaction(tx: JdbcTransaction, eventKey: String, payload: JsonElement) {
        requireEventKey(eventKey)
        val jdbc = connection(tx)
        val changed = jdbc.execute(
            """
            INSERT INTO event_promises (event_key, status, payload, created_at, updated_at)
            VALUES (?, 'RESOLVED', CAST(? AS jsonb), statement_timestamp(), statement_timestamp())
            ON CONFLICT (event_key) DO UPDATE
            SET status = 'RESOLVED', payload = excluded.payload, updated_at = excluded.updated_at
            WHERE event_promises.status = 'PENDING'
            """.trimIndent(),
            eventKey, payload.toString(),
        )
        if (changed == 0) return
        val groups = jdbc.query(
            """
            SELECT g.select_group_id
            FROM await_select_groups g
            WHERE g.status = 'PENDING' AND EXISTS (
                SELECT 1 FROM pending_event_waiters w
                WHERE w.select_group_id = g.select_group_id AND w.event_key = ?
            )
            ORDER BY g.select_group_id FOR UPDATE OF g
            """.trimIndent(),
            eventKey,
        ) { groupIds() }
        if (stoppedEdge.matches(eventKey)) {
            jdbc.notifyGroups(groupChangedChannel, groups)
        } else {
            jdbc.win(groups, EventSelectResult.Won(eventKey, payload))
        }
    }

    public suspend fun resolve(selectGroupId: UUID, eventKey: String, payload: JsonElement): EventSelectResult? =
        database.suspendTransaction { resolveInTransaction(this, selectGroupId, eventKey, payload) }

    /** Commits a confirmed level only to this group, without latching a shared promise. */
    public fun resolveInTransaction(
        tx: JdbcTransaction,
        selectGroupId: UUID,
        eventKey: String,
        payload: JsonElement,
    ): EventSelectResult? {
        requireEventKey(eventKey)
        val jdbc = connection(tx)
        val current = jdbc.readGroup(selectGroupId, forUpdate = true)
        if (current != EventSelectResult.Pending) return current
        val winner = EventSelectResult.Won(eventKey, payload)
        jdbc.win(listOf(selectGroupId), winner)
        return winner
    }

    /**
     * Changes a stopped subscription to a later turn without reopening a terminal group.
     * A racing observer may already have advanced [previousEventKey]; update that subscription if
     * it is still older than [eventKey]. The caller resamples the level after rearming.
     */
    public suspend fun rearm(selectGroupId: UUID, previousEventKey: String, eventKey: String): EventSelectResult? {
        val old = stoppedEdge.matchEntire(previousEventKey)
        val new = stoppedEdge.matchEntire(eventKey)
        val previousTurn = old?.groupValues?.get(2)?.toLongOrNull()
        val nextTurn = new?.groupValues?.get(2)?.toLongOrNull()
        require(old != null && new != null && old.groupValues[1] == new.groupValues[1] &&
            previousTurn != null && nextTurn != null && previousTurn < nextTurn
        ) { "Rearm requires a later stopped edge for the same agent." }
        val sameAgentTurn = "^agent:${old.groupValues[1]}:turn:([0-9]+):stopped$"
        return database.suspendTransaction {
            val jdbc = connection(this)
            jdbc.lockPromise(eventKey)
            val current = jdbc.readGroup(selectGroupId, forUpdate = true)
            if (current != EventSelectResult.Pending) return@suspendTransaction current
            val changed = jdbc.execute(
                """
                WITH locked AS MATERIALIZED (
                    SELECT id FROM pending_event_waiters
                    WHERE select_group_id = ? AND substring(event_key FROM ?)::numeric < ?
                    ORDER BY id FOR UPDATE
                ), replaced AS (
                    DELETE FROM pending_event_waiters w USING locked l WHERE w.id = l.id
                    RETURNING w.awake_agent_id
                )
                INSERT INTO pending_event_waiters (id, select_group_id, event_key, awake_agent_id, created_at)
                SELECT ?, ?, ?, awake_agent_id, statement_timestamp() FROM replaced
                WHERE NOT EXISTS (
                    SELECT 1 FROM pending_event_waiters
                    WHERE select_group_id = ? AND substring(event_key FROM ?)::numeric >= ?
                )
                LIMIT 1
                ON CONFLICT (select_group_id, event_key) DO NOTHING
                """.trimIndent(),
                selectGroupId, sameAgentTurn, nextTurn, UUID.randomUUID(), selectGroupId, eventKey,
                selectGroupId, sameAgentTurn, nextTurn,
            )
            if (changed != 0) jdbc.notify(groupChangedChannel, selectGroupId.toString())
            EventSelectResult.Pending
        }
    }

    public suspend fun cancelWaitersForAgent(agentId: AgentId): Int =
        database.suspendTransaction { cancelWaitersForAgentInTransaction(this, agentId) }

    /**
     * Serializes cancellation with new registrations for this owner. A revert can call this while
     * holding its timeline lock; AskUser emitters/observers must also use epoch-scoped event keys.
     */
    public fun cancelWaitersForAgentInTransaction(tx: JdbcTransaction, agentId: AgentId): Int {
        val jdbc = connection(tx)
        val exists = jdbc.query(
            "SELECT 1 FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
            agentId.value,
        ) { next() }
        if (!exists) return 0
        val groups = jdbc.query(
            """
            SELECT select_group_id FROM await_select_groups
            WHERE agent_id = ? AND status = 'PENDING'
            ORDER BY select_group_id FOR UPDATE
            """.trimIndent(),
            agentId.value,
        ) { groupIds() }
        if (groups.isEmpty()) return 0
        jdbc.cancel(groups)
        jdbc.deleteWaiters(groups)
        jdbc.notifyGroups(groupChangedChannel, groups)
        jdbc.notify(deadlinesChangedChannel)
        return groups.size
    }

    /** Earliest pending timeout (partial index) or group retention deadline, whichever is first. */
    public suspend fun nextDeadline(): Instant? = database.suspendTransaction {
        connection(this).query("SELECT $earliestDeadline") {
            check(next())
            getObject(1, OffsetDateTime::class.java)?.let {
                Instant.fromEpochSeconds(it.toEpochSecond(), it.nano.toLong())
            }
        }
    }

    /** Calculate the worker's delay using the same PostgreSQL clock that decides whether it is due. */
    public suspend fun nextDeadlineDelay(): Duration? = database.suspendTransaction {
        connection(this).query("SELECT extract(epoch FROM ($earliestDeadline - clock_timestamp()))") {
            check(next())
            val seconds = getDouble(1)
            if (wasNull()) null else seconds.seconds
        }
    }

    /**
     * Claims a bounded batch without waiting for competing writers. A due timeout wins only if
     * it precedes (or ties) expiry. Expired groups no longer retain results for reattachment.
     */
    public suspend fun processDue(limit: Int = 128): Int =
        database.suspendTransaction { processDueInTransaction(this, limit) }

    private fun processDueInTransaction(tx: JdbcTransaction, limit: Int): Int {
        require(limit > 0) { "A due batch must allow at least one group." }
        val jdbc = connection(tx)
        val due = jdbc.query(
            """
            SELECT select_group_id, status = 'PENDING' AS pending,
                   status = 'PENDING' AND timeout_at <= statement_timestamp()
                       AND (expires_at IS NULL OR timeout_at <= expires_at) AS timed_out
            FROM await_select_groups
            WHERE (status = 'PENDING' AND timeout_at <= statement_timestamp())
               OR expires_at <= statement_timestamp()
            ORDER BY select_group_id LIMIT ? FOR UPDATE SKIP LOCKED
            """.trimIndent(),
            limit,
        ) {
            buildList {
                while (next()) add(DueGroup(groupId(), getBoolean("pending"), getBoolean("timed_out")))
            }
        }
        if (due.isEmpty()) return 0
        val timedOut = due.filter { it.timedOut }.map { it.id }
        val expired = due.filterNot { it.timedOut }
        val expiredIds = expired.map { it.id }
        val allIds = due.map { it.id }
        val winner = EventSelectResult.Won(TIMEOUT_EVENT_KEY, JsonNull)
        jdbc.markWon(timedOut, winner)
        jdbc.cancel(expired.filter { it.pending }.map { it.id })
        // All group locks precede this single globally ordered waiter pass, including expiry cleanup.
        jdbc.deleteWaiters(allIds)
        jdbc.enqueueOutbox(timedOut)
        jdbc.withGroupIds(expiredIds) {
            jdbc.execute("DELETE FROM await_select_groups WHERE select_group_id = ANY (?)", it)
        }
        jdbc.notifyGroups(groupChangedChannel, allIds)
        jdbc.notify(deadlinesChangedChannel)
        return due.size
    }

    private fun connection(tx: JdbcTransaction): Connection {
        require(tx.db == database.exposedDatabase) { "EventRouter transaction belongs to a different database." }
        return tx.connection.connection as Connection
    }

    private fun Connection.win(groups: List<UUID>, winner: EventSelectResult.Won) {
        if (groups.isEmpty()) return
        markWon(groups, winner)
        deleteWaiters(groups)
        enqueueOutbox(groups)
        notifyGroups(groupChangedChannel, groups)
        notify(deadlinesChangedChannel)
    }

    private fun Connection.markWon(groups: List<UUID>, winner: EventSelectResult.Won) = withGroupIds(groups) {
        check(execute(
            """
            UPDATE await_select_groups
            SET status = 'WON', winner_event_key = ?, winner_payload = CAST(? AS jsonb),
                updated_at = statement_timestamp()
            WHERE select_group_id = ANY (?) AND status = 'PENDING'
            """.trimIndent(),
            winner.eventKey, winner.payload.toString(), it,
        ) == groups.size)
    }

    private fun Connection.cancel(groups: List<UUID>) = withGroupIds(groups) {
        check(execute(
            """
            UPDATE await_select_groups SET status = 'CANCELLED', updated_at = statement_timestamp()
            WHERE select_group_id = ANY (?) AND status = 'PENDING'
            """.trimIndent(),
            it,
        ) == groups.size)
    }

    /** command_id is the group UUID; payload_json has epoch, pendingCallId, eventKey, and payload. */
    private fun Connection.enqueueOutbox(groups: List<UUID>) = withGroupIds(groups) {
        val enqueued = query(
            """
            INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
            SELECT agent_id, select_group_id::text, jsonb_build_object(
                'epoch', expected_cache_nonce, 'pendingCallId', pending_call_id,
                'eventKey', winner_event_key, 'payload', winner_payload
            )::text, statement_timestamp()
            FROM await_select_groups WHERE select_group_id = ANY (?) AND agent_id IS NOT NULL
            ON CONFLICT (agent_id, command_id) DO NOTHING
            RETURNING command_id::uuid AS select_group_id
            """.trimIndent(),
            it,
        ) { groupIds() }
        notifyGroups(outboxReadyChannel, enqueued)
    }

    private fun Connection.notifyGroups(channel: String, groups: List<UUID>) = withGroupIds(groups) {
        query("SELECT pg_notify(?, group_id::text) FROM unnest(CAST(? AS uuid[])) AS ids(group_id)", channel, it) {}
    }

    public companion object {
        public const val TIMEOUT_EVENT_KEY: String = "timeout"

        /** Key an answer to its source agent's durable revert clock, not the waiting agent's epoch. */
        public fun askUserAnsweredEventKey(agentId: AgentId, epoch: Long, askId: String): String =
            "agent:${agentId.value}:epoch:$epoch:ask:$askId:answered"
    }
}

private val stoppedEdge = Regex("""agent:([0-9]+):turn:([0-9]+):stopped""")

private val earliestDeadline = """
    least(
        (SELECT timeout_at FROM await_select_groups
         WHERE status = 'PENDING' AND timeout_at IS NOT NULL ORDER BY timeout_at LIMIT 1),
        (SELECT min(expires_at) FROM await_select_groups)
    )
""".trimIndent()

private data class DueGroup(val id: UUID, val pending: Boolean, val timedOut: Boolean)

private fun requireEventKey(eventKey: String) {
    require(eventKey.isNotBlank() && eventKey != EventRouter.TIMEOUT_EVENT_KEY) {
        "Event key must be nonblank and must not use the reserved timeout key."
    }
}

private fun Instant.toJdbc(): OffsetDateTime =
    java.time.Instant.ofEpochSecond(epochSeconds, nanosecondsOfSecond.toLong()).atOffset(ZoneOffset.UTC)

private fun Connection.readGroup(id: UUID, forUpdate: Boolean = false): EventSelectResult? = query(
    "SELECT status, winner_event_key, winner_payload FROM await_select_groups WHERE select_group_id = ?" +
        if (forUpdate) " FOR UPDATE" else "",
    id,
) {
    if (!next()) return@query null
    when (val status = getString("status")) {
        "PENDING" -> EventSelectResult.Pending
        "CANCELLED" -> EventSelectResult.Cancelled
        "WON" -> EventSelectResult.Won(
            checkNotNull(getString("winner_event_key")),
            Json.parseToJsonElement(checkNotNull(getString("winner_payload"))),
        )
        else -> error("Unexpected select group status: $status")
    }
}

private fun Connection.lockPromise(eventKey: String): JsonElement? {
    execute(
        """
        INSERT INTO event_promises (event_key, status, created_at, updated_at)
        VALUES (?, 'PENDING', statement_timestamp(), statement_timestamp())
        ON CONFLICT (event_key) DO NOTHING
        """.trimIndent(),
        eventKey,
    )
    return query("SELECT status, payload FROM event_promises WHERE event_key = ? FOR UPDATE", eventKey) {
        check(next())
        if (getString("status") == "RESOLVED") Json.parseToJsonElement(checkNotNull(getString("payload"))) else null
    }
}

private fun Connection.insertWaiters(groupId: UUID, keys: Collection<String>, agentId: AgentId?) {
    if (keys.isEmpty()) return
    prepareStatement(
        """
        INSERT INTO pending_event_waiters (id, select_group_id, event_key, awake_agent_id, created_at)
        VALUES (?, ?, ?, ?, statement_timestamp())
        """.trimIndent(),
    ).use { statement ->
        for (key in keys) {
            statement.setObject(1, UUID.randomUUID())
            statement.setObject(2, groupId)
            statement.setString(3, key)
            statement.setObject(4, agentId?.value)
            statement.addBatch()
        }
        statement.executeBatch()
    }
}

private fun Connection.deleteWaiters(groups: List<UUID>) = withGroupIds(groups) {
    execute(
        """
        WITH locked_waiters AS MATERIALIZED (
            SELECT id FROM pending_event_waiters WHERE select_group_id = ANY (?) ORDER BY id FOR UPDATE
        )
        DELETE FROM pending_event_waiters w USING locked_waiters l WHERE w.id = l.id
        """.trimIndent(),
        it,
    )
}

private fun Connection.notify(channel: String, payload: String = "") {
    query("SELECT pg_notify(?, ?)", channel, payload) { next() }
}

private fun ResultSet.groupId(): UUID = getObject("select_group_id", UUID::class.java)

private fun ResultSet.groupIds(): List<UUID> = buildList {
    while (next()) add(groupId())
}

private inline fun Connection.withGroupIds(groups: List<UUID>, block: (java.sql.Array) -> Unit) {
    if (groups.isEmpty()) return
    val array = createArrayOf("uuid", groups.toTypedArray())
    try {
        block(array)
    } finally {
        array.free()
    }
}

private fun Connection.execute(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
        statement.executeUpdate()
    }

private fun <T> Connection.query(sql: String, vararg args: Any?, read: ResultSet.() -> T): T =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
        statement.executeQuery().use { it.read() }
    }
