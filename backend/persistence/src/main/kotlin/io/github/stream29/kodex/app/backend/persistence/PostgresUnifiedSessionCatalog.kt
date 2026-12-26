@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.postgres.ScheduleColumns
import io.github.stream29.kodex.agentschedule.postgres.ScheduleJoin
import io.github.stream29.kodex.agentschedule.postgres.ScheduleOrder
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleTriggerAndRecord
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.RunningAgentsTiming
import io.github.stream29.kodex.agentsession.toAgentStateValue
import io.github.stream29.kodex.agentsession.toSubagentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresDiagnosticContext
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.agentstorage.postgres.pendingAskSql
import io.github.stream29.kodex.agentstorage.postgres.rootAgentIdSql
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
import io.github.stream29.kodex.app.sessioncatalog.contract.sessionGroupOrder
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.OffsetDateTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Queries unified persisted sessions (Responses + ACP) and samples live facts; never acquires a session owner. */
public class PostgresUnifiedSessionCatalog(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val sessions: PostgresKodexSessionRepository,
    private val environments: () -> List<EnvironmentDescriptor>,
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
    public val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

    public fun bumpChangesNonce() {
        mutableChangesNonce.update { it + 1L }
    }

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

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            wakeCollectorJob?.cancelAndJoin()
        }
    }

    override fun close() {
        wakeCollectorJob?.cancel()
    }

    private suspend fun <T> withReadOnlyConnection(
        read: Connection.() -> T,
    ): T = database.suspendTransaction(dispatcher) {
        val jdbc = connection.connection as Connection
        jdbc.isReadOnly = true
        jdbc.read()
    }

    // Sample Redis once before borrowing the connection. SQL filtering and the returned rows use the same set.
    private suspend fun <T> withCatalog(
        diag: CatalogReadDiag? = null,
        read: Connection.(Set<AgentId>) -> T,
    ): T {
        diag?.lastStage = "running_agents"
        val running = sessions.readRunningAgents(timing = diag?.runningTiming)
        diag?.lastStage = "catalog_tx"
        return withReadOnlyConnection { read(running) }
    }

    private suspend fun <T> observeCatalogRead(
        op: String,
        branch: String,
        block: suspend (CatalogReadDiag) -> T,
    ): T {
        val existingDiag = currentCoroutineContext()[PostgresDiagnosticContext]
        val diagContext = existingDiag ?: PostgresDiagnosticContext.create()
        val diag = CatalogReadDiag(op = op, branch = branch, requestToken = diagContext.requestToken)
        val startedAt = TimeSource.Monotonic.markNow()
        var outcome = "ok"
        var sqlState = "none"
        return try {
            if (existingDiag != null) {
                block(diag)
            } else {
                withContext(diagContext) { block(diag) }
            }
        } catch (failure: Throwable) {
            outcome = when (failure) {
                is CancellationException -> "cancelled"
                is PostgresFailure -> "pg_${failure.kind.name.lowercase()}"
                else -> "error_${failure::class.simpleName ?: "unknown"}"
            }
            sqlState = extractSqlState(failure) ?: "none"
            throw failure
        } finally {
            val totalMs = startedAt.elapsedNow().inWholeMilliseconds
            if (totalMs >= SlowCatalogReadThresholdMs || outcome != "ok") {
                val stage = diag.runningTiming.failedStage ?: diag.lastStage
                val msg = "catalog_read processGeneration=${PostgresDiagnosticContext.processGeneration} " +
                    "requestToken=${diag.requestToken} " +
                    "monotonicOffsetUs=${PostgresDiagnosticContext.monotonicOffsetUs()} " +
                    "op=${diag.op} branch=${diag.branch} totalMs=$totalMs " +
                    "runningRedisMs=${diag.runningTiming.redisMs} " +
                    "runningTenantFilterMs=${diag.runningTiming.tenantFilterMs} " +
                    "onlineMs=${diag.onlineMs} " +
                    "headsExecuteMs=${diag.headsExecuteMs} headsReadProjectMs=${diag.headsReadProjectMs} " +
                    "pagesExecuteMs=${diag.pagesExecuteMs} pagesReadProjectMs=${diag.pagesReadProjectMs} " +
                    "expandedGroupsBucket=${countBucket(diag.expandedGroupsCount)} " +
                    "activeCountBucket=${countBucket(diag.runningTiming.activeCount)} " +
                    "resultCountBucket=${countBucket(diag.resultCount)} " +
                    "lastStage=$stage outcome=$outcome sqlState=$sqlState"
                if (outcome == "ok") catalogLogger.info { msg } else catalogLogger.warn { msg }
            }
        }
    }

    /** A shared invalidation is only a hint. Compare the caller's own projection before notifying SSE. */
    public suspend fun ownerSnapshot(): String = observeCatalogRead(op = "owner_snapshot", branch = "snapshot") { diag ->
        val online = measureOnlineEnvironments(diag)
        withCatalog(diag) { running ->
            prepareStatement(
                """SELECT md5(coalesce(string_agg(json_build_array(
                          a.agent_id, a.xmin, a.agent_id = ANY(?::integer[]), a.cwd_environment = ANY(?::text[]),
                          s.schedule_id, s.xmin, j.scheduled_at, j.status, j.last_error, c.xmin
                       )::text, ',' ORDER BY a.agent_id, s.schedule_id), ''))
                   FROM agents a LEFT JOIN schedules s ON s.root_agent_id = a.agent_id
                   LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
                   LEFT JOIN acp_client_configs c ON c.config_id = a.provider_config->>'clientConfigId'
                     AND c.tenant_id = a.tenant_id AND (c.owner_kind = 'tenant' OR c.user_id = a.owner_user_id)
                   WHERE $OwnedAgent""",
            ).use { stmt ->
                stmt.bindOwner(3)
                withIds(running) { ids ->
                    withArray("text", online.toTypedArray()) { envs ->
                        stmt.setArray(1, ids)
                        stmt.setArray(2, envs)
                        diag.lastStage = "snapshot_execute"
                        stmt.executeQuery().use { rows ->
                            check(rows.next())
                            diag.resultCount = 1
                            rows.getString(1)
                        }
                    }
                }
            }
        }
    }

    public suspend fun scheduleSummaries(): List<ScheduleSummary> = observeCatalogRead(op = "schedules", branch = "summaries") { diag ->
        withReadOnlyConnection {
            prepareStatement(
                """
                SELECT a.cwd_environment, a.cwd_path, a.name, $ScheduleColumns
                $ScheduleJoin
                JOIN agents a ON a.agent_id = s.root_agent_id
                WHERE $OwnedAgent
                $ScheduleOrder
                """.trimIndent(),
            ).use { statement ->
                statement.bindOwner(1)
                diag.lastStage = "schedules_execute"
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                ScheduleSummary(
                                    record = decodeScheduleTriggerAndRecord(rows),
                                    sessionName = rows.getString(3)?.takeIf(String::isNotBlank),
                                    cwd = rows.getString(2),
                                    environmentId = rows.getString(1),
                                ),
                            )
                        }
                    }.also { diag.resultCount = it.size }
                }
            }
        }
    }

    public suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult = when (query) {
        CatalogReadQuery.GroupsOnly -> observeCatalogRead(op = "read_catalog", branch = "groups") { diag ->
            withCatalog(diag) { running ->
                val groups = groupHeads(running, diag)
                diag.resultCount = groups.size
                CatalogReadResult.GroupsOnly(groups)
            }
        }
        is CatalogReadQuery.GroupPage -> observeCatalogRead(op = "read_catalog", branch = "page") { diag ->
            CatalogReadResult.GroupPage(groupPage(query.query, diag))
        }
        is CatalogReadQuery.View -> observeCatalogRead(op = "read_catalog", branch = "view") { diag ->
            val online = measureOnlineEnvironments(diag)
            withCatalog(diag) { running ->
                // Expansion depends on the heads. Both queries must see the same lifecycle and ordering.
                createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY") }
                val groups = groupHeads(running, diag)
                val expanded = query.expandedLimits(groups)
                diag.expandedGroupsCount = expanded.size
                val pages = pages(expanded, query.showArchived, query.showScheduled, running, online, diag)
                diag.resultCount = groups.size + pages.sumOf { it.page.entries.size }
                CatalogReadResult.View(groups, pages)
            }
        }
    }

    private fun Connection.groupHeads(
        running: Set<AgentId>,
        diag: CatalogReadDiag? = null,
    ): List<UnifiedSessionGroupSummary> =
        withIds(running) { ids ->
            prepareStatement(
                """
                WITH roots AS MATERIALIZED (
                    SELECT a.agent_id AS root_agent_id,
                           a.cwd_environment,
                           a.cwd_path,
                           lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
                           a.updated_at,
                           agent_history_frontier(a.agent_id) AS frontier
                    FROM agents a
                    WHERE a.parent_agent_id IS NULL AND $OwnedAgent
                )
                SELECT cwd_environment, cwd_path, session_lifecycle,
                       bool_or(root_agent_id = ANY(?)),
                       bool_or(frontier = 'error'),
                       max(updated_at),
                       bool_or(frontier = 'await_pending')
                FROM roots
                GROUP BY cwd_environment, cwd_path, session_lifecycle
                """.trimIndent(),
            ).use { statement ->
                statement.bindOwner(1)
                statement.setArray(3, ids)
                diag?.lastStage = "heads_execute"
                val execStart = TimeSource.Monotonic.markNow()
                statement.executeQuery().use { rows ->
                    diag?.headsExecuteMs = execStart.elapsedNow().inWholeMilliseconds
                    diag?.lastStage = "heads_read_project"
                    val readStart = TimeSource.Monotonic.markNow()
                    val groups = linkedMapOf<Pair<String, String>, MutableMap<SessionLifecycleKind, UnifiedSessionGroupPartition>>()
                    while (rows.next()) {
                        val key = rows.getString(1) to rows.getString(2)
                        val kind = SessionLifecycleKind.fromWireName(rows.getString(3))
                        groups.getOrPut(key) { linkedMapOf() }[kind] = UnifiedSessionGroupPartition(
                            hasRunning = rows.getBoolean(4),
                            hasError = rows.getBoolean(5),
                            latestUpdatedAt = rows.instant(6),
                            hasAwaitingEvent = rows.getBoolean(7),
                        )
                    }
                    groups.map { (key, partitions) ->
                        UnifiedSessionGroupSummary(key.first, key.second, partitions)
                    }.sortedWith(sessionGroupOrder).also {
                        diag?.headsReadProjectMs = readStart.elapsedNow().inWholeMilliseconds
                    }
                }
            }
        }

    private suspend fun groupPage(
        query: UnifiedSessionGroupQuery,
        diag: CatalogReadDiag? = null,
    ): UnifiedSessionGroupPage {
        val online = measureOnlineEnvironments(diag)
        val key = Key(query.environmentId.trim(), query.cwd)
        diag?.expandedGroupsCount = 1
        return withCatalog(diag) { running ->
            pages(mapOf(key to (query.limit ?: DefaultCatalogPageLimit)), query.includeArchived,
                query.includeScheduled, running, online, diag).single().page.also { page ->
                diag?.resultCount = page.entries.size
            }
        }
    }

    /** One lateral slice per expanded group; only chosen rows need their full provider config. */
    private fun Connection.pages(
        limits: Map<Key, Int>,
        includeArchived: Boolean,
        includeScheduled: Boolean,
        running: Set<AgentId>,
        online: Set<String>,
        diag: CatalogReadDiag? = null,
    ): List<Page> {
        if (limits.isEmpty()) {
            diag?.pagesExecuteMs = 0L
            diag?.pagesReadProjectMs = 0L
            return emptyList()
        }
        val keys = limits.keys.toList()
        return prepareStatement(
            """
            WITH requested AS (
                SELECT * FROM unnest(?::text[], ?::text[], ?::integer[]) WITH ORDINALITY
                    AS r(environment, path, page_size, seq)
            )
            SELECT p.hidden, a.agent_id, a.provider_config, a.cwd_environment, a.cwd_path, a.name,
                   a.archived_at, agent_history_frontier(a.agent_id), ${pendingAskSql("a.agent_id")}, a.created_at, a.updated_at,
                   a.session_type, r.seq
            FROM requested r
            CROSS JOIN LATERAL (
                WITH visible AS (
                    SELECT a.agent_id AS root_agent_id, a.updated_at
                    FROM agents a
                    WHERE a.parent_agent_id IS NULL AND a.cwd_environment = r.environment
                      AND a.cwd_path IS NOT DISTINCT FROM r.path
                      AND (? OR a.archived_at IS NULL)
                      AND (? OR a.session_type <> 'Root.Scheduled')
                      AND $OwnedAgent
                ), limited AS (
                    SELECT root_agent_id FROM visible
                    ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT r.page_size
                )
                SELECT l.root_agent_id, greatest(0, totals.n - r.page_size) AS hidden
                FROM (SELECT count(*) AS n FROM visible) totals LEFT JOIN limited l ON TRUE
            ) p
            LEFT JOIN agents a ON a.agent_id = p.root_agent_id
            ORDER BY r.seq, a.updated_at DESC NULLS LAST, a.agent_id DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setBoolean(4, includeArchived)
            statement.setBoolean(5, includeScheduled)
            statement.bindOwner(6)
            withArray("text", keys.map { it.environmentId }.toTypedArray()) { envs ->
                statement.setArray(1, envs)
                withArray("text", keys.map { it.cwd }.toTypedArray()) { paths ->
                    statement.setArray(2, paths)
                    withArray("integer", limits.values.toTypedArray()) { sizes ->
                        statement.setArray(3, sizes)
                        diag?.lastStage = "pages_execute"
                        val execStart = TimeSource.Monotonic.markNow()
                        statement.executeQuery().use { rows ->
                            diag?.pagesExecuteMs = execStart.elapsedNow().inWholeMilliseconds
                            diag?.lastStage = "pages_read_project"
                            val readStart = TimeSource.Monotonic.markNow()
                            rows.readPages(running, online, keys.size).also {
                                diag?.pagesReadProjectMs = readStart.elapsedNow().inWholeMilliseconds
                            }
                        }
                    }
                }
            }
        }.mapIndexed { index, (entries, hidden) ->
            val key = keys[index]
            Page(key, UnifiedSessionGroupPage(key.environmentId, entries, hidden))
        }
    }

    public suspend fun tasks(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val limit = query.idleLimit ?: DefaultIdleLimit
        require(limit >= 0) { "idleLimit must not be negative: $limit" }
        return observeCatalogRead(op = "tasks", branch = "tasks") { diag ->
            val online = measureOnlineEnvironments(diag)
            val (entries, hidden) = withCatalog(diag) { running ->
                prepareStatement(
                    """
                    WITH visible AS (
                        SELECT a.agent_id AS root_agent_id, a.updated_at, (NOT ${pendingAskSql("a.agent_id")} AND NOT (a.agent_id = ANY(?))
                            AND agent_history_frontier(a.agent_id) NOT IN ('await_pending', 'error')) AS capped
                        FROM agents a
                        WHERE a.parent_agent_id IS NULL
                          AND (? OR a.archived_at IS NULL)
                          AND (? OR a.session_type <> 'Root.Scheduled')
                          AND $OwnedAgent
                    ), limited AS (
                        SELECT root_agent_id FROM visible WHERE capped
                        ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT ?
                    ), chosen AS (
                        SELECT root_agent_id FROM visible WHERE NOT capped
                        UNION ALL SELECT root_agent_id FROM limited
                    ), counts AS (
                        SELECT count(*) - (SELECT count(*) FROM limited) AS hidden FROM visible WHERE capped
                    )
                    SELECT counts.hidden, a.agent_id, a.provider_config, a.cwd_environment, a.cwd_path, a.name,
                           a.archived_at, agent_history_frontier(a.agent_id), ${pendingAskSql("a.agent_id")}, a.created_at, a.updated_at,
                           a.session_type, 1 AS seq
                    FROM counts LEFT JOIN chosen c ON TRUE
                    LEFT JOIN agents a ON a.agent_id = c.root_agent_id
                    ORDER BY a.updated_at DESC NULLS LAST, a.agent_id DESC
                    """.trimIndent(),
                ).use { statement ->
                    statement.setBoolean(2, query.includeArchived)
                    statement.setBoolean(3, query.includeScheduled)
                    statement.bindOwner(4)
                    statement.setInt(6, limit)
                    withIds(running) { ids ->
                        statement.setArray(1, ids)
                        diag.lastStage = "pages_execute"
                        val execStart = TimeSource.Monotonic.markNow()
                        statement.executeQuery().use { rows ->
                            diag.pagesExecuteMs = execStart.elapsedNow().inWholeMilliseconds
                            diag.lastStage = "pages_read_project"
                            val readStart = TimeSource.Monotonic.markNow()
                            rows.readPages(running, online, 1).single().also {
                                diag.pagesReadProjectMs = readStart.elapsedNow().inWholeMilliseconds
                            }
                        }
                    }
                }
            }
            diag.resultCount = entries.size
            UnifiedTasksSnapshot(entries.sortedWith(
                compareBy<UnifiedSessionEntry> { it.taskStatus }
                    .thenByDescending { it.updatedAt }
                    .thenByDescending { it.rootAgentId.value },
            ), hidden)
        }
    }

    public suspend fun readTabs(query: TabsQuery): TabsSnapshot {
        if (query.agentIds.isEmpty()) return TabsSnapshot(emptyList())
        return observeCatalogRead(op = "read_tabs", branch = "tabs") { diag ->
            withCatalog(diag) { running ->
                createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY") }
                fun lookup(requested: Collection<AgentId>): List<TabLookup> = withIds(requested) { ids ->
                    prepareStatement(
                        """
                        SELECT r.id, COALESCE(${rootAgentIdSql("a.agent_id")}, a.parent_agent_id), a.parent_agent_id,
                               a.cwd_environment, a.cwd_path, a.name, a.archived_at, a.session_type,
                               (a.agent_id IS NOT NULL AND ${pendingAskSql("a.agent_id")}),
                               agent_state.*
                        FROM unnest(?::integer[]) WITH ORDINALITY AS r(id, seq)
                        LEFT JOIN agents a ON a.agent_id = r.id AND $OwnedAgent
                        ${agentStateJoinSql("a.agent_id")}
                        ORDER BY r.seq
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setArray(1, ids)
                        statement.bindOwner(2)
                        diag.lastStage = "pages_execute"
                        val execStart = TimeSource.Monotonic.markNow()
                        statement.executeQuery().use { rows ->
                            val execMs = execStart.elapsedNow().inWholeMilliseconds
                            diag.pagesExecuteMs = if (diag.pagesExecuteMs < 0L) execMs else diag.pagesExecuteMs + execMs
                            diag.lastStage = "pages_read_project"
                            val readStart = TimeSource.Monotonic.markNow()
                            buildList { while (rows.next()) add(rows.tab(running)) }.also {
                                val readMs = readStart.elapsedNow().inWholeMilliseconds
                                diag.pagesReadProjectMs = if (diag.pagesReadProjectMs < 0L) readMs else diag.pagesReadProjectMs + readMs
                            }
                        }
                    }
                }
                val entries = lookup(query.agentIds)
                val parents = entries.mapNotNull { (it as? TabLookup.Found)?.parentAgentId }.toSet() - query.agentIds.toSet()
                val parentEntries = if (parents.isEmpty()) emptyList() else lookup(parents).filterIsInstance<TabLookup.Found>()
                diag.resultCount = entries.size + parentEntries.size
                TabsSnapshot(entries, parentEntries)
            }
        }
    }

    public suspend fun subagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot? {
        require(query.completedLimit >= 0) { "completedLimit must not be negative: ${query.completedLimit}" }
        return observeCatalogRead(op = "subagents", branch = "subagents") { diag ->
            diag.lastStage = "running_agents"
            val running = sessions.readRunningAgents(timing = diag.runningTiming)
            val online = measureOnlineEnvironments(diag)
            diag.lastStage = "neighborhood"
            val queryStart = TimeSource.Monotonic.markNow()
            val neighborhood = sessions.readAgentNeighborhood(
                agentId, query.includeCompleted, query.completedLimit, running,
            )
            diag.pagesExecuteMs = queryStart.elapsedNow().inWholeMilliseconds
            if (neighborhood == null) {
                diag.resultCount = 0
                return@observeCatalogRead null
            }
            fun summary(row: StoredAgentSummary) = row.toSubagentSummary(running, online)
            val children = neighborhood.children.map(::summary)
            diag.resultCount = children.size
            SubagentsSnapshot(
                children = children,
                hiddenCompletedCount = neighborhood.hiddenCompletedCount,
                selectedCwd = neighborhood.selectedCwd,
            )
        }
    }

    public suspend fun managedSchedules(): List<ManagedScheduleEntry> = observeCatalogRead(op = "managed_schedules", branch = "schedules") { diag ->
        val online = measureOnlineEnvironments(diag)
        withCatalog(diag) { running ->
            prepareStatement(
                """
                WITH root_states AS MATERIALIZED (
                    SELECT r.root_agent_id,
                           agent_history_frontier(r.root_agent_id) AS frontier,
                           ${pendingAskSql("r.root_agent_id")} AS has_pending_ask
                    FROM (SELECT DISTINCT s.root_agent_id FROM schedules s
                          JOIN agents a ON a.agent_id = s.root_agent_id WHERE $OwnedAgent) r
                )
                SELECT a.cwd_environment, a.cwd_path, a.name, rs.frontier, rs.has_pending_ask,
                       a.created_at AS session_created_at, a.updated_at, $ScheduleColumns
                $ScheduleJoin
                JOIN agents a ON a.agent_id = s.root_agent_id
                JOIN root_states rs ON rs.root_agent_id = s.root_agent_id
                $ScheduleOrder
                """.trimIndent(),
            ).use { statement ->
                statement.bindOwner(1)
                diag.lastStage = "pages_execute"
                val execStart = TimeSource.Monotonic.markNow()
                statement.executeQuery().use { rows ->
                    diag.pagesExecuteMs = execStart.elapsedNow().inWholeMilliseconds
                    diag.lastStage = "pages_read_project"
                    val readStart = TimeSource.Monotonic.markNow()
                    buildList {
                        while (rows.next()) {
                            val record = decodeScheduleTriggerAndRecord(rows)
                            val environmentId = rows.getString(1)
                            val frontier = rows.getString(4)
                            add(ManagedScheduleEntry(
                                record = record,
                                rootAgentId = record.agentId,
                                sessionName = rows.getString(3)?.takeIf(String::isNotBlank),
                                cwd = rows.getString(2),
                                environmentId = environmentId,
                                sessionRunning = record.agentId in running,
                                sessionHasPendingAsk = rows.getBoolean(5),
                                sessionAwaitingEvent = frontier == "await_pending",
                                sessionHasError = frontier == "error",
                                environmentOnline = environmentId in online,
                                createdAt = rows.instant(6),
                                updatedAt = rows.instant(7),
                            ))
                        }
                    }.also {
                        diag.pagesReadProjectMs = readStart.elapsedNow().inWholeMilliseconds
                        diag.resultCount = it.size
                    }
                }
            }
        }
    }

    private fun measureOnlineEnvironments(diag: CatalogReadDiag?): Set<String> {
        diag?.lastStage = "online_envs"
        val start = TimeSource.Monotonic.markNow()
        return onlineEnvironments().also {
            diag?.onlineMs = start.elapsedNow().inWholeMilliseconds
        }
    }

    private fun onlineEnvironments(): Set<String> = environments()
        .filter { it.status == EnvironmentStatus.Online }
        .mapTo(hashSetOf()) { it.environmentId.value }
}

