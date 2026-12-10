@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleRow
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import kotlin.time.Instant

private val HasSchedule
    get() = exists(
        SchedulesTable.select(SchedulesTable.rootAgentId).where {
            SchedulesTable.rootAgentId eq SessionsTable.rootAgentId
        },
    )

private val CatalogAgents
    get() = SessionsTable.join(AgentsTable, JoinType.INNER, SessionsTable.rootAgentId, AgentsTable.agentId)

private data class CatalogRow(
    val rootAgentId: AgentId,
    val runnerKind: SessionRunnerKind,
    val environmentId: String,
    val cwd: String?,
    val name: String?,
    val archived: Boolean,
    val hasSchedule: Boolean,
    val createdAt: Instant?,
    val updatedAt: Instant?,
    val clientConfigId: String?,
)

/** Queries unified persisted sessions (Responses + ACP) and samples live facts; never acquires a session owner. */
internal class PostgresUnifiedSessionCatalog(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val sessions: PostgresKodexSessionRepository,
    private val bridge: CloudEnvironmentRuntimeBridge,
) {
    suspend fun groupHeads(): List<UnifiedSessionGroupSummary> {
        val rows = database.suspendTransaction(dispatcher) { readRows(Op.TRUE, limit = null).first }
        val running = readRunningAgents(rows.map { it.rootAgentId })
        return rows.groupBy { it.environmentId to it.cwd }.map { (key, group) ->
            UnifiedSessionGroupSummary(
                environmentId = key.first,
                cwd = key.second,
                latestUpdatedAt = group.first().updatedAt,
                hasRunning = group.any { it.rootAgentId in running },
                hasDefaultVisible = group.any { !it.archived && !it.hasSchedule },
                hasArchivedOnly = group.any { it.archived && !it.hasSchedule },
                hasScheduledOnly = group.any { !it.archived && it.hasSchedule },
                hasArchivedAndScheduled = group.any { it.archived && it.hasSchedule },
            )
        }
    }

    suspend fun groupPage(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val cwd = query.cwd
        val filter = (SessionsTable.cwdEnvironment eq query.environmentId) and
            (if (cwd == null) Op.FALSE else SessionsTable.cwdPath eq cwd) and
            visibility(query.includeArchived, query.includeScheduled)
        val (rows, hidden) = database.suspendTransaction(dispatcher) { readRows(filter, query.limit) }
        return UnifiedSessionGroupPage(query.environmentId, project(rows), hidden)
    }

    suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val (rows) = database.suspendTransaction(dispatcher) {
            readRows(visibility(query.includeArchived, query.includeScheduled), limit = null)
        }
        // Stable sort preserves updated_at DESC NULLS LAST, root_agent_id DESC within each status.
        return UnifiedTasksSnapshot(project(rows).sortedBy { it.taskStatus })
    }

    suspend fun subagents(agentId: AgentId): SubagentsSnapshot? {
        val neighborhood = sessions.readAgentNeighborhood(agentId) ?: return null
        val live = readActivity((neighborhood.children + listOfNotNull(neighborhood.parent)).map { it.identity.agentId })
        fun summary(row: StoredAgentSummary): SubagentSummary {
            val agent = row.identity
            return SubagentSummary(
                agentId = agent.agentId,
                parentAgentId = agent.parentAgentId,
                rootAgentId = agent.rootAgentId,
                name = row.name,
                cwd = row.cwd,
                providerConfig = row.providerConfig,
                status = live.status(agent.agentId),
                running = agent.agentId in live.running,
                completed = agent.completed,
                updatedAt = row.updatedAt,
                online = row.cwd.environmentId in live.online,
            )
        }
        return SubagentsSnapshot(neighborhood.children.map(::summary), neighborhood.parent?.let(::summary))
    }

    suspend fun managedSchedules(): List<ManagedScheduleEntry> {
        val rows = database.suspendTransaction(dispatcher) {
            CatalogAgents.join(SchedulesTable, JoinType.INNER, SessionsTable.rootAgentId, SchedulesTable.rootAgentId)
                .selectAll()
                .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
                .map { decodeScheduleRow(it) to it.catalogRow(hasSchedule = true) }
        }
        val byAgent = project(rows.map { it.second }.distinctBy { it.rootAgentId }).associateBy { it.rootAgentId }
        return rows.map { (record, row) ->
            val session = byAgent.getValue(row.rootAgentId)
            ManagedScheduleEntry(
                record = record,
                rootAgentId = session.rootAgentId,
                sessionName = session.name,
                cwd = session.cwd,
                environmentId = session.environmentId,
                sessionArchived = session.archived,
                sessionRunning = session.running,
                sessionHasPendingAsk = session.hasPendingAsk,
                environmentOnline = session.environmentOnline,
            )
        }
    }

    private suspend fun project(rows: List<CatalogRow>): List<UnifiedSessionEntry> {
        if (rows.isEmpty()) return emptyList()
        val live = readActivity(rows.map { it.rootAgentId })
        return rows.map { row ->
            UnifiedSessionEntry(
                rootAgentId = row.rootAgentId,
                runnerKind = row.runnerKind,
                name = row.name,
                cwd = row.cwd,
                environmentId = row.environmentId,
                archived = row.archived,
                hasSchedule = row.hasSchedule,
                running = row.rootAgentId in live.running,
                hasPendingAsk = row.rootAgentId in live.asks,
                awaitingEvent = row.rootAgentId in live.waits,
                taskStatus = live.status(row.rootAgentId),
                environmentOnline = row.environmentId in live.online,
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
                clientConfigId = row.clientConfigId,
            )
        }
    }

    private data class Activity(
        val running: Set<AgentId>,
        val asks: Set<AgentId>,
        val waits: Set<AgentId>,
        val online: Set<String>,
    ) {
        fun status(id: AgentId) = taskStatus(id in asks, id in running, id in waits)
    }

    private suspend fun readActivity(agentIds: List<AgentId>): Activity {
        if (agentIds.isEmpty()) return Activity(emptySet(), emptySet(), emptySet(), emptySet())
        val running = readRunningAgents(agentIds)
        val online = bridge.currentHub()?.environments?.value.orEmpty()
            .filter { it.status == EnvironmentStatus.Online }
            .mapTo(hashSetOf()) { it.environmentId.value }
        val (asks, waits) = database.suspendTransaction(dispatcher) {
            readAgentFacts(agentIds, AgentCommitType.AskUserSnapshot) { payload ->
                (AgentCommitType.AskUserSnapshot.decodePayloadJson(payload) as AskUserSnapshot).entries.any { it.answer == null }
            } to readAgentFacts(agentIds, AgentCommitType.UnstableSnapshot) { payload ->
                (AgentCommitType.UnstableSnapshot.decodePayloadJson(payload) as UnstableSnapshot).events.any { it is PendingAwait }
            }
        }
        return Activity(running, asks, waits, online)
    }

    private suspend fun readRunningAgents(agentIds: List<AgentId>): Set<AgentId> {
        if (agentIds.isEmpty()) return emptySet()
        val open = sessions.openSessions.value
        val active = sessions.turnStore.listActiveAgentIds()
        return agentIds.filterTo(hashSetOf()) { id ->
            id in active || open[id]?.runtime?.runningTurn?.value != null
        }
    }
}

