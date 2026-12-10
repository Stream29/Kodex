package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

/**
 * PostgreSQL completion emitter for use before the shared EventRouter is installed. The router's
 * transaction-bound emitter can replace this implementation without changing the completion API.
 */
internal fun JdbcTransaction.emitCompletionEvent(key: String, payload: JsonElement) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO event_promises(event_key, status, payload, created_at, updated_at)
        VALUES (?, 'RESOLVED', CAST(? AS jsonb), statement_timestamp(), statement_timestamp())
        ON CONFLICT (event_key) DO UPDATE
        SET status = 'RESOLVED', payload = excluded.payload, updated_at = excluded.updated_at
        WHERE event_promises.status = 'PENDING'
        """.trimIndent(),
    ).use {
        it.setString(1, key)
        it.setString(2, payload.toString())
        if (it.executeUpdate() == 0) return
    }
    jdbc.prepareStatement(
        """
        WITH locked_groups AS MATERIALIZED (
            SELECT g.select_group_id FROM await_select_groups g
            WHERE g.status = 'PENDING' AND EXISTS (
                SELECT 1 FROM pending_event_waiters w
                WHERE w.select_group_id = g.select_group_id AND w.event_key = ?
            )
            ORDER BY g.select_group_id FOR UPDATE OF g
        ), won AS (
            UPDATE await_select_groups g
            SET status = 'WON', winner_event_key = ?, winner_payload = CAST(? AS jsonb),
                updated_at = statement_timestamp()
            FROM locked_groups l WHERE g.select_group_id = l.select_group_id AND g.status = 'PENDING'
            RETURNING g.select_group_id, g.agent_id, g.expected_cache_nonce, g.pending_call_id,
                g.winner_event_key, g.winner_payload
        ), locked_waiters AS MATERIALIZED (
            SELECT w.id FROM pending_event_waiters w JOIN won ON w.select_group_id = won.select_group_id
            ORDER BY w.id FOR UPDATE OF w
        ), removed AS (
            DELETE FROM pending_event_waiters w USING locked_waiters l WHERE w.id = l.id
        )
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
        SELECT agent_id, select_group_id::text, jsonb_build_object(
            'epoch', expected_cache_nonce, 'pendingCallId', pending_call_id,
            'eventKey', winner_event_key, 'payload', winner_payload
        )::text, statement_timestamp() FROM won WHERE agent_id IS NOT NULL
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use {
        it.setString(1, key)
        it.setString(2, key)
        it.setString(3, payload.toString())
        it.executeUpdate()
    }
}

internal fun JdbcTransaction.enqueueChildCompletion(parent: AgentId, child: AgentId, eventKey: String) {
    val jdbc = connection.connection as Connection
    val parentEpoch = jdbc.prepareStatement("SELECT cache_nonce FROM agents WHERE agent_id = ?").use {
        it.setInt(1, parent.value)
        it.executeQuery().use { rows ->
            check(rows.next()) { "Parent $parent disappeared while completing $child." }
            RevertClock(rows.getLong(1))
        }
    }
    enqueueTurnWakeup(parent, TurnControl.Steer(eventKey, parentEpoch, listOf(StableSubagentCompletedEvent(child))))
}

internal fun JdbcTransaction.enqueueTurnWakeup(agent: AgentId, command: TurnControl) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use {
        it.setInt(1, agent.value)
        it.setString(2, command.commandId)
        it.setString(3, TurnControlJson.encodeToString(TurnControl.serializer(), command))
        it.executeUpdate()
    }
}
