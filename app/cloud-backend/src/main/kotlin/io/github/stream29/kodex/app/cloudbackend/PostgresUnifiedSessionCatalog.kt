@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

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
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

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
    val completionStatus: AgentCompletionOutcome?,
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
        val running = sessions.readRunningAgents()
        return database.suspendTransaction(dispatcher) { readGroupHeads(running) }
    }

    suspend fun groupPage(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val cwd = query.cwd
        val filter = (SessionsTable.cwdEnvironment eq query.environmentId) and
            (if (cwd == null) SessionsTable.cwdPath.isNull() else SessionsTable.cwdPath eq cwd) and
            visibility(query.includeArchived, query.includeScheduled)
        val (rows, hidden) = database.suspendTransaction(dispatcher) { readRows(filter, query.limit ?: 5) }
        return UnifiedSessionGroupPage(query.environmentId, project(rows, sessions.readRunningAgents()), hidden)
    }

    suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val running = sessions.readRunningAgents()
        val limit = query.idleLimit ?: DefaultIdleLimit
        val (candidates, archivedTail) = database.suspendTransaction(dispatcher) {
            val open = AgentsTable.completionStatus.isNull()
            val archived = not(open)
            val runningFilter = if (running.isEmpty()) Op.FALSE else SessionsTable.rootAgentId inList running.map { it.value }
            val visible = visibility(includeArchived = true, includeScheduled = query.includeScheduled)
            val openRows = readRows(visible and open and AgentsTable.parentAgentId.isNull(), limit = null).first
            val runningArchived = if (query.includeArchived && running.isNotEmpty()) {
                readRows(visible and archived and runningFilter, limit = null).first
            } else emptyList()
            (openRows + runningArchived) to if (query.includeArchived) {
                readRows(visible and archived and not(runningFilter), limit)
            } else emptyList<CatalogRow>() to 0
        }
        val (tailRows, hiddenTail) = archivedTail
        val entries = project(candidates + tailRows, running).sortedWith(
            compareBy<UnifiedSessionEntry> { it.taskStatus }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.rootAgentId.value },
        )
        val page = entries.pageIdle(limit, hiddenTail) { it.taskStatus }
        return UnifiedTasksSnapshot(page.first, page.second)
    }

    suspend fun subagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot? {
        val limit = query.idleLimit ?: DefaultIdleLimit
        val running = if (query.metadataOnly) emptySet() else sessions.readRunningAgents()
        val neighborhood = sessions.readAgentNeighborhood(
            agentId, query.includeArchived, limit, running, query.metadataOnly,
        ) ?: return null
        val live = readActivity(
            (neighborhood.children + listOfNotNull(neighborhood.parent)).map { it.identity.agentId },
            running,
        )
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
                completionStatus = agent.completionStatus,
                updatedAt = row.updatedAt,
                online = row.cwd.environmentId in live.online,
                createdAt = row.createdAt,
            )
        }
        val (children, hidden) = neighborhood.children.map(::summary)
            .sortedBy { it.status }.pageIdle(limit, neighborhood.hiddenIdleCount) { it.status }
        return SubagentsSnapshot(children, neighborhood.parent?.let(::summary), hidden, neighborhood.selected?.let(::summary))
    }

    suspend fun managedSchedules(): List<ManagedScheduleEntry> {
        val rows = database.suspendTransaction(dispatcher) {
            CatalogAgents.join(SchedulesTable, JoinType.INNER, SessionsTable.rootAgentId, SchedulesTable.rootAgentId)
                .selectAll()
                .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
                .map { decodeScheduleRow(it) to it.catalogRow(hasSchedule = true) }
        }
        val byAgent = project(rows.map { it.second }.distinctBy { it.rootAgentId }, sessions.readRunningAgents())
            .associateBy { it.rootAgentId }
        return rows.map { (record, row) ->
            val session = byAgent.getValue(row.rootAgentId)
            ManagedScheduleEntry(
                record = record,
                rootAgentId = session.rootAgentId,
                sessionName = session.name,
                cwd = session.cwd,
                environmentId = session.environmentId,
                sessionRunning = session.running,
                sessionHasPendingAsk = session.hasPendingAsk,
                environmentOnline = session.environmentOnline,
                sessionCompletionStatus = session.completionStatus,
                createdAt = session.createdAt,
                updatedAt = session.updatedAt,
            )
        }
    }

    private suspend fun project(rows: List<CatalogRow>, running: Set<AgentId>): List<UnifiedSessionEntry> {
        if (rows.isEmpty()) return emptyList()
        val live = readActivity(rows.map { it.rootAgentId }, running)
        return rows.map { row ->
            UnifiedSessionEntry(
                rootAgentId = row.rootAgentId,
                runnerKind = row.runnerKind,
                name = row.name,
                cwd = row.cwd,
                environmentId = row.environmentId,
                completionStatus = row.completionStatus,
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

    private suspend fun readActivity(agentIds: List<AgentId>, running: Set<AgentId>): Activity {
        val online = bridge.currentHub()?.environments?.value.orEmpty()
            .filter { it.status == EnvironmentStatus.Online }
            .mapTo(hashSetOf()) { it.environmentId.value }
        if (agentIds.isEmpty()) return Activity(running, emptySet(), emptySet(), online)
        val (asks, waits) = database.suspendTransaction(dispatcher) {
            readAgentFacts(agentIds, AgentCommitType.AskUserSnapshot) { payload ->
                (AgentCommitType.AskUserSnapshot.decodePayloadJson(payload) as AskUserSnapshot).entries.any { it.isPending }
            } to readAgentFacts(agentIds, AgentCommitType.UnstableSnapshot) { payload ->
                (AgentCommitType.UnstableSnapshot.decodePayloadJson(payload) as UnstableSnapshot).events.any { it is PendingAwaitRecord }
            }
        }
        return Activity(running, asks, waits, online)
    }

}

private const val DefaultIdleLimit = 20

private inline fun <T> List<T>.pageIdle(
    limit: Int,
    hiddenTail: Int,
    status: (T) -> TaskSessionStatus,
): Pair<List<T>, Int> {
    var idle = 0
    val page = filter { status(it) != TaskSessionStatus.Idle || idle++ < limit }
    return page to (hiddenTail.toLong() + (idle - limit).coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun JdbcTransaction.readGroupHeads(running: Set<AgentId>): List<UnifiedSessionGroupSummary> {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            SELECT cwd_environment, cwd_path, archived, scheduled, bool_or(running), max(updated_at)
            FROM (
                SELECT s.cwd_environment, s.cwd_path, s.updated_at,
                       a.completion_status IS NOT NULL AS archived,
                       EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id) AS scheduled,
                       s.root_agent_id = ANY(?) AS running
                FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id
            ) roots
            GROUP BY cwd_environment, cwd_path, archived, scheduled
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.executeQuery().use { rows ->
                val groups = linkedMapOf<Pair<String, String?>, MutableList<UnifiedSessionGroupPartition>>()
                while (rows.next()) {
                    val key = rows.getString(1) to rows.getString(2)
                    groups.getOrPut(key) { mutableListOf() }.add(
                        UnifiedSessionGroupPartition(
                            rows.getBoolean(3), rows.getBoolean(4), rows.getBoolean(5),
                            rows.getObject(6, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                        ),
                    )
                }
                groups.map { (key, partitions) ->
                    UnifiedSessionGroupSummary(
                        environmentId = key.first,
                        cwd = key.second,
                        latestUpdatedAt = partitions.mapNotNull { it.latestUpdatedAt }.maxOrNull(),
                        hasRunning = partitions.any { it.hasRunning },
                        hasDefaultVisible = partitions.any { !it.archived && !it.scheduled },
                        hasArchivedOnly = partitions.any { it.archived && !it.scheduled },
                        hasScheduledOnly = partitions.any { !it.archived && it.scheduled },
                        hasArchivedAndScheduled = partitions.any { it.archived && it.scheduled },
                        partitions = partitions.sortedWith(compareBy({ it.archived }, { it.scheduled })),
                    )
                }.sortedWith(compareByDescending<UnifiedSessionGroupSummary> { it.latestUpdatedAt }
                    .thenBy { it.environmentId }.thenBy { it.cwd })
            }
        }
    } finally {
        ids.free()
    }
}

internal fun taskStatus(hasPendingAsk: Boolean, running: Boolean, awaitingEvent: Boolean): TaskSessionStatus = when {
    hasPendingAsk -> TaskSessionStatus.AwaitingReply
    running -> TaskSessionStatus.Running
    awaitingEvent -> TaskSessionStatus.AwaitingEvent
    else -> TaskSessionStatus.Idle
}

private fun visibility(includeArchived: Boolean, includeScheduled: Boolean): Op<Boolean> =
    (if (includeArchived) Op.TRUE else AgentsTable.completionStatus.isNull()) and
        (if (includeScheduled) Op.TRUE else not(HasSchedule))

private fun JdbcTransaction.readRows(filter: Op<Boolean>, limit: Int?): Pair<List<CatalogRow>, Int> {
    val scheduled = HasSchedule
    val columns = SessionsTable.columns + AgentsTable.providerConfig + AgentsTable.completionStatus + scheduled
    val query = CatalogAgents.select(columns)
        .where { filter }
        .orderBy(SessionsTable.updatedAt to SortOrder.DESC_NULLS_LAST, SessionsTable.rootAgentId to SortOrder.DESC)
    val visible = if (limit == 0) emptyList() else (if (limit == null) query else query.limit(limit))
        .map { it.catalogRow(it[scheduled]) }
    val total = if (limit != null && visible.size == limit) {
        val count = SessionsTable.rootAgentId.count()
        CatalogAgents.select(count).where { filter }.single()[count]
    } else visible.size.toLong()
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
    completionStatus = this[AgentsTable.completionStatus]?.let(AgentCompletionOutcome::fromWireName),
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
            SELECT u.agent_id, latest.payload_json
            FROM unnest(?::integer[]) AS u(agent_id)
            CROSS JOIN LATERAL (
                SELECT payload_json FROM agent_commits
                WHERE agent_id = u.agent_id AND type = ?
                ORDER BY commit_index DESC, ordinal DESC LIMIT 1
            ) latest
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
