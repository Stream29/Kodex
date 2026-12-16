package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readAgentName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.recomputeAgentExecution
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.between
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Instant

private val forkSnapshotTypes = listOf(
    AgentCommitType.SettingsSnapshot.wireName,
    AgentCommitType.AskUserSnapshot.wireName,
    AgentCommitType.UnstableSnapshot.wireName,
)

private val forkExcludedTypes =
    (AgentCommitType.ContinuationTypes + AgentCommitType.EventSubagentCreated).map { it.wireName }

internal data class AgentForkTxOutcome(
    val targetAgent: AgentId,
    val settings: KodexAgentSettings,
    val groupChanges: Set<AgentCwd>,
)

internal fun JdbcTransaction.executeAgentForkInTransaction(
    sourceAgentId: AgentId,
    remoteRunning: Boolean,
    untilExclusive: Int?,
    expectedRevertClock: RevertClock?,
): AgentForkTxOutcome? {
    // Level 1 -> Level 2: shared session-tree lock before locking source agent row.
    val preRoot = lookupRootAgentId(sourceAgentId) ?: return null
    acquireSessionTreeSharedLock(preRoot)
    val lockedSource = lockAgentsAscending(mapOf(sourceAgentId to RowLockMode.Update))[sourceAgentId] ?: return null
    if (lockedSource.rootAgentId != preRoot) {
        throw LockOrderDriftException("Fork source $sourceAgentId root drifted from $preRoot to ${lockedSource.rootAgentId}.")
    }
    val sourceRevertClock = lockedSource.revertClock
    if (expectedRevertClock != null && sourceRevertClock != expectedRevertClock) {
        throw RevertClockMismatchException(expectedRevertClock, sourceRevertClock)
    }
    if (remoteRunning) throw AgentForkRejected.Running()

    val maxIdxExpr = AgentCommitsTable.commitIndex.max()
    val source = sourceAgentId.value
    val latest = AgentCommitsTable
        .select(maxIdxExpr)
        .where { AgentCommitsTable.agentId eq source }
        .singleOrNull()
        ?.get(maxIdxExpr)
    if (latest == null) throw AgentForkRejected.Uninitialized()
    if (untilExclusive != null && (untilExclusive <= 0 || untilExclusive - 1 > latest)) {
        throw AgentForkRejected.Boundary()
    }
    val last = untilExclusive?.minus(1) ?: latest

    val settingsType = AgentCommitType.SettingsSnapshot.wireName
    val hasInitSettings = AgentCommitsTable
        .select(intLiteral(1))
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type eq settingsType) and
                (AgentCommitsTable.commitIndex eq 0)
        }
        .limit(1)
        .firstOrNull() != null
    if (!hasInitSettings) throw AgentForkRejected.Uninitialized()

    val payload = AgentCommitsTable
        .select(AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type eq settingsType) and
                (AgentCommitsTable.commitIndex lessEq last)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .single()[AgentCommitsTable.payloadJson]

    val checkpointTypes = AgentCommitType.CompactionCheckpointTypes.map { it.wireName }
    // A switch boundary can cover an earlier prefix and still require the original history
    // for readback. It also cannot replace the preceding execution state.
    val checkpoint = AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.type)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type inList checkpointTypes) and
                (AgentCommitsTable.commitIndex lessEq last)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.takeUnless { it[AgentCommitsTable.type] == AgentCommitType.SwitchBoundary.wireName }
        ?.get(AgentCommitsTable.commitIndex) ?: 0

    val settings = AgentCommitType.SettingsSnapshot.decodePayloadJson(payload) as KodexAgentSettings
    val sourceTitle = if (checkNotNull(get(sourceAgentId)).parentAgentId == null) {
        readRootName(sourceAgentId)?.trim() ?: "Session $sourceAgentId"
    } else {
        readAgentName(sourceAgentId)?.trim() ?: "Agent #$sourceAgentId"
    }
    val targetAgent = createRoot(settings.cwd, settings.runner.providerConfig, sessionName = "[fork] $sourceTitle")
    val target = targetAgent.value
    val rangeFilter: Op<Boolean> = (AgentCommitsTable.agentId eq source) and
        ((AgentCommitsTable.commitIndex eq 0) or AgentCommitsTable.commitIndex.between(checkpoint, last))
    copyForkRangeLocked(target, rangeFilter)
    if (checkpoint > 0) carryForkSnapshotsLocked(source, target, checkpoint)
    seedForkAskClock(target)
    invalidateForkContinuationLocked(target, rangeFilter)
    recomputeAgentExecution(targetAgent, isRoot = true)
    return AgentForkTxOutcome(
        targetAgent = targetAgent,
        settings = settings,
        groupChanges = setOf(settings.cwd),
    )
}

