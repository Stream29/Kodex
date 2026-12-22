package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.contract.*
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.sanitizePostgresText
import kotlinx.serialization.json.*
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** The caller owns the transaction, including notification and relay writes. */
public class PostgresEventLedger(tx: JdbcTransaction, private val schema: String) : EventLedger {
    private val jdbc = tx.connection.connection as Connection

    private fun ResultSet.event(eventId: String): PendingEvent {
        val ids = getArray(1)
        val listeners = try { (ids.array as Array<*>).map { AgentId(it as Int) } } finally { ids.free() }
        return PendingEvent(
            eventId, listeners,
            getString(2)?.let { DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), it) },
            getObject(3, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
        )
    }

    override fun read(eventId: String): PendingEvent? = jdbc.prepareStatement(
        "SELECT listeners, payload, deadline FROM pending_events WHERE event_id = ?",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeQuery().use { if (it.next()) it.event(eventId) else null }
    }

    override fun listen(eventId: String, agentId: AgentId): PendingEvent? = jdbc.prepareStatement(
        """INSERT INTO pending_events AS p(event_id, listeners) VALUES (?, ARRAY[?]::integer[])
           ON CONFLICT (event_id) DO UPDATE SET
             listeners = CASE WHEN p.payload IS NULL AND NOT p.listeners @> excluded.listeners
                              THEN p.listeners || excluded.listeners ELSE p.listeners END,
             updated_at = now()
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
            """UPDATE pending_events SET listeners = array_remove(listeners, ?), updated_at = now()
               WHERE event_id = ? AND payload IS NULL AND ? = ANY(listeners)""",
        ).use {
            it.setInt(1, agentId.value)
            it.setString(2, eventId)
            it.setInt(3, agentId.value)
            it.executeUpdate()
        }
    }

    override fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean {
        val encoded = DynamicEventJson.encodeToJsonElement(DynamicEventRecordPayload.serializer(), payload).cleanText()
        val stored = DynamicEventJson.decodeFromJsonElement(DynamicEventRecordPayload.serializer(), encoded)
        val completionSourceId = (stored.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId?.takeIf(String::isNotBlank)
        // The upsert locks both a pre-existing subscription and a newly created address through commit.
        val pending = jdbc.prepareStatement(
            """INSERT INTO pending_events AS p(event_id) VALUES (?)
               ON CONFLICT (event_id) DO UPDATE SET updated_at = now()
               WHERE p.payload IS NULL
                  OR (?::text IS NOT NULL AND p.payload->'body'->>'source_event_id' IS DISTINCT FROM ?::text)
               RETURNING listeners, payload, deadline""",
        ).use { stmt ->
            stmt.setString(1, eventId)
            stmt.setString(2, completionSourceId)
            stmt.setString(3, completionSourceId)
            stmt.executeQuery().use { if (!it.next()) return false else it.event(eventId) }
        }
        jdbc.prepareStatement(
            """UPDATE pending_events SET payload = ?::jsonb, listeners = '{}',
               deadline = ?::timestamptz + interval '24 hours', updated_at = now() WHERE event_id = ?""",
        ).use {
            it.setString(1, encoded.toString())
            it.setObject(2, now.toJavaInstant().atOffset(ZoneOffset.UTC))
            it.setString(3, eventId)
            check(it.executeUpdate() == 1)
        }
        val recipients = pending.listeners.toMutableSet()
        payload.ownerAgentId?.let { recipients.add(it) }
        for (agent in recipients.sorted()) {
            val id = stored.deliveryCommandId(eventId, agent)
            val owner = if (agent == payload.ownerAgentId) stored.toOwnerSteerableOrNull() else null
            val steer = TurnControl.Steer(
                commandId = id, targetEpoch = (stored.body as? DynamicEventBody.AskAnswered)?.epoch?.takeIf { agent == stored.ownerAgentId },
                events = listOf(owner ?: stored.toObservedSteerable(eventId)),
                sourceEventId = id, ownerAgentId = payload.ownerAgentId,
            )
            enqueueDirectWakeup(agent, steer, now)
        }
        jdbc.prepareStatement("SELECT pg_catalog.pg_notify(?, ?)").use {
            it.setString(1, pendingEventsChannel(schema))
            it.setString(2, eventId)
            it.executeQuery().close()
        }
        return true
    }

    override fun resetCompletion(agentId: AgentId) {
        jdbc.prepareStatement("DELETE FROM pending_events WHERE event_id = ? AND payload IS NOT NULL").use {
            it.setString(1, DynamicEventId.Completed(agentId).encode())
            it.executeUpdate()
        }
    }

    override fun gc(now: Instant): Int {
        val expired = jdbc.prepareStatement(
            "DELETE FROM pending_events WHERE payload IS NOT NULL AND deadline <= ?",
        ).use {
            it.setObject(1, now.toJavaInstant().atOffset(ZoneOffset.UTC))
            it.executeUpdate()
        }
        val empty = jdbc.prepareStatement(
            "DELETE FROM pending_events WHERE payload IS NULL AND listeners = '{}'::integer[]",
        ).use {
            it.executeUpdate()
        }
        return expired + empty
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
