package io.github.stream29.kodex.agentstorage.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.earliestArmedAwait
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.upsert
import kotlin.time.Instant

private val projectionLogger = KotlinLogging.logger {}

/** Projected armed `await_event` deadline row stored in [AgentAwaitDeadlinesTable]. */
public data class StoredAgentAwaitDeadline(
    public val agentId: AgentId,
    public val snapshotCommitIndex: Int,
    public val callId: String,
    public val deadline: Instant,
)

private fun UnstableSnapshot.extractEarliestArmedDeadline(
    ownerAgentId: AgentId,
    snapshotCommitIndex: Int,
): StoredAgentAwaitDeadline? = earliestArmedAwait(ownerAgentId)?.let { pending ->
    StoredAgentAwaitDeadline(
        agentId = ownerAgentId,
        snapshotCommitIndex = snapshotCommitIndex,
        callId = pending.callId,
        deadline = checkNotNull(pending.timeoutAt),
    )
}

/**
 * Updates or deletes [AgentAwaitDeadlinesTable] for [agentId] directly from the in-memory [snapshot]
 * without re-querying `agent_commits` or re-parsing JSON.
 */
internal fun JdbcTransaction.syncAwaitDeadlineFromSnapshot(
    agentId: AgentId,
    commitIndex: Int,
    snapshot: UnstableSnapshot,
) {
    val earliest = snapshot.extractEarliestArmedDeadline(agentId, commitIndex)
    applyAwaitDeadlineToProjection(agentId.value, earliest)
}

private fun JdbcTransaction.applyAwaitDeadlineToProjection(
    sqlAgentId: Int,
    earliest: StoredAgentAwaitDeadline?,
) {
    if (earliest == null) {
        AgentAwaitDeadlinesTable.deleteWhere { AgentAwaitDeadlinesTable.agentId eq sqlAgentId }
    } else {
        AgentAwaitDeadlinesTable.upsert(AgentAwaitDeadlinesTable.agentId) {
            it[agentId] = sqlAgentId
            it[snapshotCommitIndex] = earliest.snapshotCommitIndex
            it[callId] = earliest.callId
            it[deadline] = earliest.deadline
        }
    }
}

/** Recomputes [AgentAwaitDeadlinesTable] for [agentId] from `agent_commits` (used on revert and fork). */
public fun JdbcTransaction.recomputeAwaitDeadline(agentId: AgentId) {
    val sqlAgentId = agentId.value
    val latestRow = AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()

    if (latestRow == null) {
        AgentAwaitDeadlinesTable.deleteWhere { AgentAwaitDeadlinesTable.agentId eq sqlAgentId }
        return
    }
    val snapshotIndex = latestRow[AgentCommitsTable.commitIndex]
    val snapshot = decodeUnstableSnapshotSafely(agentId, snapshotIndex, latestRow[AgentCommitsTable.payloadJson])
    val earliest = snapshot?.extractEarliestArmedDeadline(agentId, snapshotIndex)
    applyAwaitDeadlineToProjection(sqlAgentId, earliest)
}

/** Backfills [AgentAwaitDeadlinesTable] across all agents from `agent_commits` (schema upgrade). */
public fun JdbcTransaction.recomputeAllAwaitDeadlines() {
    AgentAwaitDeadlinesTable.deleteAll()
    var afterAgentId = -1
    while (true) {
        val rows = AgentCommitsTable
            .select(
                AgentCommitsTable.agentId,
                AgentCommitsTable.commitIndex,
                AgentCommitsTable.payloadJson,
            )
            .withDistinctOn(AgentCommitsTable.agentId)
            .where {
                (AgentCommitsTable.agentId greater afterAgentId) and
                    (AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName)
            }
            .orderBy(
                AgentCommitsTable.agentId to SortOrder.ASC,
                AgentCommitsTable.commitIndex to SortOrder.DESC,
            )
            .limit(256)
            .toList()
        for (row in rows) {
            val agentId = AgentId(row[AgentCommitsTable.agentId])
            val snapshotIndex = row[AgentCommitsTable.commitIndex]
            val snapshot = decodeUnstableSnapshotSafely(agentId, snapshotIndex, row[AgentCommitsTable.payloadJson])
                ?: continue
            val earliest = snapshot.extractEarliestArmedDeadline(agentId, snapshotIndex) ?: continue
            applyAwaitDeadlineToProjection(agentId.value, earliest)
        }
        if (rows.size < 256) break
        afterAgentId = rows.last()[AgentCommitsTable.agentId]
    }
}

/** Queries all active armed `await_event` deadlines in a single indexed SELECT. */
public fun JdbcTransaction.queryAllAgentAwaitDeadlines(): List<StoredAgentAwaitDeadline> =
    AgentAwaitDeadlinesTable
        .select(
            AgentAwaitDeadlinesTable.agentId,
            AgentAwaitDeadlinesTable.snapshotCommitIndex,
            AgentAwaitDeadlinesTable.callId,
            AgentAwaitDeadlinesTable.deadline,
        )
        .orderBy(
            AgentAwaitDeadlinesTable.deadline to SortOrder.ASC,
            AgentAwaitDeadlinesTable.agentId to SortOrder.ASC,
        )
        .map { row ->
            StoredAgentAwaitDeadline(
                agentId = AgentId(row[AgentAwaitDeadlinesTable.agentId]),
                snapshotCommitIndex = row[AgentAwaitDeadlinesTable.snapshotCommitIndex],
                callId = row[AgentAwaitDeadlinesTable.callId],
                deadline = row[AgentAwaitDeadlinesTable.deadline],
            )
        }

/** Queries the active armed `await_event` deadline for [agentId] in a single PK SELECT, or `null`. */
public fun JdbcTransaction.queryAgentAwaitDeadline(agentId: AgentId): StoredAgentAwaitDeadline? =
    AgentAwaitDeadlinesTable
        .select(
            AgentAwaitDeadlinesTable.agentId,
            AgentAwaitDeadlinesTable.snapshotCommitIndex,
            AgentAwaitDeadlinesTable.callId,
            AgentAwaitDeadlinesTable.deadline,
        )
        .where { AgentAwaitDeadlinesTable.agentId eq agentId.value }
        .limit(1)
        .singleOrNull()
        ?.let { row ->
            StoredAgentAwaitDeadline(
                agentId = AgentId(row[AgentAwaitDeadlinesTable.agentId]),
                snapshotCommitIndex = row[AgentAwaitDeadlinesTable.snapshotCommitIndex],
                callId = row[AgentAwaitDeadlinesTable.callId],
                deadline = row[AgentAwaitDeadlinesTable.deadline],
            )
        }

private fun decodeUnstableSnapshotSafely(
    agentId: AgentId,
    commitIndex: Int,
    payloadJson: String,
): UnstableSnapshot? = try {
    AgentCommitType.UnstableSnapshot.decodePayloadJson(payloadJson, OpenAiJsonCodec) as UnstableSnapshot
} catch (error: SerializationException) {
    projectionLogger.warn(error) { "Skipping malformed unstable_snapshot for Agent $agentId at index $commitIndex." }
    null
} catch (error: IllegalArgumentException) {
    projectionLogger.warn(error) { "Skipping invalid unstable_snapshot for Agent $agentId at index $commitIndex." }
    null
}
