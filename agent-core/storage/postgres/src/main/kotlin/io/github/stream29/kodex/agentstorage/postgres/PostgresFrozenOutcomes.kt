package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.eventbus.postgres.visibleEventIds
import io.github.stream29.kodex.eventbus.postgres.visibleFrozenEventSources
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.sql.Connection

internal fun PendingAwait.frozenMarker(): PendingAwait =
    copy(immediateOutcome = null, outcomeFrozen = true)

internal fun PendingRecord.publicPendingRecord(): PendingRecord =
    if (this is PendingAwait && immediateOutcome != null) frozenMarker() else this

internal fun List<PendingRecord>.publicPending(): List<PendingRecord> =
    if (none { it is PendingAwait && it.immediateOutcome != null }) this else map { it.publicPendingRecord() }

/** Copy retained values inside PG, without hydrating history or looking up an event address. */
internal fun Connection.saveFrozenOutcomes(
    agentId: AgentId,
    commitIndex: Long,
    previous: List<PendingRecord>,
    snapshot: Snapshot.PendingTools,
) {
    val priorIndices = previous.withIndex().associate { it.value to it.index }
    val entries = buildJsonArray {
        snapshot.items.forEachIndexed { index, item ->
            if (item !is PendingAwait) return@forEachIndexed
            val outcome = item.immediateOutcome
            val prior = if (item.outcomeFrozen) priorIndices[item] else null
            if (outcome == null && prior == null) return@forEachIndexed
            add(buildJsonObject {
                put("item_index", index)
                if (prior != null) put("prior_index", prior)
                else put("outcome", OpenAiJsonCodec.encodeToJsonElement(EventOutcome.Occurred.serializer(), checkNotNull(outcome)))
            })
        }
    }
    if (entries.isEmpty()) return
    prepareStatement(
        """
        WITH prior AS (
            SELECT id FROM agent_commits
            WHERE agent_id = ? AND commit_index < ? AND commit_type = 'Snapshot.PendingTools'
            ORDER BY commit_index DESC, part_index DESC LIMIT 1
        )
        INSERT INTO agent_frozen_outcomes(commit_id, item_index, outcome, terminal_environments)
        SELECT dst.id, e.item_index, COALESCE(e.outcome, f.outcome),
            CASE WHEN e.prior_index IS NOT NULL THEN f.terminal_environments ELSE COALESCE((
                SELECT jsonb_object_agg(p.event_id, p.terminal_environment_id)
                FROM jsonb_array_elements_text(dst.payload->'items'->e.item_index->'arguments'->'event_ids') t(id)
                JOIN pending_events p ON p.event_id = t.id AND p.tenant_id = a.tenant_id
                WHERE t.id LIKE 'terminal:%' AND p.terminal_environment_id IS NOT NULL
            ), '{}'::jsonb) END
        FROM agent_commits dst
        JOIN agents a ON a.agent_id = dst.agent_id
        CROSS JOIN jsonb_to_recordset(?::jsonb) AS e(item_index integer, prior_index integer, outcome jsonb)
        LEFT JOIN agent_frozen_outcomes f ON f.commit_id = (SELECT id FROM prior) AND f.item_index = e.prior_index
        WHERE dst.agent_id = ? AND dst.commit_index = ? AND dst.commit_type = 'Snapshot.PendingTools'
          AND (e.outcome IS NOT NULL OR f.outcome IS NOT NULL)
        """.trimIndent(),
    ).use {
        it.setInt(1, agentId.value)
        it.setLong(2, commitIndex)
        it.setString(3, entries.toString())
        it.setInt(4, agentId.value)
        it.setLong(5, commitIndex)
        it.executeUpdate()
    }
}

/** A live, authorized wait is absent: the caller may resolve it from a wakeup or interrupt it. */
internal fun Connection.reviewedAwaitOutcomes(
    agentId: AgentId,
    pending: List<PendingRecord>,
    waits: List<PendingAwaitRecord>,
    visible: Set<String>,
): Map<String, EventOutcome> {
    val results = mutableMapOf<String, EventOutcome>()
    val indices = pending.withIndex().associate { it.value to it.index }
    val frozen = mutableMapOf<Int, PendingAwait>()
    for (wait in waits) {
        val targets = wait.targets()
        if (wait is PendingAwait && wait.outcomeFrozen) {
            // Missing private rows are terminal too. Never fall back to a reusable event ID.
            results[wait.callId] = EventOutcome.Retired(targets.firstOrNull().orEmpty(), "Event unavailable.")
            frozen[indices.getValue(wait)] = wait
        } else {
            val denied = targets.firstOrNull { it !in visible } ?: continue
            results[wait.callId] = EventOutcome.Retired(denied, "Event unavailable.")
        }
    }
    if (frozen.isEmpty()) return results
    val recipient = activeAgentOwner(agentId, lock = false) ?: return results
    val proofs = mutableMapOf<Int, List<Pair<String, String?>>>()
    val bodies = mutableMapOf<Int, String>()
    val items = createArrayOf("integer", frozen.keys.toTypedArray())
    try {
        prepareStatement(
            """
            SELECT item_index, outcome, terminal_environments FROM agent_frozen_outcomes
            WHERE commit_id = (
                SELECT id FROM agent_commits WHERE agent_id = ? AND commit_type = 'Snapshot.PendingTools'
                ORDER BY commit_index DESC, part_index DESC LIMIT 1
            ) AND item_index = ANY(?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.setArray(2, items)
            stmt.executeQuery().use { rows ->
                while (rows.next()) {
                    val index = rows.getInt(1)
                    val environments = OpenAiJsonCodec.parseToJsonElement(rows.getString(3)).jsonObject
                    proofs[index] = frozen.getValue(index).targets().map { id ->
                        id to (environments[id] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    }
                    bodies[index] = rows.getString(2)
                }
            }
        }
    } finally {
        items.free()
    }
    val approved = visibleFrozenEventSources(proofs.values.flatten().toSet(), recipient)
    for ((index, sources) in proofs) {
        if (!approved.containsAll(sources)) continue
        val wait = frozen.getValue(index)
        val outcome = OpenAiJsonCodec.decodeFromString(EventOutcome.Occurred.serializer(), bodies.getValue(index))
        if (outcome.eventId in wait.targets()) results[wait.callId] = outcome
    }
    return results
}

internal fun Connection.visibleToRecipient(agentId: AgentId, ids: Collection<String>): Set<String> {
    if (ids.isEmpty()) return emptySet()
    val recipient = activeAgentOwner(agentId, lock = false) ?: return emptySet()
    return visibleEventIds(ids, recipient)
}
