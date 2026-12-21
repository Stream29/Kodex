package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant

/** Minimal columns required for root Session summary projections without execution binding. */
public val sessionCatalogSummaryColumns: List<Column<*>> = listOf(
    SessionCatalogViewTable.rootAgentId,
    SessionCatalogViewTable.name,
    SessionCatalogViewTable.sessionType,
    SessionCatalogViewTable.archivedAt,
    SessionCatalogViewTable.createdAt,
    SessionCatalogViewTable.updatedAt,
)

/** One persisted root summary row; runtime residency is sampled by the session repository. */
public data class PostgresSessionSummaryRow(
    public val rootAgentId: AgentId,
    public val name: String?,
    public val lifecycle: SessionLifecycle,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
)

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

public fun ResultRow.toPostgresSessionSummaryRow(): PostgresSessionSummaryRow = with(SessionCatalogViewTable) {
    val archived = this@toPostgresSessionSummaryRow[archivedAt]
    val lifecycle = PostgresSessionType.fromWireName(this@toPostgresSessionSummaryRow[sessionType]).rootLifecycle(archived)
    PostgresSessionSummaryRow(
        rootAgentId = AgentId(this@toPostgresSessionSummaryRow[rootAgentId]),
        name = this@toPostgresSessionSummaryRow[name]?.takeIf(String::isNotBlank),
        lifecycle = lifecycle,
        createdAt = this@toPostgresSessionSummaryRow[createdAt],
        updatedAt = this@toPostgresSessionSummaryRow[updatedAt],
    )
}

public fun ResultRow.toPostgresSessionCatalogRow(): PostgresSessionCatalogRow = with(SessionCatalogViewTable) {
    val summary = toPostgresSessionSummaryRow()
    PostgresSessionCatalogRow(
        rootAgentId = summary.rootAgentId,
        cwd = AgentCwd(this@toPostgresSessionCatalogRow[cwdEnvironment], this@toPostgresSessionCatalogRow[cwdPath]),
        providerConfig = this@toPostgresSessionCatalogRow[providerConfig],
        name = summary.name,
        lifecycle = summary.lifecycle,
        createdAt = summary.createdAt,
        updatedAt = summary.updatedAt,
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
    commitIndex: Long,
    timestamp: Instant,
    clearArchivedAt: Boolean = false,
) {
    val updated = AgentsTable.update({ AgentsTable.agentId eq agentId.value }) {
        if (commitIndex == 1L) it[AgentsTable.createdAt] = timestamp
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
        .orderBy(AgentCommitsTable.commitIndex to order, AgentCommitsTable.partIndex to order)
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
        .select(AgentCommitsTable.payload)
        .where {
            (AgentCommitsTable.agentId eq id) and
                (AgentCommitsTable.commitType eq CommitType.SnapshotLlmSettings.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { CommitType.SnapshotLlmSettings.decodePayloadJson(it[AgentCommitsTable.payload]) as KodexAgentSettings }
