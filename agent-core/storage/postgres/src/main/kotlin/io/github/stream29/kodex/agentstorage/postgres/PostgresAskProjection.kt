package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventbus.postgres.LockedAgentMetadata
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.eventbus.postgres.insertWakeupOutboxInTx
import io.github.stream29.kodex.eventbus.contract.ownerEventCommandId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.time.Instant

/** SQL fragments use trusted aliases/expressions, never request input. */
public fun pendingAskSql(agent: String, through: String = "2147483647"): String =
    pendingAskSql(agent, through, askPredicate = "TRUE")

// JSONB rejects escaped NUL; first encode escaped backslashes so only actual escaped
// NULs are replaced. We only inspect IDs and nulls, never use the altered strings.
private fun pendingAskSql(agent: String, through: String, askPredicate: String): String = """
    EXISTS (
        SELECT 1 FROM (
            SELECT c.payload_json FROM agent_commits c
            WHERE c.agent_id = $agent AND c.type = 'ask_user_snapshot' AND c.commit_index <= ($through)
            ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
        ) latest
        CROSS JOIN LATERAL jsonb_array_elements(
            replace(replace(latest.payload_json, $$\\$$, $$\u005c$$), $$\u0000$$, $$\ufffd$$)::jsonb
        ) AS ask(entry)
        WHERE NULLIF(ask.entry->'answer', 'null'::jsonb) IS NULL
          AND NULLIF(ask.entry->'cancelled', 'null'::jsonb) IS NULL
          AND $askPredicate
    )
""".trimIndent()

/** One statement pins the current parent relation, epoch and latest Ask snapshot together. */
internal fun Connection.isPendingSubagentAsk(parent: AgentId, event: StableSubagentAskEvent): Boolean =
    prepareStatement(
        """
        SELECT 1
        FROM agents child
        WHERE child.agent_id = ? AND child.parent_agent_id = ? AND child.revert_clock = ?
          AND ${pendingAskSql("child.agent_id", "2147483647", "(ask.entry->>'ask_id')::bigint = ?")}
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, event.childAgentId.value)
        stmt.setInt(2, parent.value)
        stmt.setLong(3, event.expectedEpoch.value)
        stmt.setLong(4, event.askId.value)
        stmt.executeQuery().use { it.next() }
    }

/** Keep source identity in sync with the v12 -> v13 maintenance backfill. */
internal fun JdbcTransaction.enqueueSubagentAskInTx(
    schema: String,
    child: LockedAgentMetadata,
    askId: AskId,
    epoch: RevertClock,
    timestamp: Instant,
) {
    val parent = child.parentAgentId ?: return
    val event = StableSubagentAskEvent(child.agentId, askId, epoch)
    val source = "subagent-ask:${child.agentId}:${epoch.value}:$askId"
    insertWakeupOutboxInTx(
        schema = schema,
        agentId = parent,
        command = TurnControl.Steer(
            commandId = ownerEventCommandId(source, parent),
            events = listOf(event),
            sourceEventId = source,
            ownerAgentId = parent,
        ),
        createdAt = timestamp,
    )
}
