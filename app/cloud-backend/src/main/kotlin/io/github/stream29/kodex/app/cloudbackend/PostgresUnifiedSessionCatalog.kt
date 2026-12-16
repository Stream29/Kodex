@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleTriggerAndRecord
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DefaultCatalogPageLimit
import io.github.stream29.kodex.app.sessioncatalog.contract.Key
import io.github.stream29.kodex.app.sessioncatalog.contract.Page
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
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
import io.github.stream29.kodex.rpc.server.toSubagentSummary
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
    private suspend fun <T> withCatalog(
        agentIds: List<AgentId>? = null,
        read: Connection.(Set<AgentId>) -> T,
    ): T {
        val running = sessions.readRunningAgents(agentIds)
        return database.suspendTransaction(dispatcher) {
            val jdbc = connection.connection as Connection
            jdbc.isReadOnly = true
            jdbc.read(running)
        }
    }

    suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult = when (query) {
        CatalogReadQuery.GroupsOnly -> CatalogReadResult.GroupsOnly(groupHeads())
        is CatalogReadQuery.GroupPage -> CatalogReadResult.GroupPage(groupPage(query.query))
        is CatalogReadQuery.View -> {
            val online = onlineEnvironments()
            withCatalog { running ->
                // Expansion depends on the heads. Both queries must see the same lifecycle and ordering.
                createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY") }
                val groups = groupHeads(running)
                val pages = pages(query.expandedLimits(groups), query.showArchived, query.showScheduled, running, online)
                CatalogReadResult.View(groups, pages)
            }
        }
    }

    suspend fun groupHeads(): List<UnifiedSessionGroupSummary> = withCatalog { groupHeads(it) }

    private fun Connection.groupHeads(running: Set<AgentId>): List<UnifiedSessionGroupSummary> =
        withIds(running) { ids ->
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
                    val groups = linkedMapOf<Key, MutableMap<SessionLifecycleKind, UnifiedSessionGroupPartition>>()
                    while (rows.next()) {
                        val key = Key(rows.getString(1), rows.getString(2))
                        val kind = SessionLifecycleKind.fromWireName(rows.getString(3))
                        groups.getOrPut(key) { linkedMapOf() }[kind] = UnifiedSessionGroupPartition(
                            hasRunning = rows.getBoolean(4),
                            hasError = rows.getBoolean(5),
                            latestUpdatedAt = rows.instant(6),
                        )
                    }
                    groups.map { (key, partitions) ->
                        UnifiedSessionGroupSummary(key.environmentId, key.cwd, partitions)
                    }.sortedWith(
                        compareByDescending<UnifiedSessionGroupSummary> { summary ->
                            summary.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
                        }.thenBy { it.environmentId }.thenBy { it.cwd },
                    )
                }
            }
        }

    suspend fun groupPage(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val online = onlineEnvironments()
        val key = Key(query.environmentId.trim(), query.cwd)
        return withCatalog { running ->
            pages(mapOf(key to (query.limit ?: DefaultCatalogPageLimit)), query.includeArchived,
                query.includeScheduled, running, online).single().page
        }
    }

    /** One lateral slice per expanded group; only chosen rows need their full provider config. */
    private fun Connection.pages(
        limits: Map<Key, Int>,
        includeArchived: Boolean,
        includeScheduled: Boolean,
        running: Set<AgentId>,
        online: Set<String>,
    ): List<Page> {
        if (limits.isEmpty()) return emptyList()
        val keys = limits.keys.toList()
        return prepareStatement(
            """
            WITH requested AS (
                SELECT * FROM unnest(?::text[], ?::text[], ?::integer[]) WITH ORDINALITY
                    AS r(environment, path, page_size, seq)
            )
            SELECT p.hidden, s.root_agent_id, a.provider_config, a.cwd_environment, a.cwd_path, s.name,
                   s.archived_at, a.frontier_kind, a.has_pending_ask, s.created_at, s.updated_at,
                   EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id), r.seq
            FROM requested r
            CROSS JOIN LATERAL (
                WITH visible AS (
                    SELECT s.root_agent_id, s.updated_at
                    FROM agents a JOIN sessions s ON s.root_agent_id = a.agent_id
                    WHERE a.parent_agent_id IS NULL AND a.cwd_environment = r.environment
                      AND a.cwd_path IS NOT DISTINCT FROM r.path
                      AND (? OR s.archived_at IS NULL)
                      AND (? OR NOT EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id))
                ), limited AS (
                    SELECT root_agent_id FROM visible
                    ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT r.page_size
                )
                SELECT l.root_agent_id, greatest(0, totals.n - r.page_size) AS hidden
                FROM (SELECT count(*) AS n FROM visible) totals LEFT JOIN limited l ON TRUE
            ) p
            LEFT JOIN sessions s ON s.root_agent_id = p.root_agent_id
            LEFT JOIN agents a ON a.agent_id = p.root_agent_id
            ORDER BY r.seq, s.updated_at DESC NULLS LAST, s.root_agent_id DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setBoolean(4, includeArchived)
            statement.setBoolean(5, includeScheduled)
            withArray("text", keys.map { it.environmentId }.toTypedArray()) { envs ->
                statement.setArray(1, envs)
                withArray("text", keys.map { it.cwd }.toTypedArray()) { paths ->
                    statement.setArray(2, paths)
                    withArray("integer", limits.values.toTypedArray()) { sizes ->
                        statement.setArray(3, sizes)
                        statement.executeQuery().use { it.readPages(running, online, keys.size) }
                    }
                }
            }
        }.mapIndexed { index, (entries, hidden) ->
            val key = keys[index]
            Page(key, UnifiedSessionGroupPage(key.environmentId, entries, hidden))
        }
    }

    suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val limit = query.idleLimit ?: DefaultIdleLimit
        require(limit >= 0) { "idleLimit must not be negative: $limit" }
        val online = onlineEnvironments()
        val (entries, hidden) = withCatalog { running ->
            prepareStatement(
                """
                WITH visible AS (
                    SELECT s.root_agent_id, s.updated_at, (NOT a.has_pending_ask AND NOT (a.agent_id = ANY(?))
                        AND a.frontier_kind NOT IN ('await_pending', 'error')) AS capped
                    FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id
                    WHERE a.parent_agent_id IS NULL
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
                       EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id), 1 AS seq
                FROM counts LEFT JOIN chosen c ON TRUE
                LEFT JOIN sessions s ON s.root_agent_id = c.root_agent_id
                LEFT JOIN agents a ON a.agent_id = c.root_agent_id
                ORDER BY s.updated_at DESC NULLS LAST, s.root_agent_id DESC
                """.trimIndent(),
            ).use { statement ->
                statement.setBoolean(2, query.includeArchived)
                statement.setBoolean(3, query.includeScheduled)
                statement.setInt(4, limit)
                withIds(running) { ids ->
                    statement.setArray(1, ids)
                    statement.executeQuery().use { it.readPages(running, online, 1).single() }
                }
            }
        }
        return UnifiedTasksSnapshot(entries.sortedWith(
            compareBy<UnifiedSessionEntry> { it.taskStatus }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.rootAgentId.value },
        ), hidden)
    }

    suspend fun readTabs(query: TabsQuery): TabsSnapshot {
        if (query.agentIds.isEmpty()) return TabsSnapshot(emptyList())
        return withCatalog(query.agentIds) { running ->
            withIds(query.agentIds) { ids ->
                prepareStatement(
                    """
                    SELECT r.id, a.root_agent_id, a.parent_agent_id, a.cwd_environment, a.cwd_path,
                           a.completion_status, a.frontier_kind, s.name, s.archived_at,
                           EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id),
                           settings.name
                    FROM unnest(?::integer[]) WITH ORDINALITY AS r(id, seq)
                    LEFT JOIN agents a ON a.agent_id = r.id
                    LEFT JOIN sessions s ON s.root_agent_id = a.agent_id AND a.parent_agent_id IS NULL
                    LEFT JOIN LATERAL (
                        SELECT payload_json::json ->> 'name' AS name FROM agent_commits
                        WHERE a.parent_agent_id IS NOT NULL AND agent_id = a.agent_id AND type = ?
                        ORDER BY commit_index DESC, ordinal DESC LIMIT 1
                    ) settings ON TRUE
                    ORDER BY r.seq
                    """.trimIndent(),
                ).use { statement ->
                    statement.setArray(1, ids)
                    statement.setString(2, AgentCommitType.SettingsSnapshot.wireName)
                    statement.executeQuery().use { rows ->
                        TabsSnapshot(buildList {
                            while (rows.next()) add(rows.tab(running))
                        })
                    }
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
        fun summary(row: StoredAgentSummary) = row.toSubagentSummary(running, online)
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
        return withCatalog { running ->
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

private fun ResultSet.tab(running: Set<AgentId>): TabLookup {
    val agent = AgentId(getInt(1))
    val root = getInt(2)
    if (wasNull()) return TabLookup.NotFound(agent)
    val parent = getInt(3).let { if (wasNull()) null else AgentId(it) }
    return TabLookup.Found(
        agentId = agent,
        rootAgentId = AgentId(root),
        parentAgentId = parent,
        name = if (parent == null) getString(8)?.takeIf(String::isNotBlank) else getString(11),
        cwd = AgentCwd(getString(4), getString(5)),
        lifecycle = if (parent == null) SessionLifecycle.fromFacts(instant(9), getBoolean(10)) else null,
        completionStatus = getString(6)?.let(AgentCompletionOutcome::fromWireName),
        running = agent in running,
        hasError = ExecutionFrontierKind.fromWireName(getString(7)).isError,
    )
}

private fun ResultSet.readPages(
    running: Set<AgentId>,
    online: Set<String>,
    count: Int,
): List<Pair<List<UnifiedSessionEntry>, Int>> {
    val entries = List(count) { mutableListOf<UnifiedSessionEntry>() }
    val hidden = IntArray(count) { -1 }
    while (next()) {
        val page = getInt(13) - 1
        hidden[page] = getLong(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val id = getInt(2)
        if (wasNull()) continue
        val root = AgentId(id)
        val provider = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), getString(3))
        val frontier = ExecutionFrontierKind.fromWireName(getString(8))
        val environmentId = getString(4)
        entries[page] += UnifiedSessionEntry(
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
    }
    return entries.mapIndexed { index, rows ->
        check(hidden[index] >= 0) // Even a zero-limit page has one aggregate row.
        rows to hidden[index]
    }
}

private inline fun <T> Connection.withIds(ids: Collection<AgentId>, block: (java.sql.Array) -> T): T =
    withArray("integer", ids.map { it.value }.toTypedArray(), block)

private inline fun <T> Connection.withArray(type: String, values: Array<out Any?>, block: (java.sql.Array) -> T): T {
    val ids = createArrayOf(type, values)
    try {
        return block(ids)
    } finally {
        ids.free()
    }
}

private fun ResultSet.instant(column: Int): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
