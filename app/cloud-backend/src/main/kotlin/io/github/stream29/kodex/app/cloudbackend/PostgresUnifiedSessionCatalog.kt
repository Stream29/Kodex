@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleRow
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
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
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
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
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.isNull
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
    val lifecycle: SessionLifecycle,
    val completionStatus: AgentCompletionOutcome?,
    val frontierKind: ExecutionFrontierKind,
    val hasPendingAsk: Boolean,
    val createdAt: Instant?,
    val updatedAt: Instant?,
    val clientConfigId: String?,
) {
    fun toUnifiedEntry(running: Set<AgentId>, online: Set<String>): UnifiedSessionEntry = UnifiedSessionEntry(
        rootAgentId = rootAgentId,
        runnerKind = runnerKind,
        name = name,
        cwd = cwd,
        environmentId = environmentId,
        lifecycle = lifecycle,
        completionStatus = completionStatus,
        running = rootAgentId in running,
        hasPendingAsk = hasPendingAsk,
        awaitingEvent = frontierKind.isAwaitPending,
        hasError = frontierKind.isError,
        environmentOnline = environmentId in online,
        createdAt = createdAt,
        updatedAt = updatedAt,
        clientConfigId = clientConfigId,
    )
}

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
        val running = sessions.readRunningAgents()
        val online = onlineEnvironments()
        val filter = (SessionsTable.cwdEnvironment eq query.environmentId) and
            (if (cwd == null) SessionsTable.cwdPath.isNull() else SessionsTable.cwdPath eq cwd) and
            visibility(query.includeArchived, query.includeScheduled)
        val (rows, hidden) = database.suspendTransaction(dispatcher) { readRows(filter, query.limit ?: 5) }
        return UnifiedSessionGroupPage(query.environmentId, rows.map { it.toUnifiedEntry(running, online) }, hidden)
    }

    suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val running = sessions.readRunningAgents()
        val online = onlineEnvironments()
        val limit = query.idleLimit ?: DefaultIdleLimit
        require(limit >= 0) { "idleLimit must not be negative: $limit" }
        val (rows, hiddenIdleCount) = database.suspendTransaction(dispatcher) {
            readTaskRows(
                includeArchived = query.includeArchived,
                includeScheduled = query.includeScheduled,
                idleLimit = limit,
                running = running,
            )
        }
        val entries = rows.map { it.toUnifiedEntry(running, online) }.sortedWith(
            compareBy<UnifiedSessionEntry> { it.taskStatus }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.rootAgentId.value },
        )
        return UnifiedTasksSnapshot(entries, hiddenIdleCount)
    }

    suspend fun subagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot? {
        val limit = query.idleLimit ?: DefaultIdleLimit
        val running = if (query.metadataOnly) emptySet() else sessions.readRunningAgents()
        val online = onlineEnvironments()
        val neighborhood = sessions.readAgentNeighborhood(
            agentId, query.includeCompleted, limit, running, query.metadataOnly,
        ) ?: return null
        fun summary(row: StoredAgentSummary): SubagentSummary {
            val agent = row.identity
            val isRunning = agent.agentId in running
            return SubagentSummary(
                agentId = agent.agentId,
                parentAgentId = agent.parentAgentId,
                rootAgentId = agent.rootAgentId,
                name = row.name,
                cwd = row.cwd,
                providerConfig = row.providerConfig,
                status = TaskSessionStatus.fromFacts(
                    hasPendingAsk = row.hasPendingAsk,
                    running = isRunning,
                    awaitingEvent = row.awaitingEvent,
                    hasError = row.hasError,
                ),
                running = isRunning,
                completionStatus = agent.completionStatus,
                updatedAt = row.updatedAt,
                online = row.cwd.environmentId in online,
                createdAt = row.createdAt,
                hasError = row.hasError,
            )
        }
        val children = neighborhood.children.map(::summary).sortedWith(
            compareBy<SubagentSummary> { it.status }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.agentId.value },
        )
        return SubagentsSnapshot(
            children = children,
            parent = neighborhood.parent?.let(::summary),
            hiddenIdleCount = neighborhood.hiddenIdleCount,
            selected = neighborhood.selected?.let(::summary),
            selectedSessionLifecycle = neighborhood.selectedSessionLifecycle,
        )
    }

    suspend fun managedSchedules(): List<ManagedScheduleEntry> {
        val running = sessions.readRunningAgents()
        val online = onlineEnvironments()
        val rows = database.suspendTransaction(dispatcher) {
            CatalogAgents.join(SchedulesTable, JoinType.INNER, SessionsTable.rootAgentId, SchedulesTable.rootAgentId)
                .selectAll()
                .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
                .map { decodeScheduleRow(it) to it.catalogRow(hasSchedule = true) }
        }
        return rows.map { (record, row) ->
            val session = row.toUnifiedEntry(running, online)
            ManagedScheduleEntry(
                record = record,
                rootAgentId = session.rootAgentId,
                sessionName = session.name,
                cwd = session.cwd,
                environmentId = session.environmentId,
                sessionRunning = session.running,
                sessionHasPendingAsk = session.hasPendingAsk,
                sessionHasError = session.hasError,
                environmentOnline = session.environmentOnline,
                sessionCompletionStatus = session.completionStatus,
                createdAt = session.createdAt,
                updatedAt = session.updatedAt,
            )
        }
    }

    private fun onlineEnvironments(): Set<String> = bridge.currentHub()?.environments?.value.orEmpty()
        .filter { it.status == EnvironmentStatus.Online }
        .mapTo(hashSetOf()) { it.environmentId.value }
}

