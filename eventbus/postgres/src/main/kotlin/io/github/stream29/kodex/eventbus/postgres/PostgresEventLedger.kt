package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.sanitizePostgresText
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.eventbus.contract.*
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Arrays
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** Bytewise UTF-8 comparator matching PostgreSQL `COLLATE "C"` ordering. */
public val CollateCComparator: Comparator<String> = Comparator { a, b ->
    Arrays.compareUnsigned(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

/** Deferred Level 5 (`pg_wakeup_outbox`) write emitted by a Level 4 ledger operation. */
public data class DirectWakeup(
    public val agentId: AgentId,
    public val command: TurnControl,
    public val createdAt: Instant? = null,
)

/** Emit and immediate registration must deliver the same frozen fact, even for a reusable address. */
public fun PendingEvent.directWakeups(recipients: Set<AgentId>, createdAt: Instant?): List<DirectWakeup> {
    if (recipients.isEmpty()) return emptyList()
    val stored = checkNotNull(payload)
    val occurred = checkNotNull(toOccurredOrNull())
    val observed by lazy(LazyThreadSafetyMode.NONE) { stored.toObservedSteerable(eventId) }
    return recipients.sorted().map { agent ->
        val id = stored.deliveryCommandId(eventId, agent)
        val owner = if (agent == stored.ownerAgentId) stored.toOwnerSteerableOrNull() else null
        val steer = TurnControl.Steer(
            commandId = id,
            targetEpoch = (stored.body as? DynamicEventBody.AskAnswered)?.resolvedRevertClock
                ?.takeIf { agent == stored.ownerAgentId },
            events = listOf(owner ?: observed),
            sourceEventId = id,
            ownerAgentId = stored.ownerAgentId,
            occurredEvent = occurred,
        )
        DirectWakeup(agent, steer, createdAt)
    }
}

private const val LIVE_OCCURRENCE = "deadline > pg_catalog.statement_timestamp()"

/** The caller owns the transaction, including notification and relay writes. */
public class PostgresEventLedger(tx: JdbcTransaction, private val schema: String) : EventLedger {
    private val jdbc = tx.connection.connection as Connection

    private fun ResultSet.event(eventId: String): PendingEvent {
        val ids = getArray(1)
        val listeners = try { (ids.array as Array<*>).map { AgentId(it as Int) } } finally { ids.free() }
        return event(eventId, listeners)
    }

    private fun ResultSet.event(eventId: String, listeners: List<AgentId>): PendingEvent =
        PendingEvent(
            eventId, listeners,
            getString(2)?.let { DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), it) },
            getObject(3, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
        )

    override fun read(eventId: String): PendingEvent? = jdbc.prepareStatement(
        """SELECT listeners, payload, deadline FROM pending_events
           WHERE event_id = ? AND (payload IS NULL OR $LIVE_OCCURRENCE)""",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeQuery().use { if (it.next()) it.event(eventId) else null }
    }

    /** Read retained facts without loading listeners or locking event rows. */
    public fun readOccurred(eventIds: Collection<String>): Map<String, PendingEvent> {
        if (eventIds.isEmpty()) return emptyMap()
        val ids = jdbc.createArrayOf("text", eventIds.distinct().toTypedArray())
        try {
            return jdbc.prepareStatement(
                """SELECT event_id, payload, deadline FROM pending_events
                   WHERE event_id = ANY(?) AND payload IS NOT NULL AND $LIVE_OCCURRENCE""",
            ).use { stmt ->
                stmt.setArray(1, ids)
                stmt.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            val id = rows.getString(1)
                            put(id, rows.event(id, emptyList()))
                        }
                    }
                }
            }
        } finally {
            ids.free()
        }
    }

    override fun listen(eventId: String, agentId: AgentId): PendingEvent? = jdbc.prepareStatement(
        """INSERT INTO pending_events AS p(event_id, listeners, updated_at)
           VALUES (?, ARRAY[?]::integer[], pg_catalog.statement_timestamp())
           ON CONFLICT (event_id) DO UPDATE SET
             listeners = CASE
               WHEN p.payload IS NULL AND NOT p.listeners @> excluded.listeners THEN p.listeners || excluded.listeners
               WHEN p.deadline <= excluded.updated_at THEN excluded.listeners
               ELSE p.listeners END,
             payload = CASE WHEN p.deadline <= excluded.updated_at THEN NULL ELSE p.payload END,
             deadline = CASE WHEN p.deadline <= excluded.updated_at THEN NULL ELSE p.deadline END,
             updated_at = CASE WHEN p.deadline > excluded.updated_at THEN p.updated_at ELSE excluded.updated_at END
           RETURNING payload, deadline""",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setInt(2, agentId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next())
            val payload = rows.getString(1)?.let { DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), it) }
                ?: return null
            val deadline = checkNotNull(rows.getObject(2, OffsetDateTime::class.java)) {
                "Occurred pending_events row $eventId is missing deadline."
            }.toInstant().toKotlinInstant()
            PendingEvent(eventId, emptyList(), payload, deadline)
        }
    }

    override fun unlisten(eventId: String, agentId: AgentId) {
        jdbc.prepareStatement(
            """UPDATE pending_events SET listeners = array_remove(listeners, ?), updated_at = pg_catalog.statement_timestamp()
               WHERE event_id = ? AND payload IS NULL AND ? = ANY(listeners)""",
        ).use {
            it.setInt(1, agentId.value)
            it.setString(2, eventId)
            it.setInt(3, agentId.value)
            it.executeUpdate()
        }
    }

    /**
     * Level 4 emission only: acquires the row lock on [eventId], persists [payload], emits `pg_notify`,
     * and returns the Level 5 wakeups sorted by `agentId` ascending (or `null` if skipped by guard).
     */
    public fun recordEmission(
        eventId: String,
        payload: DynamicEventRecordPayload,
        now: Instant,
    ): List<DirectWakeup>? {
        val encoded = DynamicEventJson.encodeToJsonElement(DynamicEventRecordPayload.serializer(), payload).cleanText()
        val stored = DynamicEventJson.decodeFromJsonElement(DynamicEventRecordPayload.serializer(), encoded)
        val completionSourceId = (stored.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId?.takeIf(String::isNotBlank)
        // The upsert locks both a pre-existing subscription and a newly created address through commit.
        val pending = jdbc.prepareStatement(
            """INSERT INTO pending_events AS p(event_id) VALUES (?)
               ON CONFLICT (event_id) DO UPDATE SET updated_at = pg_catalog.statement_timestamp()
               WHERE p.payload IS NULL
                  OR (?::text IS NOT NULL AND p.payload->'body'->>'source_event_id' IS DISTINCT FROM ?::text)
               RETURNING listeners, payload, deadline""",
        ).use { stmt ->
            stmt.setString(1, eventId)
            stmt.setString(2, completionSourceId)
            stmt.setString(3, completionSourceId)
            stmt.executeQuery().use { if (!it.next()) return null else it.event(eventId) }
        }
        return writeEmissionAndNotify(pending, encoded, stored, now)
    }

    /**
     * Locks [eventId] in `pending_events` at its `COLLATE "C"` ascending position without modifying
     * `updated_at`, returning the locked row snapshot for a subsequent [finishEmission] in the same tx.
     */
    public fun lockRowForEmission(eventId: String): PendingEvent = jdbc.prepareStatement(
        """INSERT INTO pending_events AS p(event_id) VALUES (?)
           ON CONFLICT (event_id) DO UPDATE SET updated_at = p.updated_at
           RETURNING listeners, payload, deadline""",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeQuery().use { rows ->
            check(rows.next())
            rows.event(eventId)
        }
    }

    /**
     * Completes a Level 4 emission for a row previously locked via [lockRowForEmission], applying
     * the same idempotency guard as [recordEmission] and returning Level 5 wakeups sorted by `agentId`.
     */
    public fun finishEmission(
        lockedPending: PendingEvent,
        payload: DynamicEventRecordPayload,
        now: Instant,
    ): List<DirectWakeup>? {
        val encoded = DynamicEventJson.encodeToJsonElement(DynamicEventRecordPayload.serializer(), payload).cleanText()
        val stored = DynamicEventJson.decodeFromJsonElement(DynamicEventRecordPayload.serializer(), encoded)
        val completionSourceId = (stored.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId?.takeIf(String::isNotBlank)
        if (lockedPending.payload != null) {
            val existingSourceId = (lockedPending.payload?.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId
            if (completionSourceId == null || existingSourceId == completionSourceId) return null
        }
        return writeEmissionAndNotify(lockedPending, encoded, stored, now)
    }

    private fun writeEmissionAndNotify(
        pending: PendingEvent,
        encoded: JsonElement,
        stored: DynamicEventRecordPayload,
        now: Instant,
    ): List<DirectWakeup> {
        val eventId = pending.eventId
        val occurredAt = now.normalizeToPostgresMicros()
        val deadline = (occurredAt + DefaultOccurredEventRetention).normalizeToPostgresMicros()
        jdbc.prepareStatement(
            """UPDATE pending_events SET payload = ?::jsonb, listeners = '{}',
               deadline = ?::timestamptz, updated_at = pg_catalog.statement_timestamp() WHERE event_id = ?""",
        ).use {
            it.setString(1, encoded.toString())
            it.setObject(2, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
            it.setString(3, eventId)
            check(it.executeUpdate() == 1)
        }
        jdbc.prepareStatement("SELECT pg_catalog.pg_notify(?, ?)").use {
            it.setString(1, pendingEventsChannel(schema))
            it.setString(2, eventId)
            it.executeQuery().close()
        }
        val recipients = pending.listeners.toMutableSet()
        stored.ownerAgentId?.let { recipients.add(it) }
        return PendingEvent(eventId, payload = stored, deadline = deadline)
            .directWakeups(recipients, createdAt = occurredAt)
    }

    override fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean {
        val wakeups = recordEmission(eventId, payload, now) ?: return false
        for (wakeup in wakeups) {
            enqueueDirectWakeup(wakeup.agentId, wakeup.command, wakeup.createdAt)
        }
        return true
    }

    override fun resetCompletion(agentId: AgentId) {
        jdbc.prepareStatement("DELETE FROM pending_events WHERE event_id = ? AND payload IS NOT NULL").use {
            it.setString(1, DynamicEventId.Completed(agentId).encode())
            it.executeUpdate()
        }
    }

    override fun gc(now: Instant): Int = jdbc.prepareStatement(
        """WITH victims AS (
               SELECT event_id
               FROM pending_events
               WHERE (payload IS NOT NULL AND deadline <= ?)
                  OR (payload IS NULL AND listeners = '{}'::integer[])
               ORDER BY event_id COLLATE "C" ASC
               FOR UPDATE SKIP LOCKED
           )
           DELETE FROM pending_events p
           USING victims v
           WHERE p.event_id = v.event_id""",
    ).use {
        it.setObject(1, now.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC))
        it.executeUpdate()
    }

    override fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant?) {
        // Ignore listeners deleted since registration. The FK protects surviving recipients.
        jdbc.prepareStatement(
            """INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
               SELECT agent_id, ?, ?, COALESCE(?::timestamptz, statement_timestamp()) FROM agents WHERE agent_id = ?
               ON CONFLICT (agent_id, command_id) DO NOTHING""",
        ).use {
            it.setString(1, command.commandId)
            it.setString(2, TurnControlJson.encodeToString(TurnControl.serializer(), command))
            it.setObject(3, createdAt?.toJavaInstant()?.atOffset(ZoneOffset.UTC))
            it.setInt(4, agentId.value)
            if (it.executeUpdate() == 1) jdbc.pgNotifyChannel(outboxReadyChannel(schema))
        }
    }
}

private fun JsonElement.cleanText(): JsonElement = when (this) {
    is JsonPrimitive -> if (isString) JsonPrimitive(content.sanitizePostgresText()) else this
    is JsonArray -> JsonArray(map { it.cleanText() })
    is JsonObject -> JsonObject(entries.associate { it.key.sanitizePostgresText() to it.value.cleanText() })
}
