package io.github.stream29.kodex.agentstorage.postgres.migration

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.sanitizePostgresText
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.EffectiveCompletion
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.LockedAgentMetadata
import kotlinx.serialization.json.*
import java.sql.Statement
import java.time.OffsetDateTime
import kotlin.time.toKotlinInstant

private fun JsonElement.clean(): JsonElement = when (this) {
    is JsonArray -> JsonArray(map { it.clean() })
    is JsonObject -> JsonObject(entries.associate { it.key.sanitizePostgresText() to it.value.clean() })
    is JsonPrimitive -> if (isString) JsonPrimitive(content.sanitizePostgresText()) else this
}

internal fun Statement.migrateEvents() {
    execute(
        """
        INSERT INTO pending_events(event_id)
        SELECT 'agent:' || a.agent_id || ':ask:' || a.revert_clock || ':' || (entry->>'ask_id') || ':resolved'
        FROM agents a CROSS JOIN LATERAL (
            SELECT payload FROM agent_commits WHERE agent_id = a.agent_id AND commit_type = 'Snapshot.AskUser'
            ORDER BY commit_index DESC, part_index DESC LIMIT 1
        ) latest CROSS JOIN LATERAL jsonb_array_elements(latest.payload->'entries') AS asks(entry)
        WHERE coalesce(entry->>'delivery_mode','steer_turn') = 'steer_turn' AND entry->>'answer' IS NULL;
        """,
    )
    connection.prepareStatement(
        """INSERT INTO pending_events(event_id,payload,deadline,created_at,updated_at)
            VALUES (?,?::jsonb,?,?,?)""",
    ).use { insert ->
        fetchSize = 256
        executeQuery(
            """SELECT event_id,payload_json,deadline,occurred_at FROM dynamic_events
                WHERE occurred_at IS NOT NULL AND deadline > now()""",
        ).use { rows ->
            var count = 0
            while (rows.next()) {
                val record = Json.parseToJsonElement(rows.getString(2)).clean()
                when (record.jsonObject.getValue("body").jsonObject.getValue("type").jsonPrimitive.content) {
                    "ask_cancelled", "await_timeout" -> continue
                    "subagent_completed" -> continue // Recompute only the current frontier below.
                }
                val id = rows.getString(1)
                parseDynamicEventId(id)
                DynamicEventJson.decodeFromJsonElement(DynamicEventRecordPayload.serializer(), record)
                insert.setString(1, id)
                insert.setString(2, record.toString())
                insert.setObject(3, rows.getObject(3, OffsetDateTime::class.java))
                val at = rows.getObject(4, OffsetDateTime::class.java)
                insert.setObject(4, at)
                insert.setObject(5, at)
                insert.addBatch()
                if (++count % 256 == 0) insert.executeBatch()
            }
            if (count % 256 != 0) insert.executeBatch()
        }
    }
    connection.prepareStatement(
        "INSERT INTO pending_events(event_id,payload,deadline) VALUES (?,?::jsonb,now()+interval '24 hours')",
    ).use { insert ->
        executeQuery(
            """WITH RECURSIVE tree AS (
                SELECT agent_id, agent_id root_id FROM agents WHERE parent_agent_id IS NULL
                UNION ALL SELECT a.agent_id, t.root_id FROM agents a JOIN tree t ON t.agent_id = a.parent_agent_id
            )
            SELECT a.agent_id, a.parent_agent_id, t.root_id, a.revert_clock, a.turn_clock, agent_state.*
            FROM agents a JOIN tree t USING (agent_id) ${agentStateJoinSql("a.agent_id")}
            WHERE state_type IN ('Completed.Success','Completed.Failure','AssistantMessage.Final','CompactionPoint')""",
        ).use { rows ->
            var count = 0
            while (rows.next()) {
                val state = rows.agentState() as? AgentState.Completed ?: continue
                val agent = LockedAgentMetadata(
                    AgentId(rows.getInt(1)), AgentId(rows.getInt(3)), rows.getObject(2)?.let { AgentId(it as Int) },
                    RevertClock(rows.getLong(4)), TurnClock(rows.getLong(5)),
                )
                val completion = EffectiveCompletion(
                    state, rows.getLong("state_id"), rows.getObject("state_at", OffsetDateTime::class.java).toInstant().toKotlinInstant(),
                )
                val payload = completion.waitPayload(agent).copy(ownerAgentId = agent.parentAgentId)
                insert.setString(1, DynamicEventId.Completed(agent.agentId).encode())
                insert.setString(2, DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), payload))
                insert.addBatch()
                if (++count % 256 == 0) insert.executeBatch()
            }
            if (count % 256 != 0) insert.executeBatch()
        }
    }
    fetchSize = 0
    execute(
        """
        DELETE FROM scheduled_jobs WHERE kind = 'await.expire';
        DROP INDEX idx_wakeup_event;
        ALTER TABLE pg_wakeup_outbox DROP COLUMN event_id, DROP COLUMN dedup_evidence_valid_until_ms;
        DROP TABLE event_interests, event_awaits, dynamic_events;
        DROP SEQUENCE event_await_id_seq;
        """,
    )
}
