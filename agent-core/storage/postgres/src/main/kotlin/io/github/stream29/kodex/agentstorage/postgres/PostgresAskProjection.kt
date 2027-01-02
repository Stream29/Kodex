package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventing.router.DirectWakeup
import io.github.stream29.kodex.eventbus.postgres.LockedAgentMetadata
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.agentturn.contract.TurnControl
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.time.Instant

/** SQL fragments use trusted aliases/expressions, never request input. */
public fun pendingAskEntryPredicateSql(entry: String): String =
    "NULLIF($entry->'answer', 'null'::jsonb) IS NULL"

/** SQL fragments use trusted aliases/expressions, never request input. */
public fun pendingAskSql(agent: String, through: String = "9223372036854775807"): String =
    pendingAskSql(agent, through, askPredicate = "TRUE")

private fun pendingAskSql(agent: String, through: String, askPredicate: String): String = """
    EXISTS (
        SELECT 1 FROM (
            SELECT c.payload FROM agent_commits c
            WHERE c.agent_id = $agent AND c.commit_type = 'Snapshot.AskUser' AND c.commit_index <= ($through)
            ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
        ) latest
        CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(latest.payload->'entries') AS ask(entry)
        WHERE ${pendingAskEntryPredicateSql("ask.entry")}
          AND $askPredicate
    )
""".trimIndent()

/** Expand the latest snapshot once per requested agent; only pending request keys cross JDBC. */
public fun Connection.findPendingAsks(requests: Collection<Pair<AgentId, AskId>>): Set<Pair<AgentId, AskId>> {
    val keys = requests.distinct()
    if (keys.isEmpty()) return emptySet()
    val agents = createArrayOf("integer", keys.map { it.first.value }.toTypedArray())
    try {
        val asks = createArrayOf("bigint", keys.map { it.second.value }.toTypedArray())
        try {
            return prepareStatement(
                """
                WITH req(agent_id, ask_id) AS (SELECT * FROM ROWS FROM (pg_catalog.unnest(?::integer[]), pg_catalog.unnest(?::bigint[]))),
                pending AS MATERIALIZED (
                    SELECT a.agent_id, (ask.entry->>'ask_id')::bigint AS ask_id
                    FROM (SELECT DISTINCT agent_id FROM req) a
                    CROSS JOIN LATERAL (
                        SELECT c.payload FROM agent_commits c
                        WHERE c.agent_id = a.agent_id AND c.commit_type = 'Snapshot.AskUser'
                        ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
                    ) latest
                    CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(latest.payload->'entries') AS ask(entry)
                    WHERE ${pendingAskEntryPredicateSql("ask.entry")}
                )
                SELECT agent_id, ask_id FROM req JOIN pending USING (agent_id, ask_id)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setArray(1, agents)
                stmt.setArray(2, asks)
                stmt.executeQuery().use { rows ->
                    buildSet {
                        while (rows.next()) add(AgentId(rows.getInt(1)) to AskId(rows.getLong(2)))
                    }
                }
            }
        } finally {
            asks.free()
        }
    } finally {
        agents.free()
    }
}

/** One statement pins the current parent relation, revert clock and latest Ask snapshot together. */
internal fun Connection.isPendingSubagentAsk(parent: AgentId, event: StableSubagentAskEvent): Boolean =
    prepareStatement(
        """
        SELECT 1
        FROM agents child
        WHERE child.agent_id = ? AND child.parent_agent_id = ? AND child.revert_clock = ?
          AND ${pendingAskSql("child.agent_id", "9223372036854775807", "(ask.entry->>'ask_id')::bigint = ?")}
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, event.childAgentId.value)
        stmt.setInt(2, parent.value)
        stmt.setLong(3, event.childRevertClock.value)
        stmt.setLong(4, event.askId.value)
        stmt.executeQuery().use { it.next() }
    }

/** Keep source identity in sync with the v12 -> v13 maintenance backfill. */
internal fun subagentAskWakeup(
    child: LockedAgentMetadata,
    askId: AskId,
    childRevertClock: RevertClock,
    timestamp: Instant,
): DirectWakeup? {
    val parent = child.parentAgentId ?: return null
    val event = StableSubagentAskEvent(child.agentId, askId, childRevertClock)
    val source = "subagent-ask:${child.agentId}:${childRevertClock.value}:$askId"
    return DirectWakeup(
        agentId = parent,
        command = TurnControl.Steer(
            commandId = source,
            events = listOf(event),
            sourceEventId = source,
            ownerAgentId = parent,
        ),
        createdAt = timestamp,
    )
}

internal fun JdbcTransaction.enqueueSubagentAskInTx(
    child: LockedAgentMetadata,
    askId: AskId,
    childRevertClock: RevertClock,
    timestamp: Instant,
) {
    val wakeup = subagentAskWakeup(child, askId, childRevertClock, timestamp) ?: return
    PostgresEventLedger(this).enqueueDirectWakeup(wakeup.agentId, wakeup.command, wakeup.createdAt)
}
