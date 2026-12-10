package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentForkCacheNonceMismatch
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgentCacheNonce
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.recomputeAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.recomputeAgentExecution
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonArray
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
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select

internal data class AgentForkTxOutcome(
    val targetAgent: AgentId,
    val settings: KodexAgentSettings,
    val groupChanges: Set<AgentCwd>,
)

internal fun JdbcTransaction.executeAgentForkInTransaction(
    sourceAgentId: AgentId,
    activeOwner: KodexAgentSession?,
    expectedOwner: KodexAgentSession?,
    remoteRunning: Boolean,
    untilExclusive: Int?,
    expectedCacheNonce: Long?,
): AgentForkTxOutcome? {
    val sourceCacheNonce = lockAgentCacheNonce(sourceAgentId) ?: return null
    if (activeOwner !== expectedOwner) throw AgentForkSourceChanged()
    if (expectedCacheNonce != null && sourceCacheNonce != expectedCacheNonce) throw AgentForkCacheNonceMismatch()
    if (activeOwner?.runtime?.runningTurn?.value != null || remoteRunning) throw AgentForkRejected.Running()

    val maxIdxExpr = AgentCommitsTable.commitIndex.max()
    val source = sourceAgentId.value
    val latest = AgentCommitsTable
        .select(maxIdxExpr)
        .where { AgentCommitsTable.agentId eq source }
        .singleOrNull()
        ?.get(maxIdxExpr)
    if (latest == null) throw AgentForkRejected.Uninitialized()
    val last = if (untilExclusive == null) latest else untilExclusive - 1
    if (last !in 0..latest) throw AgentForkRejected.Boundary()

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
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
        .limit(1)
        .single()[AgentCommitsTable.payloadJson]

    val checkpointTypes = AgentCommitType.CompactionCheckpointTypes.map { it.wireName }
    val checkpoint = AgentCommitsTable
        .select(maxIdxExpr)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type inList checkpointTypes) and
                (AgentCommitsTable.commitIndex lessEq last)
        }
        .singleOrNull()
        ?.get(maxIdxExpr) ?: 0

    val settings = AgentCommitType.SettingsSnapshot.decodePayloadJson(payload) as KodexAgentSettings
    val targetAgent = createRoot(settings.cwd, settings.runner.providerConfig)
    val target = targetAgent.value
    val rangeFilter: Op<Boolean> = (AgentCommitsTable.agentId eq source) and
        ((AgentCommitsTable.commitIndex eq 0) or AgentCommitsTable.commitIndex.between(checkpoint, last))
    copyForkRangeLocked(target, rangeFilter)
    if (checkpoint > 0) carryForkSnapshotsLocked(source, target, checkpoint)
    recomputeAgentExecution(targetAgent, isRoot = true)
    recomputeAwaitDeadline(targetAgent)
    return AgentForkTxOutcome(
        targetAgent = targetAgent,
        settings = settings,
        groupChanges = setOf(settings.cwd),
    )
}

private fun JdbcTransaction.copyForkRangeLocked(target: Int, rangeCondition: Op<Boolean>) {
    val subagentCreatedWire = AgentCommitType.EventSubagentCreated.wireName
    val unstableWire = AgentCommitType.UnstableSnapshot.wireName
    val armedPos = CustomFunction(
        "strpos",
        IntegerColumnType(),
        AgentCommitsTable.payloadJson,
        stringLiteral("\"armed_for_agent_id\""),
    )
    val isArmedUnstable = (AgentCommitsTable.type eq unstableWire) and (armedPos greater 0)

    AgentCommitsTable.insert(
        AgentCommitsTable.select(
            intLiteral(target),
            AgentCommitsTable.commitIndex,
            AgentCommitsTable.type,
            AgentCommitsTable.createdAt,
            AgentCommitsTable.payloadJson,
        ).where {
            rangeCondition and
                (AgentCommitsTable.type neq subagentCreatedWire) and
                not(isArmedUnstable)
        },
        columns = listOf(
            AgentCommitsTable.agentId,
            AgentCommitsTable.commitIndex,
            AgentCommitsTable.type,
            AgentCommitsTable.createdAt,
            AgentCommitsTable.payloadJson,
        ),
    )

    val armedRows = AgentCommitsTable
        .select(
            AgentCommitsTable.commitIndex,
            AgentCommitsTable.createdAt,
            AgentCommitsTable.payloadJson,
        )
        .where { rangeCondition and isArmedUnstable }
        .toList()
    if (armedRows.isNotEmpty()) {
        AgentCommitsTable.batchInsert(armedRows, shouldReturnGeneratedValues = false) { row ->
            this[AgentCommitsTable.agentId] = target
            this[AgentCommitsTable.commitIndex] = row[AgentCommitsTable.commitIndex]
            this[AgentCommitsTable.type] = unstableWire
            this[AgentCommitsTable.createdAt] = row[AgentCommitsTable.createdAt]
            this[AgentCommitsTable.payloadJson] = stripArmedAgentIds(row[AgentCommitsTable.payloadJson])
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
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt) ?: return

    val snapshotTypes = listOf(
        AgentCommitType.SettingsSnapshot.wireName,
        AgentCommitType.AskUserSnapshot.wireName,
        AgentCommitType.UnstableSnapshot.wireName,
    )
    val existingAtCheckpoint = AgentCommitsTable
        .select(AgentCommitsTable.type)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.commitIndex eq checkpoint) and
                (AgentCommitsTable.type inList snapshotTypes)
        }
        .mapTo(HashSet()) { it[AgentCommitsTable.type] }

    val unstableWire = AgentCommitType.UnstableSnapshot.wireName
    for (wireType in snapshotTypes) {
        if (wireType in existingAtCheckpoint) continue
        val priorPayload = AgentCommitsTable
            .select(AgentCommitsTable.payloadJson)
            .where {
                (AgentCommitsTable.agentId eq source) and
                    (AgentCommitsTable.type eq wireType) and
                    (AgentCommitsTable.commitIndex less checkpoint)
            }
            .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.get(AgentCommitsTable.payloadJson) ?: continue

        val payload = if (wireType == unstableWire && "\"armed_for_agent_id\"" in priorPayload) {
            stripArmedAgentIds(priorPayload)
        } else {
            priorPayload
        }
        AgentCommitsTable.insert {
            it[agentId] = target
            it[commitIndex] = checkpoint
            it[type] = wireType
            it[createdAt] = checkpointCreatedAt
            it[payloadJson] = payload
        }
    }
}

private fun stripArmedAgentIds(payloadJson: String): String {
    val parsed = OpenAiJsonCodec.parseToJsonElement(payloadJson)
    if (parsed !is JsonArray) return payloadJson
    val updated = JsonArray(
        parsed.map { item ->
            if (item is JsonObject && (item["type"] as? JsonPrimitive)?.contentOrNull == "await_event") {
                JsonObject(item.filterKeys { it != "armed_for_agent_id" })
            } else {
                item
            }
        },
    )
    return OpenAiJsonCodec.encodeToString(JsonArray.serializer(), updated)
}