internal fun taskStatus(hasPendingAsk: Boolean, running: Boolean, awaitingEvent: Boolean): TaskSessionStatus = when {
    hasPendingAsk -> TaskSessionStatus.AwaitingReply
    running -> TaskSessionStatus.Running
    awaitingEvent -> TaskSessionStatus.AwaitingEvent
    else -> TaskSessionStatus.Idle
}

private fun visibility(includeArchived: Boolean, includeScheduled: Boolean): Op<Boolean> =
    (if (includeArchived) Op.TRUE else SessionsTable.archived eq false) and
        (if (includeScheduled) Op.TRUE else not(HasSchedule))

private fun JdbcTransaction.readRows(filter: Op<Boolean>, limit: Int?): Pair<List<CatalogRow>, Int> {
    val scheduled = HasSchedule
    val count = SessionsTable.rootAgentId.count().over()
    val columns = SessionsTable.columns + AgentsTable.providerConfig + scheduled
    val query = CatalogAgents.select(if (limit == null) columns else columns + count)
        .where { filter }
        .orderBy(SessionsTable.updatedAt to SortOrder.DESC_NULLS_LAST, SessionsTable.rootAgentId to SortOrder.DESC)
    if (limit != null) query.limit(limit.coerceAtLeast(1))
    val rows = query.toList()
    val total = if (limit != null) rows.firstOrNull()?.get(count) ?: 0L else rows.size.toLong()
    val visible = if (limit == 0) emptyList() else rows.map { it.catalogRow(it[scheduled]) }
    return visible to (total - visible.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun ResultRow.catalogRow(hasSchedule: Boolean): CatalogRow = CatalogRow(
    rootAgentId = AgentId(this[SessionsTable.rootAgentId]),
    runnerKind = when (this[AgentsTable.providerConfig]) {
        is AgentProviderConfig.Acp -> SessionRunnerKind.Acp
        is AgentProviderConfig.Responses -> SessionRunnerKind.Responses
    },
    environmentId = this[SessionsTable.cwdEnvironment],
    cwd = this[SessionsTable.cwdPath],
    name = this[SessionsTable.name],
    archived = this[SessionsTable.archived],
    hasSchedule = hasSchedule,
    createdAt = this[SessionsTable.createdAt],
    updatedAt = this[SessionsTable.updatedAt],
    clientConfigId = (this[AgentsTable.providerConfig] as? AgentProviderConfig.Acp)?.clientConfigId,
)

private fun JdbcTransaction.readAgentFacts(
    agentIds: List<AgentId>,
    type: AgentCommitType,
    isPresent: (String) -> Boolean,
): Set<AgentId> {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", agentIds.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            SELECT DISTINCT ON (agent_id) agent_id, payload_json
            FROM agent_commits
            WHERE agent_id = ANY (?) AND type = ?
            ORDER BY agent_id, commit_index DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.setString(2, type.wireName)
            statement.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) if (isPresent(rows.getString(2))) add(AgentId(rows.getInt(1)))
                }
            }
        }
    } finally {
        ids.free()
    }
}