private const val DefaultIdleLimit = 20

private fun JdbcTransaction.readGroupHeads(running: Set<AgentId>): List<UnifiedSessionGroupSummary> {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            SELECT cwd_environment,
                   cwd_path,
                   lifecycle_kind,
                   bool_or(running) AS has_running,
                   bool_or(has_error) AS has_error,
                   max(updated_at) AS latest_updated_at
            FROM (
                SELECT s.cwd_environment,
                       s.cwd_path,
                       s.updated_at,
                       CASE
                           WHEN s.archived_at IS NOT NULL THEN 'archived'
                           WHEN EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id) THEN 'scheduled'
                           ELSE 'active'
                       END AS lifecycle_kind,
                       s.root_agent_id = ANY(?) AS running,
                       a.frontier_kind = 'error' AS has_error
                FROM sessions s
                JOIN agents a ON a.agent_id = s.root_agent_id
            ) roots
            GROUP BY cwd_environment, cwd_path, lifecycle_kind
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.executeQuery().use { rows ->
                val groups = linkedMapOf<Pair<String, String?>, LinkedHashMap<SessionLifecycleKind, UnifiedSessionGroupPartition>>()
                while (rows.next()) {
                    val key = rows.getString(1) to rows.getString(2)
                    val kind = SessionLifecycleKind.fromWireName(rows.getString(3))
                    groups.getOrPut(key) { linkedMapOf() }[kind] = UnifiedSessionGroupPartition(
                        hasRunning = rows.getBoolean(4),
                        hasError = rows.getBoolean(5),
                        latestUpdatedAt = rows.getObject(6, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                    )
                }
                groups.map { (key, partitions) ->
                    UnifiedSessionGroupSummary(
                        environmentId = key.first,
                        cwd = key.second,
                        partitions = partitions,
                    )
                }.sortedWith(
                    compareByDescending<UnifiedSessionGroupSummary> { summary ->
                        summary.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
                    }.thenBy { it.environmentId }.thenBy { it.cwd },
                )
            }
        }
    } finally {
        ids.free()
    }
}

