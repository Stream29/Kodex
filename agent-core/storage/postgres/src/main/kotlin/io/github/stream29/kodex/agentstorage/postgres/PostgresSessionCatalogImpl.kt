package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant

/** One persisted root catalog row; runtime residency is sampled by the session repository. */
public data class PostgresSessionCatalogRow(
    public val rootAgentId: AgentId,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val name: String?,
    public val lifecycle: SessionLifecycle,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
)

public fun ResultRow.toPostgresSessionCatalogRow(): PostgresSessionCatalogRow = with(SessionCatalogViewTable) {
    val archived = this@toPostgresSessionCatalogRow[archivedAt]
    val lifecycle = PostgresSessionType.fromWireName(this@toPostgresSessionCatalogRow[sessionType]).rootLifecycle(archived)
    PostgresSessionCatalogRow(
        rootAgentId = AgentId(this@toPostgresSessionCatalogRow[rootAgentId]),
        cwd = AgentCwd(this@toPostgresSessionCatalogRow[cwdEnvironment], this@toPostgresSessionCatalogRow[cwdPath]),
        providerConfig = this@toPostgresSessionCatalogRow[providerConfig],
        name = this@toPostgresSessionCatalogRow[name]?.takeIf(String::isNotBlank),
        lifecycle = lifecycle,
        createdAt = this@toPostgresSessionCatalogRow[createdAt],
        updatedAt = this@toPostgresSessionCatalogRow[updatedAt],
    )
}

public fun JdbcTransaction.queryAgentCwd(agentId: AgentId): AgentCwd? =
    AgentsTable.select(AgentsTable.cwdEnvironment, AgentsTable.cwdPath)
        .where { AgentsTable.agentId eq agentId.value }
        .singleOrNull()
        ?.let { AgentCwd(it[AgentsTable.cwdEnvironment], it[AgentsTable.cwdPath]) }

/** Records the timestamp of a commit group in the same transaction as its history rows. */
public fun JdbcTransaction.touchAgentTimestamps(
    agentId: AgentId,
    commitIndex: Int,
    timestamp: Instant,
    clearArchivedAt: Boolean = false,
) {
    val updated = AgentsTable.update({ AgentsTable.agentId eq agentId.value }) {
        if (commitIndex == 0) it[AgentsTable.createdAt] = timestamp
        it[AgentsTable.updatedAt] = timestamp
    }
    check(updated == 1) { "Missing Agent $agentId." }
    if (clearArchivedAt) unarchiveAgentIfArchived(agentId)
}

/**
 * Rebuilds the execution binding and timestamps from retained history after a revert or fork.
 * Empty history clears both timestamps but retains the last execution binding.
 */
public fun JdbcTransaction.recomputeAgentExecution(agentId: AgentId, isRoot: Boolean) {
    val id = agentId.value
    val decodedSettings = latestAgentSettings(id)

    fun boundaryTimestamp(order: SortOrder): Instant? = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where { AgentCommitsTable.agentId eq id }
        .orderBy(AgentCommitsTable.commitIndex to order, AgentCommitsTable.ordinal to order)
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt)

    val createdAt = boundaryTimestamp(SortOrder.ASC)
    val updatedAt = boundaryTimestamp(SortOrder.DESC)
    val updated = AgentsTable.update({ AgentsTable.agentId eq id }) {
        if (decodedSettings != null) {
            it[cwdEnvironment] = decodedSettings.cwd.environmentId
            it[cwdPath] = decodedSettings.cwd.path
            it[providerConfig] = decodedSettings.runner.providerConfig
        }
        it[AgentsTable.createdAt] = createdAt
        it[AgentsTable.updatedAt] = updatedAt
    }
    check(updated == 1) { "Missing ${if (isRoot) "root Agent" else "Subagent"} $agentId." }
}

internal fun latestAgentSettings(id: Int): KodexAgentSettings? =
    AgentCommitsTable
        .select(AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq id) and
                (AgentCommitsTable.type eq AgentCommitType.SettingsSnapshot.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { AgentCommitType.SettingsSnapshot.decodePayloadJson(it[AgentCommitsTable.payloadJson]) as KodexAgentSettings }
