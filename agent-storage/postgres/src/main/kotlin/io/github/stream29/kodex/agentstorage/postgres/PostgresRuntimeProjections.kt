package io.github.stream29.kodex.agentstorage.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchUpsert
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

/** Raw row read from [PendingAskUserDeliveriesTable] so JSON decoding runs outside transactions. */
public data class RawPendingAskUserDeliveryRow(
    public val agentId: Int,
    public val answerJson: String,
)

private data class IndexedAskUserAnswerRow(
    val entryOrder: Int,
    val entry: AskUserEntry,
    val answerJson: String,
)

internal fun encodeAskUserEntryJson(entry: AskUserEntry): String =
    OpenAiJsonCodec.encodeToString(AskUserEntry.serializer(), entry)

public fun decodePendingAskUserDeliveryRows(rows: List<RawPendingAskUserDeliveryRow>): List<UndeliveredAskUserAnswer> {
    if (rows.isEmpty()) return emptyList()
    return rows.map { row ->
        UndeliveredAskUserAnswer(
            agentId = AgentId(row.agentId),
            entry = OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), row.answerJson),
        )
    }
}

private fun UnstableSnapshot.extractEarliestArmedDeadline(
    ownerAgentId: AgentId,
    snapshotCommitIndex: Int,
): StoredAgentAwaitDeadline? = events.asSequence()
    .filterIsInstance<PendingAwait>()
    .filter { it.armedForAgentId == ownerAgentId }
    .mapNotNull { pending ->
        pending.timeoutAt?.let { timeoutAt ->
            StoredAgentAwaitDeadline(
                agentId = ownerAgentId,
                snapshotCommitIndex = snapshotCommitIndex,
                callId = pending.callId,
                deadline = timeoutAt,
            )
        }
    }
    .minWithOrNull(compareBy<StoredAgentAwaitDeadline> { it.deadline }.thenBy { it.callId })

/**
 * Incrementally maintains [PendingAskUserDeliveriesTable] for [sqlAgentId] during `commit` / `commitIfAt`.
 *
 * Called ONLY when the committed batch contains an [AskUserSnapshot] or [StableAskUserEvent].
 */
internal fun JdbcTransaction.syncAskUserDeliveriesOnCommit(
    sqlAgentId: Int,
    commitIndex: Int,
    askSnapshot: AskUserSnapshot?,
    askEvent: StableAskUserEvent?,
) {
    if (askSnapshot == null) {
        if (askEvent != null) {
            PendingAskUserDeliveriesTable.deleteWhere {
                (agentId eq sqlAgentId) and (askId eq askEvent.askId.value)
            }
        }
        return
    }
    applyAskUserSnapshotToProjection(
        sqlAgentId = sqlAgentId,
        snapshotCommitIndex = commitIndex,
        snapshot = askSnapshot,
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

private fun JdbcTransaction.applyAskUserSnapshotToProjection(
    sqlAgentId: Int,
    snapshotCommitIndex: Int,
    snapshot: AskUserSnapshot,
) {
    val answered = ArrayList<IndexedAskUserAnswerRow>()
    for ((idx, entry) in snapshot.entries.withIndex()) {
        if (entry.answer != null) {
            answered.add(
                IndexedAskUserAnswerRow(
                    entryOrder = idx,
                    entry = entry,
                    answerJson = encodeAskUserEntryJson(entry),
                ),
            )
        }
    }
    if (answered.isEmpty()) {
        PendingAskUserDeliveriesTable.deleteWhere { agentId eq sqlAgentId }
        return
    }

    val deliveredAskIds = queryDeliveredAskIdsForAgent(sqlAgentId)
    val undelivered = if (deliveredAskIds.isEmpty()) {
        answered
    } else {
        answered.filter { it.entry.askId !in deliveredAskIds }
    }

    if (undelivered.isEmpty()) {
        PendingAskUserDeliveriesTable.deleteWhere { agentId eq sqlAgentId }
        return
    }

    val keepAskIds = undelivered.map { it.entry.askId.value }
    PendingAskUserDeliveriesTable.deleteWhere {
        (agentId eq sqlAgentId) and (askId notInList keepAskIds)
    }
    PendingAskUserDeliveriesTable.batchUpsert(
        undelivered,
        PendingAskUserDeliveriesTable.agentId,
        PendingAskUserDeliveriesTable.askId,
        shouldReturnGeneratedValues = false,
    ) { item ->
        this[PendingAskUserDeliveriesTable.agentId] = sqlAgentId
        this[PendingAskUserDeliveriesTable.askId] = item.entry.askId.value
        this[PendingAskUserDeliveriesTable.answerJson] = item.answerJson
        this[PendingAskUserDeliveriesTable.snapshotCommitIndex] = snapshotCommitIndex
        this[PendingAskUserDeliveriesTable.entryOrder] = item.entryOrder
    }
}

private fun JdbcTransaction.queryDeliveredAskIdsForAgent(sqlAgentId: Int): Set<AskId> {
    val payloads = AgentCommitsTable
        .select(AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.type eq AgentCommitType.EventAskUser.wireName)
        }
        .map { it[AgentCommitsTable.payloadJson] }
    if (payloads.isEmpty()) return emptySet()
    val delivered = HashSet<AskId>(payloads.size)
    for (payload in payloads) {
        val decoded = decodeAskUserEventSafely(sqlAgentId, payload) ?: continue
        delivered.add(decoded.askId)
    }
    return delivered
}

/** Recomputes [PendingAskUserDeliveriesTable] for [agentId] from `agent_commits` (used on revert and fork). */
public fun JdbcTransaction.recomputeAskUserDeliveries(agentId: AgentId) {
    val sqlAgentId = agentId.value
    val latestRow = AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()

    if (latestRow == null) {
        PendingAskUserDeliveriesTable.deleteWhere { PendingAskUserDeliveriesTable.agentId eq sqlAgentId }
        return
    }
    val snapshotIndex = latestRow[AgentCommitsTable.commitIndex]
    val snapshot = decodeAskUserSnapshotSafely(sqlAgentId, snapshotIndex, latestRow[AgentCommitsTable.payloadJson])
    if (snapshot == null) {
        PendingAskUserDeliveriesTable.deleteWhere { PendingAskUserDeliveriesTable.agentId eq sqlAgentId }
        return
    }
    applyAskUserSnapshotToProjection(
        sqlAgentId = sqlAgentId,
        snapshotCommitIndex = snapshotIndex,
        snapshot = snapshot,
    )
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

/** Backfills [PendingAskUserDeliveriesTable] across all agents from `agent_commits` (schema upgrade / SQLite import). */
public fun JdbcTransaction.recomputeAllAskUserDeliveries() {
    PendingAskUserDeliveriesTable.deleteAll()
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
                    (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName)
            }
            .orderBy(
                AgentCommitsTable.agentId to SortOrder.ASC,
                AgentCommitsTable.commitIndex to SortOrder.DESC,
            )
            .limit(256)
            .toList()
        for (row in rows) {
            val sqlAgentId = row[AgentCommitsTable.agentId]
            val snapshotIndex = row[AgentCommitsTable.commitIndex]
            val snapshot = decodeAskUserSnapshotSafely(sqlAgentId, snapshotIndex, row[AgentCommitsTable.payloadJson])
                ?: continue
            applyAskUserSnapshotToProjection(
                sqlAgentId = sqlAgentId,
                snapshotCommitIndex = snapshotIndex,
                snapshot = snapshot,
            )
        }
        if (rows.size < 256) break
        afterAgentId = rows.last()[AgentCommitsTable.agentId]
    }
}

