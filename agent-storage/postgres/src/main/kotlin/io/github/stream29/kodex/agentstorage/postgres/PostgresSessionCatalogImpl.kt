package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.wireKind
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant

/** A catalog row exists in this `(environmentId, cwd)` group; a null wrapper means the root has no catalog row. */
public data class SessionCatalogGroup(
    public val cwd: String?,
    public val environmentId: String,
)

/** Captures one root's `(environmentId, cwd)` group within the Exposed transaction that will change the catalog or archive flag. */
public fun JdbcTransaction.sessionCatalogGroup(rootAgentId: AgentId): SessionCatalogGroup? =
    SessionsTable
        .select(SessionsTable.cwd, SessionsTable.environmentId)
        .where { SessionsTable.rootAgentId eq rootAgentId.value }
        .singleOrNull()
        ?.let { row ->
            SessionCatalogGroup(
                cwd = row[SessionsTable.cwd],
                environmentId = row[SessionsTable.environmentId],
            )
        }

internal fun JdbcTransaction.appendSessionCatalog(
    rootAgentId: Int,
    commitIndex: Int,
    timestamp: Instant,
    settings: KodexAgentSettings?,
    environmentId: String? = null,
) {
    val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId }) {
        val resolvedEnv = environmentId ?: settings?.environmentId?.takeIf(String::isNotBlank)
        if (resolvedEnv != null) it[SessionsTable.environmentId] = resolvedEnv
        if (commitIndex == 0) it[SessionsTable.createdAt] = timestamp
        it[SessionsTable.updatedAt] = timestamp
        if (settings != null) {
            it[SessionsTable.runnerKind] = settings.runner.wireKind
            it[SessionsTable.clientConfigId] = (settings.runner as? AgentRunnerSettings.Acp)?.clientConfigId
            it[SessionsTable.name] = settings.name
            it[SessionsTable.cwd] = settings.cwd
        }
    }
    check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
}

/**
 * Rebuilds one existing root's derived session catalog columns from `agent_commits`
 * inside an active Exposed transaction, without altering `archived` or `manually_renamed`.
 */
public fun JdbcTransaction.recomputeSessionCatalog(rootAgentId: AgentId) {
    val id = rootAgentId.value
    val exists = !SessionsTable
        .select(SessionsTable.rootAgentId)
        .where { SessionsTable.rootAgentId eq id }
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

    val decodedSettings = settingsPayload?.let {
        AgentCommitType.SettingsSnapshot.decodePayloadJson(it, OpenAiJsonCodec) as KodexAgentSettings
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

    SessionsTable.update({ SessionsTable.rootAgentId eq id }) {
        if (decodedSettings != null) {
            if (decodedSettings.environmentId.isNotBlank()) {
                it[SessionsTable.environmentId] = decodedSettings.environmentId
            }
            it[SessionsTable.runnerKind] = decodedSettings.runner.wireKind
            it[SessionsTable.clientConfigId] = (decodedSettings.runner as? AgentRunnerSettings.Acp)?.clientConfigId
            it[SessionsTable.name] = decodedSettings.name
            it[SessionsTable.cwd] = decodedSettings.cwd
        } else {
            it[SessionsTable.name] = null
            it[SessionsTable.cwd] = null
        }
        it[SessionsTable.createdAt] = createdAt
        it[SessionsTable.updatedAt] = updatedAt
    }
}
