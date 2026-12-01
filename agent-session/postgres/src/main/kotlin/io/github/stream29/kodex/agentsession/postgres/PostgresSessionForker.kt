package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agenteventbus.AfterCommitSignals
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import io.github.stream29.kodex.agentstorage.postgres.recomputeAskUserDeliveries
import io.github.stream29.kodex.agentstorage.postgres.recomputeAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.recomputeSessionCatalog
import io.github.stream29.kodex.agentstorage.postgres.recordSessionGroupMutation
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogGroup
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
    val settingsPayload: String,
    val groupChanges: Map<SessionCatalogGroup, Boolean>,
)

internal fun JdbcTransaction.executeAgentForkInTransaction(
    sourceAgentId: AgentId,
    activeOwner: KodexAgentSession?,
    expectedOwner: KodexAgentSession?,
    remoteRunning: Boolean,
    untilExclusive: Int?,
    defaultEnvironmentId: String,
    signals: AfterCommitSignals,
): AgentForkTxOutcome? {
    if (!lockAgent(sourceAgentId)) return null
    if (activeOwner !== expectedOwner) throw AgentForkSourceChanged()
    require(activeOwner?.runtime?.runningTurn?.value == null && !remoteRunning) { "Cannot fork a running Agent." }

    val maxIdxExpr = AgentCommitsTable.commitIndex.max()
    val source = sourceAgentId.value
    val latest = AgentCommitsTable
        .select(maxIdxExpr)
        .where { AgentCommitsTable.agentId eq source }
        .singleOrNull()
        ?.get(maxIdxExpr)
    require(latest != null) { "Cannot fork an uninitialized Agent." }
    val last = if (untilExclusive == null) latest else untilExclusive - 1
    require(last in 0..latest) { "Invalid fork boundary." }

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
    require(hasInitSettings) { "Cannot fork an uninitialized Agent." }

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

    val checkpoint = AgentCommitsTable
        .select(maxIdxExpr)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type eq AgentCommitType.CompactionReplay.wireName) and
                (AgentCommitsTable.commitIndex lessEq last)
        }
        .singleOrNull()
        ?.get(maxIdxExpr) ?: 0

    val (targetAgent, groups) = createCopyInTransaction(
        sourceAgent = sourceAgentId,
        window = checkpoint..last,
        signals = signals,
        defaultEnvironmentId = defaultEnvironmentId,
    )
    return AgentForkTxOutcome(
        targetAgent = targetAgent,
        settingsPayload = payload,
        groupChanges = groups,
    )
}

internal fun JdbcTransaction.createCopyInTransaction(
    sourceAgent: AgentId?,
    window: IntRange?,
    signals: AfterCommitSignals,
    defaultEnvironmentId: String,
    environmentIdOverride: String? = null,
): Pair<AgentId, Map<SessionCatalogGroup, Boolean>> {
    val resolvedEnvironmentId = environmentIdOverride?.trim()?.takeIf(String::isNotEmpty)
        ?: sourceAgent?.let { queryAgentEnvironmentId(it) }
        ?: defaultEnvironmentId
    val targetAgent = createRoot(resolvedEnvironmentId)
    if (sourceAgent != null) {
        val source = sourceAgent.value
        val target = targetAgent.value
        val rangeFilter: Op<Boolean> = if (window == null) {
            AgentCommitsTable.agentId eq source
        } else {
            (AgentCommitsTable.agentId eq source) and
                ((AgentCommitsTable.commitIndex eq 0) or AgentCommitsTable.commitIndex.between(window.first, window.last))
        }
        copyForkRangeLocked(target, rangeFilter)
        if (window != null && window.first > 0) {
            carryForkSnapshotsLocked(source, target, window.first)
        }
        recomputeSessionCatalog(targetAgent)
        recomputeAskUserDeliveries(targetAgent)
        recomputeAwaitDeadline(targetAgent)
        signals.add(BackendSignalKeys.agentAwaitDeadline(targetAgent))
    }
    signals.add(BackendSignalKeys.SessionGroups)
    val group = checkNotNull(sessionCatalogGroup(targetAgent))
    return targetAgent to recordSessionGroupMutation(null, group)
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
    val checkpointCreatedAt = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.type eq AgentCommitType.CompactionReplay.wireName) and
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