private fun JdbcTransaction.seedForkAskClock(target: Int) {
    val jdbc = connection.connection as java.sql.Connection
    jdbc.prepareStatement(
        """
        UPDATE agents SET ask_clock = (
            SELECT COALESCE(MAX((entry->>'ask_id')::bigint), 0)
            FROM agent_commits c CROSS JOIN LATERAL jsonb_array_elements(
                CASE WHEN c.type = 'ask_user_snapshot' THEN c.payload_json::jsonb ELSE '[]'::jsonb END
            ) entry
            WHERE c.agent_id = ? AND c.type = 'ask_user_snapshot'
        ) WHERE agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, target)
        stmt.setInt(2, target)
        check(stmt.executeUpdate() == 1)
    }
}

private fun JdbcTransaction.copyForkRangeLocked(target: Int, rangeCondition: Op<Boolean>) {
    val awaitPos = CustomFunction(
        "strpos",
        IntegerColumnType(),
        AgentCommitsTable.payloadJson,
        stringLiteral("\"await_event\""),
    )
    val terminalAwaitPos = CustomFunction(
        "strpos",
        IntegerColumnType(),
        AgentCommitsTable.payloadJson,
        stringLiteral("\"spawn_terminal_await\""),
    )
    val spawnTerminalPos = CustomFunction(
        "strpos",
        IntegerColumnType(),
        AgentCommitsTable.payloadJson,
        stringLiteral("\"spawn_terminal\""),
    )
    val rewriteSnapshot = (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName) or
        ((AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName) and
            ((awaitPos greater 0) or (terminalAwaitPos greater 0) or (spawnTerminalPos greater 0)))

    // PostgreSQL allocates a new surrogate id; the logical position and payload stay intact.
    AgentCommitsTable.insert(
        AgentCommitsTable.select(
            intLiteral(target),
            AgentCommitsTable.commitIndex,
            AgentCommitsTable.ordinal,
            AgentCommitsTable.type,
            AgentCommitsTable.createdAt,
            AgentCommitsTable.payloadJson,
        ).where {
            rangeCondition and
                not(AgentCommitsTable.type inList forkExcludedTypes) and
                not(rewriteSnapshot)
        },
        columns = listOf(
            AgentCommitsTable.agentId,
            AgentCommitsTable.commitIndex,
            AgentCommitsTable.ordinal,
            AgentCommitsTable.type,
            AgentCommitsTable.createdAt,
            AgentCommitsTable.payloadJson,
        ),
    )

    val rewrittenRows = AgentCommitsTable
        .select(
            AgentCommitsTable.commitIndex,
            AgentCommitsTable.ordinal,
            AgentCommitsTable.type,
            AgentCommitsTable.createdAt,
            AgentCommitsTable.payloadJson,
        )
        .where { rangeCondition and rewriteSnapshot }
        .toList()
    if (rewrittenRows.isNotEmpty()) {
        AgentCommitsTable.batchInsert(rewrittenRows, shouldReturnGeneratedValues = false) { row ->
            val wireType = row[AgentCommitsTable.type]
            this[AgentCommitsTable.agentId] = target
            this[AgentCommitsTable.commitIndex] = row[AgentCommitsTable.commitIndex]
            this[AgentCommitsTable.ordinal] = row[AgentCommitsTable.ordinal]
            this[AgentCommitsTable.type] = wireType
            this[AgentCommitsTable.createdAt] = row[AgentCommitsTable.createdAt]
            this[AgentCommitsTable.payloadJson] = isolateForkSnapshot(wireType, row[AgentCommitsTable.payloadJson])
        }
    }
}

private fun JdbcTransaction.carryForkSnapshotsLocked(source: Int, target: Int, checkpoint: Int) {
    val checkpointTypes = AgentCommitType.CompactionCheckpointTypes.map { it.wireName }
    val checkpointCreatedAt = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type inList checkpointTypes) and
                (AgentCommitsTable.commitIndex eq checkpoint)
        }
        .orderBy(AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt) ?: error("Missing fork checkpoint at $checkpoint.")
    val existingAtCheckpoint = AgentCommitsTable
        .select(AgentCommitsTable.type)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.commitIndex eq checkpoint) and
                (AgentCommitsTable.type inList forkSnapshotTypes)
        }
        .mapTo(HashSet()) { it[AgentCommitsTable.type] }

    var lastOrdinal = forkLastOrdinal(source, checkpoint)
    for (wireType in forkSnapshotTypes) {
        if (wireType in existingAtCheckpoint) continue
        val priorPayload = AgentCommitsTable
            .select(AgentCommitsTable.payloadJson)
            .where {
                (AgentCommitsTable.agentId eq source) and
                    (AgentCommitsTable.type eq wireType) and
                    (AgentCommitsTable.commitIndex less checkpoint)
            }
            .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.get(AgentCommitsTable.payloadJson) ?: continue

        lastOrdinal = Math.incrementExact(lastOrdinal)
        insertForkCommit(target, checkpoint, lastOrdinal, wireType, checkpointCreatedAt, isolateForkSnapshot(wireType, priorPayload))
    }
}

private fun invalidateForkContinuationLocked(target: Int, sourceRange: Op<Boolean>) {
    // Use the last real source group, not the requested bound (which can fall in a hole).
    // A new logical index would shift the target's next append and history boundaries.
    val tail = AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.ordinal, AgentCommitsTable.createdAt)
        .where { sourceRange }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .single()
    val index = tail[AgentCommitsTable.commitIndex]
    val lastOrdinal = maxOf(tail[AgentCommitsTable.ordinal], forkLastOrdinal(target, index))
    insertForkCommit(
        target,
        index,
        Math.incrementExact(lastOrdinal),
        AgentCommitType.ContinuationInvalid.wireName,
        tail[AgentCommitsTable.createdAt],
        StableContinuationInvalid(reason = "fork").encodePayloadJson(),
    )
}

private fun forkLastOrdinal(agent: Int, index: Int): Int {
    val maxOrdinal = AgentCommitsTable.ordinal.max()
    return AgentCommitsTable.select(maxOrdinal)
        .where { (AgentCommitsTable.agentId eq agent) and (AgentCommitsTable.commitIndex eq index) }
        .single()[maxOrdinal] ?: -1
}

private fun insertForkCommit(target: Int, index: Int, position: Int, wireType: String, timestamp: Instant, payload: String) {
    AgentCommitsTable.insert {
        it[agentId] = target
        it[commitIndex] = index
        it[ordinal] = position
        it[type] = wireType
        it[createdAt] = timestamp
        it[payloadJson] = payload
    }
}

private fun isolateForkSnapshot(wireType: String, payloadJson: String): String {
    val snapshotType = AgentCommitType.fromWireName(wireType)
    if (snapshotType != AgentCommitType.AskUserSnapshot && snapshotType != AgentCommitType.UnstableSnapshot) return payloadJson
    val items = OpenAiJsonCodec.parseToJsonElement(payloadJson) as JsonArray
    var modified = false
    val retained = buildList {
        for (element in items) {
            val item = element as JsonObject
            when (snapshotType) {
                AgentCommitType.AskUserSnapshot -> {
                    // Completed forms remain readable, but unanswered/cancelled forms are dropped and
                    // `resolved_epoch` MUST be stripped from every retained answer (even when size is unchanged!).
                    val answerObj = item["answer"] as? JsonObject
                    if (answerObj == null) {
                        modified = true
                        continue
                    }
                    if ("resolved_epoch" in answerObj) {
                        modified = true
                        val strippedAnswer = JsonObject(answerObj.filterKeys { it != "resolved_epoch" })
                        add(JsonObject(item.toMutableMap().apply { put("answer", strippedAnswer) }))
                    } else {
                        add(item)
                    }
                }
                else -> {
                    // Keep the UnstableSnapshot row itself (including when emptied) so no earlier wait/spawn
                    // can resurface. Strip await_event, spawn_terminal_await, and spawn_terminal (never strip
                    // terminal_id to convert a bound/potentially-dispatched spawn back into an executable task).
                    when ((item["type"] as? JsonPrimitive)?.contentOrNull) {
                        "await_event", "spawn_terminal_await", "spawn_terminal" -> modified = true
                        else -> add(item)
                    }
                }
            }
        }
    }
    return if (!modified) payloadJson else OpenAiJsonCodec.encodeToString(JsonArray.serializer(), JsonArray(retained))
}