private val catalogLogger = KotlinLogging.logger {}
private const val SlowCatalogReadThresholdMs: Long = 500L

private class CatalogReadDiag(
    val op: String,
    val branch: String,
    val requestToken: String,
) {
    val runningTiming: RunningAgentsTiming = RunningAgentsTiming()
    var onlineMs: Long = -1L
    var headsExecuteMs: Long = -1L
    var headsReadProjectMs: Long = -1L
    var pagesExecuteMs: Long = -1L
    var pagesReadProjectMs: Long = -1L
    var expandedGroupsCount: Int = -1
    var resultCount: Int = -1
    var lastStage: String = "init"
}

private fun countBucket(count: Int): String = when {
    count < 0 -> "none"
    count == 0 -> "0"
    count <= 5 -> "1..5"
    count <= 20 -> "6..20"
    count <= 100 -> "21..100"
    count <= 500 -> "101..500"
    count <= 2000 -> "501..2000"
    else -> "2001+"
}

private fun extractSqlState(error: Throwable): String? {
    var current: Throwable? = error
    val visited = HashSet<Throwable>()
    while (current != null && visited.add(current)) {
        if (current is PostgresFailure && current.sqlState != null) return current.sqlState
        if (current is SQLException && current.sqlState != null) return current.sqlState
        current = current.cause
    }
    return null
}