/** Backfills [AgentAwaitDeadlinesTable] across all agents from `agent_commits` (schema upgrade / SQLite import). */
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

/** Queries up to [limit] undelivered `ask_user` rows across all agents in a single indexed SELECT. */
public fun JdbcTransaction.queryPendingAskUserDeliveries(limit: Int): List<RawPendingAskUserDeliveryRow> {
    if (limit <= 0) return emptyList()
    return PendingAskUserDeliveriesTable
        .select(
            PendingAskUserDeliveriesTable.agentId,
            PendingAskUserDeliveriesTable.answerJson,
        )
        .orderBy(
            PendingAskUserDeliveriesTable.agentId to SortOrder.ASC,
            PendingAskUserDeliveriesTable.entryOrder to SortOrder.ASC,
            PendingAskUserDeliveriesTable.askId to SortOrder.ASC,
        )
        .limit(limit)
        .map { row ->
            RawPendingAskUserDeliveryRow(
                agentId = row[PendingAskUserDeliveriesTable.agentId],
                answerJson = row[PendingAskUserDeliveriesTable.answerJson],
            )
        }
}

/** Queries all undelivered `ask_user` rows for one [sqlAgentId] in a single indexed SELECT. */
public fun JdbcTransaction.queryPendingAskUserDeliveriesForAgent(sqlAgentId: Int): List<RawPendingAskUserDeliveryRow> =
    PendingAskUserDeliveriesTable
        .select(
            PendingAskUserDeliveriesTable.agentId,
            PendingAskUserDeliveriesTable.answerJson,
        )
        .where { PendingAskUserDeliveriesTable.agentId eq sqlAgentId }
        .orderBy(
            PendingAskUserDeliveriesTable.entryOrder to SortOrder.ASC,
            PendingAskUserDeliveriesTable.askId to SortOrder.ASC,
        )
        .map { row ->
            RawPendingAskUserDeliveryRow(
                agentId = row[PendingAskUserDeliveriesTable.agentId],
                answerJson = row[PendingAskUserDeliveriesTable.answerJson],
            )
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

private fun decodeAskUserSnapshotSafely(
    sqlAgentId: Int,
    commitIndex: Int,
    payloadJson: String,
): AskUserSnapshot? = try {
    AgentCommitType.AskUserSnapshot.decodePayloadJson(payloadJson, OpenAiJsonCodec) as AskUserSnapshot
} catch (error: SerializationException) {
    projectionLogger.warn(error) { "Skipping malformed ask_user_snapshot for Agent $sqlAgentId at index $commitIndex." }
    null
} catch (error: IllegalArgumentException) {
    projectionLogger.warn(error) { "Skipping invalid ask_user_snapshot for Agent $sqlAgentId at index $commitIndex." }
    null
}

private fun decodeAskUserEventSafely(
    sqlAgentId: Int,
    payloadJson: String,
): StableAskUserEvent? = try {
    AgentCommitType.EventAskUser.decodePayloadJson(payloadJson, OpenAiJsonCodec) as StableAskUserEvent
} catch (error: SerializationException) {
    projectionLogger.warn(error) { "Skipping malformed event_ask_user for Agent $sqlAgentId." }
    null
} catch (error: IllegalArgumentException) {
    projectionLogger.warn(error) { "Skipping invalid event_ask_user for Agent $sqlAgentId." }
    null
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
