package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.determineExecutionFrontierKind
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
    public val completionStatus: AgentCompletionOutcome?,
    public val lifecycle: SessionLifecycle,
    public val hasError: Boolean,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
)

public fun ResultRow.toPostgresSessionCatalogRow(): PostgresSessionCatalogRow = with(SessionCatalogViewTable) {
    val archived = this@toPostgresSessionCatalogRow[archivedAt]
    val lifecycle = when (SessionLifecycleKind.fromWireName(this@toPostgresSessionCatalogRow[sessionLifecycle])) {
        SessionLifecycleKind.Active -> SessionLifecycle.Active
        SessionLifecycleKind.Scheduled -> SessionLifecycle.Scheduled
        SessionLifecycleKind.Archived -> SessionLifecycle.Archived(
            checkNotNull(archived) { "Archived session_catalog_view row missing archived_at." },
        )
    }
    PostgresSessionCatalogRow(
        rootAgentId = AgentId(this@toPostgresSessionCatalogRow[rootAgentId]),
        cwd = AgentCwd(this@toPostgresSessionCatalogRow[cwdEnvironment], this@toPostgresSessionCatalogRow[cwdPath]),
        providerConfig = this@toPostgresSessionCatalogRow[providerConfig],
        name = this@toPostgresSessionCatalogRow[name]?.takeIf(String::isNotBlank),
        completionStatus = this@toPostgresSessionCatalogRow[completionStatus]?.let(AgentCompletionOutcome::fromWireName),
        lifecycle = lifecycle,
        hasError = this@toPostgresSessionCatalogRow[frontierIsError],
        createdAt = this@toPostgresSessionCatalogRow[createdAt],
        updatedAt = this@toPostgresSessionCatalogRow[updatedAt],
    )
}

/** Captures one root's `(environmentId, cwd)` group within the Exposed transaction that will change the catalog or archive flag. */
public fun JdbcTransaction.sessionCatalogGroup(rootAgentId: AgentId): AgentCwd? =
    SessionsTable
        .select(SessionsTable.cwdEnvironment, SessionsTable.cwdPath)
        .where { SessionsTable.rootAgentId eq rootAgentId.value }
        .singleOrNull()
        ?.let { row ->
            AgentCwd(row[SessionsTable.cwdEnvironment], row[SessionsTable.cwdPath])
        }

public fun JdbcTransaction.queryAgentCwd(agentId: AgentId): AgentCwd? =
    AgentsTable.select(AgentsTable.cwdEnvironment, AgentsTable.cwdPath)
        .where { AgentsTable.agentId eq agentId.value }
        .singleOrNull()
        ?.let { AgentCwd(it[AgentsTable.cwdEnvironment], it[AgentsTable.cwdPath]) }

internal fun JdbcTransaction.appendSessionCatalog(
    rootAgentId: Int,
    commitIndex: Int,
    timestamp: Instant,
    settings: KodexAgentSettings?,
    clearArchivedAt: Boolean = false,
) {
    val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId }) {
        if (commitIndex == 0) it[SessionsTable.createdAt] = timestamp
        it[SessionsTable.updatedAt] = timestamp
        if (settings != null) {
            it[cwdEnvironment] = settings.cwd.environmentId
            it[cwdPath] = settings.cwd.path
        }
        if (clearArchivedAt) {
            it[archivedAt] = null
        }
    }
    check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
}

/**
 * Rebuilds the Agent execution/frontier projections and, for a root, its session catalog after a
 * revert or fork. Clears `last_error_turn_clock` so historical errors are never confused with an
 * in-flight turn settlement. If history is empty, retains the last non-null execution binding.
 */
public fun JdbcTransaction.recomputeAgentExecution(agentId: AgentId, isRoot: Boolean) {
    val id = agentId.value
    val decodedSettings = latestAgentSettings(id)
    val latestState = latestStateHistoryCommit(id)
    val latestPending = latestPendingSnapshotWithIndex(id)
    val frontierKind = determineExecutionFrontierKind(
        stateIndex = latestState?.first,
        stateType = latestState?.second,
        pendingIndex = latestPending?.first,
        pending = latestPending?.second.orEmpty(),
    )
    val hasPendingAsk = latestAskUserEntries(id).any { it.isPending }

    AgentsTable.update({ AgentsTable.agentId eq id }) {
        if (decodedSettings != null) {
            it[cwdEnvironment] = decodedSettings.cwd.environmentId
            it[cwdPath] = decodedSettings.cwd.path
            it[providerConfig] = decodedSettings.runner.providerConfig
        }
        it[AgentsTable.frontierKind] = frontierKind.wireName
        it[AgentsTable.lastErrorTurnClock] = null
        it[AgentsTable.hasPendingAsk] = hasPendingAsk
    }
    if (!isRoot) return

    val createdAt = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where { (AgentCommitsTable.agentId eq id) and (AgentCommitsTable.commitIndex eq 0) }
        .orderBy(AgentCommitsTable.ordinal to SortOrder.ASC)
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt)

    val updatedAt = AgentCommitsTable
        .select(AgentCommitsTable.createdAt)
        .where { AgentCommitsTable.agentId eq id }
        .orderBy(
            AgentCommitsTable.commitIndex to SortOrder.DESC,
            AgentCommitsTable.ordinal to SortOrder.DESC,
        )
        .limit(1)
        .singleOrNull()
        ?.get(AgentCommitsTable.createdAt)

    SessionsTable.update({ SessionsTable.rootAgentId eq id }) {
        if (decodedSettings != null) {
            it[cwdEnvironment] = decodedSettings.cwd.environmentId
            it[cwdPath] = decodedSettings.cwd.path
        }
        it[SessionsTable.createdAt] = createdAt
        it[SessionsTable.updatedAt] = updatedAt
    }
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