private const val OwnedAgent = "a.tenant_id = ? AND a.owner_user_id = ?"

private fun PreparedStatement.bindOwner(index: Int) {
    val caller = currentUser()
    setString(index, caller.tenantId.value)
    setString(index + 1, caller.userId.value)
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
        name = getString(6)?.takeIf(String::isNotBlank),
        cwd = AgentCwd(getString(4), getString(5)),
        lifecycle = if (parent == null) PostgresSessionType.fromWireName(getString(8)).rootLifecycle(instant(7)) else null,
        hasPendingAsk = getBoolean(9),
        state = agentState().toAgentStateValue().let { if (agent in running) AgentStateValue.Running(it) else it },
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
        val frontier = getString(8)
        val environmentId = getString(4)
        entries[page] += UnifiedSessionEntry(
            rootAgentId = root,
            runnerKind = when (provider) {
                is AgentProviderConfig.Acp -> SessionRunnerKind.Acp
                is AgentProviderConfig.Responses -> SessionRunnerKind.Responses
                is AgentProviderConfig.Gemini -> SessionRunnerKind.Gemini
            },
            environmentId = environmentId,
            cwd = getString(5),
            name = getString(6)?.takeIf(String::isNotBlank),
            lifecycle = PostgresSessionType.fromWireName(getString(12)).rootLifecycle(instant(7)),
            running = root in running,
            hasPendingAsk = getBoolean(9),
            awaitingEvent = frontier == "await_pending",
            hasError = frontier == "error",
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
