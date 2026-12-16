@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleTriggerAndRecord
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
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
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/** Queries unified persisted sessions (Responses + ACP) and samples live facts; never acquires a session owner. */
internal class PostgresUnifiedSessionCatalog(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val sessions: PostgresKodexSessionRepository,
    private val bridge: CloudEnvironmentRuntimeBridge,
    scope: CoroutineScope? = null,
    catalogWakeups: Flow<Unit>? = null,
    private val fallbackRefreshInterval: Duration = DefaultCatalogFallbackRefreshInterval,
) : AutoCloseable {
    init {
        require(fallbackRefreshInterval.isPositive()) {
            "fallbackRefreshInterval must be positive: $fallbackRefreshInterval"
        }
    }

    private val mutableChangesNonce = MutableStateFlow(0L)
    val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

    private val wakeCollectorJob: Job? = if (scope != null && catalogWakeups != null) {
        val signals = Channel<Unit>(Channel.CONFLATED)
        scope.launch(CoroutineName("cloud-catalog-wakeups")) {
            val forwarder = launch(CoroutineName("cloud-catalog-wakeup-forwarder")) {
                catalogWakeups.collect { signals.trySend(Unit) }
            }
            try {
                while (isActive) {
                    val signalled = if (fallbackRefreshInterval.isFinite()) {
                        withTimeoutOrNull(fallbackRefreshInterval) { signals.receive() }
                    } else {
                        signals.receive()
                    }
                    if (signalled != null || fallbackRefreshInterval.isFinite()) {
                        mutableChangesNonce.update { it + 1L }
                    }
                }
            } finally {
                forwarder.cancel()
            }
        }
    } else {
        null
    }

    suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            wakeCollectorJob?.cancelAndJoin()
        }
    }

    override fun close() {
        wakeCollectorJob?.cancel()
    }

    // Sample Redis once before borrowing the connection. SQL filtering and the returned rows use the same set.
    private suspend fun <T> readCatalog(read: Connection.(Set<AgentId>) -> T): T {
        val running = sessions.readRunningAgents()
        return database.suspendTransaction(dispatcher) {
            val jdbc = connection.connection as Connection
            jdbc.isReadOnly = true
            jdbc.read(running)
        }
    }

    suspend fun groupHeads(): List<UnifiedSessionGroupSummary> = readCatalog { running ->
        withRunningIds(running) { ids ->
            prepareStatement(
                """
                SELECT cwd_environment, cwd_path, session_lifecycle,
                       bool_or(root_agent_id = ANY(?)), bool_or(frontier_is_error), max(updated_at)
                FROM session_catalog_view
                GROUP BY cwd_environment, cwd_path, session_lifecycle
                """.trimIndent(),
            ).use { statement ->
                statement.setArray(1, ids)
                statement.executeQuery().use { rows ->
                    val groups = linkedMapOf<Pair<String, String>, MutableMap<SessionLifecycleKind, UnifiedSessionGroupPartition>>()
                    while (rows.next()) {
                        val key = rows.getString(1) to rows.getString(2)
                        val kind = SessionLifecycleKind.fromWireName(rows.getString(3))
                        groups.getOrPut(key) { linkedMapOf() }[kind] = UnifiedSessionGroupPartition(
                            hasRunning = rows.getBoolean(4),
                            hasError = rows.getBoolean(5),
                            latestUpdatedAt = rows.instant(6),
                        )
                    }
                    groups.map { (key, partitions) ->
                        UnifiedSessionGroupSummary(key.first, key.second, partitions)
                    }.sortedWith(
                        compareByDescending<UnifiedSessionGroupSummary> { summary ->
                            summary.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
                        }.thenBy { it.environmentId }.thenBy { it.cwd },
                    )
                }
            }
        }
    }

    suspend fun groupPage(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val (entries, hidden) = page(query.includeArchived, query.includeScheduled, query.limit ?: 5, query)
        return UnifiedSessionGroupPage(query.environmentId, entries, hidden)
    }

    suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val limit = query.idleLimit ?: DefaultIdleLimit
        require(limit >= 0) { "idleLimit must not be negative: $limit" }
        val (entries, hidden) = page(query.includeArchived, query.includeScheduled, limit, group = null)
        return UnifiedTasksSnapshot(entries.sortedWith(
            compareBy<UnifiedSessionEntry> { it.taskStatus }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.rootAgentId.value },
        ), hidden)
    }

    /** A group caps all rows; Tasks caps only Idle. Count and page use one statement, even at limit zero. */
    private suspend fun page(
        includeArchived: Boolean,
        includeScheduled: Boolean,
        limit: Int,
        group: UnifiedSessionGroupQuery?,
    ): Pair<List<UnifiedSessionEntry>, Int> {
        val online = onlineEnvironments()
        val capped = if (group != null) "TRUE" else """
            NOT a.has_pending_ask AND NOT (a.agent_id = ANY(?))
            AND a.frontier_kind NOT IN ('await_pending', 'error')
        """.trimIndent()
        val workspace = if (group == null) "" else "AND a.cwd_environment = ? AND a.cwd_path = ?"
        return readCatalog { running ->
            prepareStatement(
                """
                WITH visible AS (
                    SELECT s.root_agent_id, s.updated_at, ($capped) AS capped
                    FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id
                    WHERE a.parent_agent_id IS NULL $workspace
                      AND (? OR s.archived_at IS NULL)
                      AND (? OR NOT EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id))
                ), limited AS (
                    SELECT root_agent_id FROM visible WHERE capped
                    ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT ?
                ), chosen AS (
                    SELECT root_agent_id FROM visible WHERE NOT capped
                    UNION ALL SELECT root_agent_id FROM limited
                ), counts AS (
                    SELECT count(*) - (SELECT count(*) FROM limited) AS hidden FROM visible WHERE capped
                )
                SELECT counts.hidden, s.root_agent_id, a.provider_config, a.cwd_environment, a.cwd_path, s.name,
                       s.archived_at, a.frontier_kind, a.has_pending_ask, s.created_at, s.updated_at,
                       EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id)
                FROM counts LEFT JOIN chosen c ON TRUE
                LEFT JOIN sessions s ON s.root_agent_id = c.root_agent_id
                LEFT JOIN agents a ON a.agent_id = c.root_agent_id
                ORDER BY s.updated_at DESC NULLS LAST, s.root_agent_id DESC
                """.trimIndent(),
            ).use { statement ->
                val start = if (group == null) 2 else 3
                statement.setBoolean(start, includeArchived)
                statement.setBoolean(start + 1, includeScheduled)
                statement.setInt(start + 2, limit)
                fun execute() = statement.executeQuery().use { it.readPage(running, online) }
                if (group != null) {
                    statement.setString(1, group.environmentId)
                    statement.setString(2, group.cwd)
                    execute()
                } else withRunningIds(running) { ids ->
                    statement.setArray(1, ids)
                    execute()
                }
            }
        }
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
            return SubagentSummary(
                agentId = agent.agentId,
                parentAgentId = agent.parentAgentId,
                rootAgentId = agent.rootAgentId,
                name = row.name,
                cwd = row.cwd,
                providerConfig = row.providerConfig,
                running = agent.agentId in running,
                completionStatus = agent.completionStatus,
                updatedAt = row.updatedAt,
                online = row.cwd.environmentId in online,
                createdAt = row.createdAt,
                hasPendingAsk = row.hasPendingAsk,
                awaitingEvent = row.awaitingEvent,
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
        val online = onlineEnvironments()
        return readCatalog { running ->
            prepareStatement(
                """
                SELECT sc.schedule_id, sc.root_agent_id, sc.description, sc.created_at,
                       j.scheduled_at, j.cron, j.zone_id, j.fire_seq, j.status, j.last_error,
                       a.cwd_environment, a.cwd_path, s.name, a.frontier_kind, a.has_pending_ask,
                       s.created_at AS session_created_at, s.updated_at
                FROM schedules sc
                JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = sc.schedule_id::text
                JOIN sessions s ON s.root_agent_id = sc.root_agent_id
                JOIN agents a ON a.agent_id = s.root_agent_id
                ORDER BY j.scheduled_at ASC, sc.schedule_id ASC
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            val record = decodeScheduleTriggerAndRecord(rows)
                            val environmentId = rows.getString(11)
                            val frontier = ExecutionFrontierKind.fromWireName(rows.getString(14))
                            add(ManagedScheduleEntry(
                                record = record,
                                rootAgentId = record.agentId,
                                sessionName = rows.getString(13)?.takeIf(String::isNotBlank),
                                cwd = rows.getString(12),
                                environmentId = environmentId,
                                sessionRunning = record.agentId in running,
                                sessionHasPendingAsk = rows.getBoolean(15),
                                sessionAwaitingEvent = frontier.isAwaitPending,
                                sessionHasError = frontier.isError,
                                environmentOnline = environmentId in online,
                                createdAt = rows.instant(16),
                                updatedAt = rows.instant(17),
                            ))
                        }
                    }
                }
            }
        }
    }

    private fun onlineEnvironments(): Set<String> = bridge.currentHub()?.environments?.value.orEmpty()
        .filter { it.status == EnvironmentStatus.Online }
        .mapTo(hashSetOf()) { it.environmentId.value }
}

private const val DefaultIdleLimit = 20
private val DefaultCatalogFallbackRefreshInterval: Duration = 15.seconds

private fun ResultSet.readPage(running: Set<AgentId>, online: Set<String>): Pair<List<UnifiedSessionEntry>, Int> {
    val entries = mutableListOf<UnifiedSessionEntry>()
    check(next()) // The aggregate always returns a row, including for an empty page.
    val hidden = getLong(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    do {
        val id = getInt(2)
        if (wasNull()) break
        val root = AgentId(id)
        val provider = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), getString(3))
        val frontier = ExecutionFrontierKind.fromWireName(getString(8))
        val environmentId = getString(4)
        entries += UnifiedSessionEntry(
            rootAgentId = root,
            runnerKind = when (provider) {
                is AgentProviderConfig.Acp -> SessionRunnerKind.Acp
                is AgentProviderConfig.Responses -> SessionRunnerKind.Responses
            },
            environmentId = environmentId,
            cwd = getString(5),
            name = getString(6)?.takeIf(String::isNotBlank),
            lifecycle = SessionLifecycle.fromFacts(instant(7), getBoolean(12)),
            running = root in running,
            hasPendingAsk = getBoolean(9),
            awaitingEvent = frontier.isAwaitPending,
            hasError = frontier.isError,
            environmentOnline = environmentId in online,
            createdAt = instant(10),
            updatedAt = instant(11),
            clientConfigId = (provider as? AgentProviderConfig.Acp)?.clientConfigId,
        )
    } while (next())
    return entries to hidden
}

private inline fun <T> Connection.withRunningIds(running: Set<AgentId>, block: (java.sql.Array) -> T): T {
    val ids = createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return block(ids)
    } finally {
        ids.free()
    }
}

private fun ResultSet.instant(column: Int): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