private fun JdbcTransaction.readTaskRows(
    includeArchived: Boolean,
    includeScheduled: Boolean,
    idleLimit: Int,
    running: Set<AgentId>,
): Pair<List<CatalogRow>, Int> {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            WITH args AS (
                SELECT ?::integer[] AS running,
                       ?::boolean AS include_archived,
                       ?::boolean AS include_scheduled,
                       ?::integer AS idle_limit
            ), visible AS (
                SELECT s.root_agent_id,
                       a.provider_config,
                       s.cwd_environment,
                       s.cwd_path,
                       s.name,
                       s.archived_at,
                       a.completion_status,
                       a.frontier_kind,
                       a.has_pending_ask,
                       s.created_at,
                       s.updated_at,
                       EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id) AS has_schedule,
                       (
                           NOT a.has_pending_ask
                           AND NOT (s.root_agent_id = ANY(args.running))
                           AND a.frontier_kind NOT IN ('await_pending', 'error')
                       ) AS is_idle
                FROM sessions s
                JOIN agents a ON a.agent_id = s.root_agent_id
                CROSS JOIN args
                WHERE (args.include_archived OR s.archived_at IS NULL)
                  AND (args.include_scheduled OR NOT EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id))
            ), paged_idle AS (
                SELECT *
                FROM visible
                WHERE is_idle AND (SELECT idle_limit > 0 FROM args)
                ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC
                LIMIT (SELECT idle_limit FROM args)
            ), chosen AS (
                SELECT * FROM visible WHERE NOT is_idle
                UNION ALL
                SELECT * FROM paged_idle
            ), idle_counts AS (
                SELECT (SELECT count(*) FROM visible WHERE is_idle) - (SELECT count(*) FROM paged_idle) AS hidden_idle_count
            )
            SELECT c.root_agent_id,
                   c.provider_config,
                   c.cwd_environment,
                   c.cwd_path,
                   c.name,
                   c.archived_at,
                   c.completion_status,
                   c.frontier_kind,
                   c.has_pending_ask,
                   c.created_at,
                   c.updated_at,
                   c.has_schedule,
                   ic.hidden_idle_count
            FROM idle_counts ic
            LEFT JOIN chosen c ON TRUE
            ORDER BY c.updated_at DESC NULLS LAST, c.root_agent_id DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.setBoolean(2, includeArchived)
            statement.setBoolean(3, includeScheduled)
            statement.setInt(4, idleLimit)
            statement.executeQuery().use { rows ->
                val result = mutableListOf<CatalogRow>()
                var hidden = 0
                while (rows.next()) {
                    hidden = rows.getLong(13).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                    val rootId = rows.getInt(1)
                    if (rows.wasNull()) continue
                    val provider = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(2))
                    val archivedAt = rows.getObject(6, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
                    val hasSchedule = rows.getBoolean(12)
                    result += CatalogRow(
                        rootAgentId = AgentId(rootId),
                        runnerKind = when (provider) {
                            is AgentProviderConfig.Acp -> SessionRunnerKind.Acp
                            is AgentProviderConfig.Responses -> SessionRunnerKind.Responses
                        },
                        environmentId = rows.getString(3),
                        cwd = rows.getString(4),
                        name = rows.getString(5),
                        lifecycle = SessionLifecycle.fromFacts(archivedAt, hasSchedule),
                        completionStatus = rows.getString(7)?.let(AgentCompletionOutcome::fromWireName),
                        frontierKind = ExecutionFrontierKind.fromWireName(rows.getString(8)),
                        hasPendingAsk = rows.getBoolean(9),
                        createdAt = rows.getObject(10, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                        updatedAt = rows.getObject(11, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                        clientConfigId = (provider as? AgentProviderConfig.Acp)?.clientConfigId,
                    )
                }
                result to hidden
            }
        }
    } finally {
        ids.free()
    }
}

internal fun taskStatus(
    hasPendingAsk: Boolean,
    running: Boolean,
    awaitingEvent: Boolean,
    hasError: Boolean = false,
): TaskSessionStatus = TaskSessionStatus.fromFacts(
    hasPendingAsk = hasPendingAsk,
    running = running,
    awaitingEvent = awaitingEvent,
    hasError = hasError,
)

private fun visibility(includeArchived: Boolean, includeScheduled: Boolean): Op<Boolean> =
    (if (includeArchived) Op.TRUE else SessionsTable.archivedAt.isNull()) and
        (if (includeScheduled) Op.TRUE else not(HasSchedule))

private fun JdbcTransaction.readRows(filter: Op<Boolean>, limit: Int?): Pair<List<CatalogRow>, Int> {
    val scheduled = HasSchedule
    val columns = SessionsTable.columns +
        AgentsTable.providerConfig +
        AgentsTable.completionStatus +
        AgentsTable.frontierKind +
        AgentsTable.hasPendingAsk +
        scheduled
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
    lifecycle = SessionLifecycle.fromFacts(this[SessionsTable.archivedAt], hasSchedule),
    completionStatus = this[AgentsTable.completionStatus]?.let(AgentCompletionOutcome::fromWireName),
    frontierKind = ExecutionFrontierKind.fromWireName(this[AgentsTable.frontierKind]),
    hasPendingAsk = this[AgentsTable.hasPendingAsk],
    createdAt = this[SessionsTable.createdAt],
    updatedAt = this[SessionsTable.updatedAt],
    clientConfigId = (this[AgentsTable.providerConfig] as? AgentProviderConfig.Acp)?.clientConfigId,
)
