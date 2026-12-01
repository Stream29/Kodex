package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import kotlin.time.Instant

internal fun JdbcTransaction.appendSessionCatalog(
    rootAgentId: Int,
    commitIndex: Int,
    timestamp: Instant,
    settings: KodexAgentSettings?,
    environmentId: String = DefaultSessionEnvironmentId,
) {
    val initialCreatedAt = if (commitIndex == 0) timestamp else null
    SessionCatalogViewTable.upsert(
        SessionCatalogViewTable.rootAgentId,
        onUpdate = {
            if (commitIndex == 0) {
                it[SessionCatalogViewTable.createdAt] = timestamp
            }
            it[SessionCatalogViewTable.updatedAt] = timestamp
            if (settings != null) {
                it[SessionCatalogViewTable.name] = settings.name
                it[SessionCatalogViewTable.cwd] = settings.cwd.toString()
            }
        },
    ) {
        it[SessionCatalogViewTable.rootAgentId] = rootAgentId
        it[SessionCatalogViewTable.environmentId] = environmentId
        it[SessionCatalogViewTable.createdAt] = initialCreatedAt
        it[SessionCatalogViewTable.updatedAt] = timestamp
        if (settings != null) {
            it[SessionCatalogViewTable.name] = settings.name
            it[SessionCatalogViewTable.cwd] = settings.cwd.toString()
        }
    }
}

/** Rebuilds one existing root's `session_catalog_view` projection inside an active Exposed transaction. */
public fun JdbcTransaction.recomputeSessionCatalog(rootAgentId: AgentId) {
    val id = rootAgentId.value
    val exists = !SessionCatalogViewTable
        .select(SessionCatalogViewTable.rootAgentId)
        .where { SessionCatalogViewTable.rootAgentId eq id }
        .limit(1)
        .empty()
    if (!exists) return

    val settingsPayload = AgentCommitsTable
        .select(AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq id) and
                (AgentCommitsTable.type eq AgentCommitType.SettingsSnapshot.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.payloadJson)

    val (name, cwd) = if (settingsPayload == null) {
        null to null
    } else {
        val obj = OpenAiJsonCodec.parseToJsonElement(settingsPayload) as? JsonObject
        val extractedName = (obj?.get("name") as? JsonPrimitive)?.contentOrNull ?: ""
        val extractedCwd = (obj?.get("cwd") as? JsonPrimitive)?.contentOrNull ?: "."
        extractedName to extractedCwd
    }

    val createdAt = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where { (AgentCommitsTable.agentId eq id) and (AgentCommitsTable.commitIndex eq 0) }
        .orderBy(AgentCommitsTable.type to SortOrder.ASC)
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt)

    val updatedAt = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where { AgentCommitsTable.agentId eq id }
        .orderBy(
            AgentCommitsTable.commitIndex to SortOrder.DESC,
            AgentCommitsTable.type to SortOrder.DESC,
        )
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt)

    SessionCatalogViewTable.update({ SessionCatalogViewTable.rootAgentId eq id }) {
        it[SessionCatalogViewTable.name] = name
        it[SessionCatalogViewTable.cwd] = cwd
        it[SessionCatalogViewTable.createdAt] = createdAt
        it[SessionCatalogViewTable.updatedAt] = updatedAt
    }
}
