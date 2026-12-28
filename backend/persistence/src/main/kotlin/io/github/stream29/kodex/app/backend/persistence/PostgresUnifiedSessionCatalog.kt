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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfigSerializer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresDiagnosticContext
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.agentstorage.postgres.pendingAskSql
import io.github.stream29.kodex.agentstorage.postgres.rootAgentIdSql
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DefaultCatalogPageLimit
import io.github.stream29.kodex.app.sessioncatalog.contract.Key
import io.github.stream29.kodex.app.sessioncatalog.contract.MaxCatalogHintKeys
import io.github.stream29.kodex.app.sessioncatalog.contract.Page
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
import io.github.stream29.kodex.app.sessioncatalog.contract.runnerKind
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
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
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal data class CatalogOwnerKey(val tenantId: TenantId, val userId: UserId)

private fun PostgresSessionType.rootLifecycleKindOrNull(): SessionLifecycleKind? = when (this) {
    PostgresSessionType.Active -> SessionLifecycleKind.Active
    PostgresSessionType.Scheduled -> SessionLifecycleKind.Scheduled
    PostgresSessionType.Archived -> SessionLifecycleKind.Archived
    PostgresSessionType.Subagent -> null
}

private fun isTenantDigest(value: String): Boolean =
    value.length == 24 && value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }

internal data class CatalogHintResolution(
    val changes: Map<CatalogOwnerKey, CatalogInvalidation>,
    val deletedOwners: Set<CatalogOwnerKey>,
    val overflowAll: Boolean,
)

private class OwnerChangeBuilder {
    var catalogChanged: Boolean = false
    val taskLifecycles = LinkedHashSet<SessionLifecycleKind>()
    var schedulesChanged: Boolean = false
    val parentAgentIds = LinkedHashSet<AgentId>()
    val tabAgentIds = LinkedHashSet<AgentId>()
    var acpClientsChanged: Boolean = false
    var overflow: Boolean = false

    fun addParent(id: AgentId) {
        if (!overflow) {
            parentAgentIds.add(id)
            if (parentAgentIds.size > MaxCatalogHintKeys) {
                overflow = true
                parentAgentIds.clear()
                tabAgentIds.clear()
            }
        }
    }

    fun addTab(id: AgentId) {
        if (!overflow) {
            tabAgentIds.add(id)
            if (tabAgentIds.size > MaxCatalogHintKeys) {
                overflow = true
                parentAgentIds.clear()
                tabAgentIds.clear()
            }
        }
    }

    fun build(): CatalogInvalidation? = when {
        overflow -> CatalogInvalidation.ResyncAll
        !catalogChanged && taskLifecycles.isEmpty() && !schedulesChanged &&
            parentAgentIds.isEmpty() && tabAgentIds.isEmpty() && !acpClientsChanged -> null
        else -> CatalogInvalidation.Changed(
            catalogChanged = catalogChanged,
            taskLifecycles = taskLifecycles,
            schedulesChanged = schedulesChanged,
            parentAgentIds = parentAgentIds,
            tabAgentIds = tabAgentIds,
            acpClientsChanged = acpClientsChanged,
        )
    }
}

internal data class ScheduleRevisionRow(
    val scheduleId: Long,
    val xmin: String,
    val scheduledAt: String?,
    val status: String?,
    val lastError: String?,
)

internal data class OwnerCatalogSnapshot(
    val revisions: List<String>,
    val activeAgentIds: Set<Int>,
    val onlineReferencedEnvironments: Set<String>,
    val schedules: Set<ScheduleRevisionRow>,
    val acpConfigs: Set<Pair<String, String>>,
)

internal class CatalogOwnerMissingSlotsException(message: String) : IllegalStateException(message)

/** Queries unified persisted sessions (Responses + ACP) and samples live facts; never acquires a session owner. */
public class PostgresUnifiedSessionCatalog(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val sessions: PostgresKodexSessionRepository,
    private val environments: () -> List<EnvironmentDescriptor>,
) : AutoCloseable {
    private val mutableChangesNonce = MutableStateFlow(0L)
    public val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

    public fun bumpChangesNonce() {
        mutableChangesNonce.update { it + 1L }
    }

    public suspend fun closeAndJoin(): Unit = Unit

    override fun close(): Unit = Unit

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

    /**
     * Samples the owner's lightweight catalog revision tuple in one REPEATABLE READ READ ONLY
     * transaction using pre-sampled Redis active candidates and visible online environment IDs.
     * Returns `null` when the owner row no longer exists in `users`.
     * Never logs row contents or retains `xmin` as a persistent cursor.
     */
    internal suspend fun sampleOwnerCatalog(
        owner: UserContext,
        activeCandidates: Set<AgentId>,
        onlineEnvIds: Set<String>,
    ): OwnerCatalogSnapshot? = observeCatalogRead(op = "owner_catalog_sample", branch = "sample") { diag ->
        val tenant = owner.tenantId.value
        val user = owner.userId.value
        withReadOnlyConnection {
            createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY") }
            diag.lastStage = "sample_revisions"
            val revisions = ArrayList<String>(CatalogRevisionSlotCount)
            prepareStatement(
                """
                SELECT slot, revision::text
                FROM catalog_owner_revision
                WHERE tenant_id = ? AND owner_user_id = ?
                ORDER BY slot ASC
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, tenant)
                stmt.setString(2, user)
                stmt.executeQuery().use { rows ->
                    var expectedSlot = 0
                    while (rows.next()) {
                        val slot = rows.getInt(1)
                        if (slot != expectedSlot) {
                            throw CatalogOwnerMissingSlotsException(
                                "Corrupt catalog_owner_revision slot sequence (expected $expectedSlot, got $slot).",
                            )
                        }
                        expectedSlot++
                        revisions.add(rows.getString(2))
                    }
                }
            }
            if (revisions.size != CatalogRevisionSlotCount) {
                val userExists = prepareStatement(
                    "SELECT EXISTS (SELECT 1 FROM users WHERE tenant_id = ? AND user_id = ?)",
                ).use { stmt ->
                    stmt.setString(1, tenant)
                    stmt.setString(2, user)
                    stmt.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
                }
                if (!userExists) {
                    diag.resultCount = 0
                    return@withReadOnlyConnection null
                }
                throw CatalogOwnerMissingSlotsException(
                    "Missing catalog_owner_revision slots (expected $CatalogRevisionSlotCount, got ${revisions.size}).",
                )
            }

            diag.lastStage = "sample_active"
            val activeIds = if (activeCandidates.isEmpty()) {
                emptySet()
            } else {
                withIds(activeCandidates) { ids ->
                    prepareStatement(
                        """
                        SELECT a.agent_id
                        FROM agents a
                        WHERE a.agent_id = ANY(?::integer[])
                          AND a.tenant_id = ?
                          AND a.owner_user_id = ?
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setArray(1, ids)
                        stmt.setString(2, tenant)
                        stmt.setString(3, user)
                        stmt.executeQuery().use { rows ->
                            buildSet { while (rows.next()) add(rows.getInt(1)) }
                        }
                    }
                }
            }

            diag.lastStage = "sample_online_envs"
            val onlineReferenced = if (onlineEnvIds.isEmpty()) {
                emptySet()
            } else {
                withArray("text", onlineEnvIds.toTypedArray()) { envs ->
                    prepareStatement(
                        """
                        SELECT e.env_id
                        FROM unnest(?::text[]) AS e(env_id)
                        WHERE EXISTS (
                            SELECT 1 FROM agents a
                            WHERE a.tenant_id = ? AND a.owner_user_id = ? AND a.cwd_environment = e.env_id
                        )
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setArray(1, envs)
                        stmt.setString(2, tenant)
                        stmt.setString(3, user)
                        stmt.executeQuery().use { rows ->
                            buildSet { while (rows.next()) add(rows.getString(1)) }
                        }
                    }
                }
            }

            diag.lastStage = "sample_schedules"
            val schedules = prepareStatement(
                """
                SELECT s.schedule_id, s.xmin::text, j.scheduled_at, j.status, j.last_error
                FROM schedules s
                JOIN agents a ON a.agent_id = s.root_agent_id
                LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
                WHERE a.tenant_id = ? AND a.owner_user_id = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, tenant)
                stmt.setString(2, user)
                stmt.executeQuery().use { rows ->
                    buildSet {
                        while (rows.next()) {
                            add(
                                ScheduleRevisionRow(
                                    scheduleId = rows.getLong(1),
                                    xmin = rows.getString(2),
                                    scheduledAt = rows.getObject(3, OffsetDateTime::class.java)?.toInstant()?.toString(),
                                    status = rows.getString(4),
                                    lastError = rows.getString(5),
                                ),
                            )
                        }
                    }
                }
            }

            diag.lastStage = "sample_acp"
            val acpConfigs = prepareStatement(
                """
                SELECT c.config_id, c.xmin::text
                FROM acp_client_configs c
                WHERE c.tenant_id = ?
                  AND (c.owner_kind = 'tenant' OR c.user_id = ?)
                  AND EXISTS (
                      SELECT 1 FROM agents a
                      WHERE a.provider_config->>'type' = 'acp'
                        AND a.provider_config->>'clientConfigId' = c.config_id
                        AND a.tenant_id = c.tenant_id
                        AND a.owner_user_id = ?
                  )
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, tenant)
                stmt.setString(2, user)
                stmt.setString(3, user)
                stmt.executeQuery().use { rows ->
                    buildSet { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
                }
            }

            diag.resultCount = 1
            OwnerCatalogSnapshot(
                revisions = revisions,
                activeAgentIds = activeIds,
                onlineReferencedEnvironments = onlineReferenced,
                schedules = schedules,
                acpConfigs = acpConfigs,
            )
        }
    }

    /**
     * Resolves a bounded batch of internal catalog hint keys in at most one batched SQL lookup per
     * key family, strictly verifying tenant and owner before producing any client-visible ID.
     */
    internal suspend fun resolveCatalogHintBatch(
        keys: Set<String>,
        activeOwners: Set<CatalogOwnerKey>,
    ): CatalogHintResolution {
        if (keys.isEmpty() || activeOwners.isEmpty()) {
            return CatalogHintResolution(emptyMap(), emptySet(), overflowAll = false)
        }
        val ownerByDigest = HashMap<Pair<String, String>, CatalogOwnerKey>(activeOwners.size)
        val tenantDigestByOwner = HashMap<CatalogOwnerKey, String>(activeOwners.size)
        val tenantDigestCache = HashMap<String, String>()
        for (owner in activeOwners) {
            val tenantDigest = tenantDigestCache.getOrPut(owner.tenantId.value) {
                CatalogHintKeys.ownerDigest(owner.tenantId.value)
            }
            val userDigest = CatalogHintKeys.ownerDigest(owner.userId.value)
            ownerByDigest[tenantDigest to userDigest] = owner
            tenantDigestByOwner[owner] = tenantDigest
        }
        val builders = HashMap<CatalogOwnerKey, OwnerChangeBuilder>()
        fun builder(owner: CatalogOwnerKey) = builders.getOrPut(owner, ::OwnerChangeBuilder)
        val deletedOwners = LinkedHashSet<CatalogOwnerKey>()
        val agentIds = LinkedHashSet<Int>()
        val workspaceIds = LinkedHashSet<Int>()
        val lifecycleTransitions = HashMap<Int, MutableSet<Char>>()
        val scheduleIds = LinkedHashSet<Long>()
        val acpConfigIds = LinkedHashSet<String>()
        val acpScopeTenantDigests = LinkedHashSet<String>()
        var overflowAll = false

        for (raw in keys) {
            when {
                raw.startsWith("h:") || raw.startsWith("n:") || raw.startsWith("t:") -> {
                    val id = raw.substring(2).toIntOrNull()
                    if (id == null || id < 0) overflowAll = true else agentIds.add(id)
                }
                raw.startsWith("w:") -> {
                    val id = raw.substring(2).toIntOrNull()
                    if (id == null || id < 0) overflowAll = true else {
                        agentIds.add(id)
                        workspaceIds.add(id)
                    }
                }
                raw.startsWith("r:") -> {
                    val parts = raw.split(':')
                    val id = parts.getOrNull(1)?.toIntOrNull()
                    val trans = parts.getOrNull(2)
                    if (parts.size != 3 || id == null || id < 0 || trans == null || trans.length != 2) {
                        overflowAll = true
                    } else {
                        agentIds.add(id)
                        lifecycleTransitions.getOrPut(id) { LinkedHashSet() }.apply {
                            add(trans[0]); add(trans[1])
                        }
                    }
                }
                raw.startsWith("sc:") -> {
                    val id = raw.substring(3).toLongOrNull()
                    if (id == null || id < 0) overflowAll = true else scheduleIds.add(id)
                }
                raw.startsWith("acp:") -> {
                    val decoded = CatalogHintKeys.decodeAcpConfig(raw.substring(4))
                    if (decoded == null || decoded.isEmpty()) overflowAll = true else acpConfigIds.add(decoded)
                }
                raw.startsWith("acp-scope:") -> {
                    val digest = raw.substring("acp-scope:".length)
                    if (!isTenantDigest(digest)) overflowAll = true else acpScopeTenantDigests.add(digest)
                }
                raw.startsWith("o:") -> {
                    val parts = raw.split(':')
                    val tenantDigest = parts.getOrNull(1)
                    val userDigest = parts.getOrNull(2)
                    val kind = parts.getOrNull(3)
                    if (tenantDigest == null || userDigest == null || kind == null) {
                        overflowAll = true
                        continue
                    }
                    val owner = ownerByDigest[tenantDigest to userDigest] ?: continue
                    when (kind) {
                        "M" -> deletedOwners.add(owner)
                        "S" -> {
                            if (parts.size != 5 || parts[4].toLongOrNull() == null) overflowAll = true
                            else builder(owner).schedulesChanged = true
                        }
                        "T" -> {
                            val id = parts.getOrNull(4)?.toIntOrNull()
                            if (parts.size != 5 || id == null || id < 0) overflowAll = true
                            else {
                                val target = AgentId(id)
                                builder(owner).addTab(target)
                                builder(owner).addParent(target)
                            }
                        }
                        "D" -> {
                            val id = parts.getOrNull(4)?.toIntOrNull()
                            val oldCode = parts.getOrNull(5)?.singleOrNull()
                            val oldLifecycle = oldCode?.let(CatalogHintKeys::decodeLifecycleCode)
                            if (id == null || id < 0 || oldLifecycle == null ||
                                (parts.size != 6 && (parts.size != 7 || parts[6] != "s"))
                            ) {
                                overflowAll = true
                            } else {
                                val b = builder(owner)
                                val rootId = AgentId(id)
                                b.catalogChanged = true
                                b.taskLifecycles.add(oldLifecycle)
                                if (parts.size == 7) b.schedulesChanged = true
                                b.addTab(rootId)
                                b.addParent(rootId)
                            }
                        }
                        else -> overflowAll = true
                    }
                }
                else -> overflowAll = true
            }
        }
        if (overflowAll) {
            return CatalogHintResolution(emptyMap(), deletedOwners, overflowAll = true)
        }
        if (acpScopeTenantDigests.isNotEmpty()) {
            for (owner in activeOwners) {
                if (tenantDigestByOwner[owner] in acpScopeTenantDigests) {
                    builder(owner).acpClientsChanged = true
                }
            }
        }
        if (agentIds.isNotEmpty() || scheduleIds.isNotEmpty() || acpConfigIds.isNotEmpty()) {
            withReadOnlyConnection {
                createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY") }
                if (agentIds.isNotEmpty()) {
                    withArray("integer", agentIds.toTypedArray()) { ids ->
                        prepareStatement(
                            """
                            SELECT a.agent_id, a.tenant_id, a.owner_user_id, a.parent_agent_id, a.session_type,
                                   (a.parent_agent_id IS NULL AND (
                                       a.session_type = 'Root.Scheduled' OR
                                       EXISTS (SELECT 1 FROM schedules s WHERE s.root_agent_id = a.agent_id)
                                   )) AS has_sched
                            FROM agents a
                            WHERE a.agent_id = ANY(?::integer[])
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, ids)
                            stmt.executeQuery().use { rows ->
                                while (rows.next()) {
                                    val owner = CatalogOwnerKey(TenantId(rows.getString(2)), UserId(rows.getString(3)))
                                    if (owner !in activeOwners) continue
                                    val rawId = rows.getInt(1)
                                    val id = AgentId(rawId)
                                    val rawParent = rows.getInt(4)
                                    val parent = if (rows.wasNull()) null else AgentId(rawParent)
                                    val sessionType = PostgresSessionType.fromWireName(rows.getString(5))
                                    val hasSched = rows.getBoolean(6)
                                    val b = builder(owner)
                                    b.addTab(id)
                                    if (parent == null) {
                                        b.catalogChanged = true
                                        sessionType.rootLifecycleKindOrNull()?.let(b.taskLifecycles::add)
                                        val codes = lifecycleTransitions[rawId]
                                        if (codes != null) {
                                            for (code in codes) {
                                                CatalogHintKeys.decodeLifecycleCode(code)?.let(b.taskLifecycles::add)
                                                if (code == 's') b.schedulesChanged = true
                                                if (code == 'd') b.addParent(id)
                                            }
                                        }
                                        if (hasSched) b.schedulesChanged = true
                                        if (rawId in workspaceIds) b.addParent(id)
                                    } else {
                                        b.addParent(parent)
                                        if (rawId in workspaceIds) b.addParent(id)
                                    }
                                }
                            }
                        }
                    }
                }
                if (scheduleIds.isNotEmpty()) {
                    withArray("bigint", scheduleIds.toTypedArray()) { ids ->
                        prepareStatement(
                            """
                            SELECT DISTINCT a.tenant_id, a.owner_user_id
                            FROM schedules s
                            JOIN agents a ON a.agent_id = s.root_agent_id
                            WHERE s.schedule_id = ANY(?::bigint[])
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, ids)
                            stmt.executeQuery().use { rows ->
                                while (rows.next()) {
                                    val owner = CatalogOwnerKey(TenantId(rows.getString(1)), UserId(rows.getString(2)))
                                    if (owner in activeOwners) builder(owner).schedulesChanged = true
                                }
                            }
                        }
                    }
                }
                if (acpConfigIds.isNotEmpty()) {
                    val tenants = activeOwners.mapTo(LinkedHashSet()) { it.tenantId.value }.toTypedArray()
                    val users = activeOwners.mapTo(LinkedHashSet()) { it.userId.value }.toTypedArray()
                    withArray("text", acpConfigIds.toTypedArray()) { configs ->
                        withArray("text", tenants) { tenantArr ->
                            withArray("text", users) { userArr ->
                                prepareStatement(
                                    """
                                    SELECT DISTINCT a.tenant_id, a.owner_user_id, a.session_type
                                    FROM agents a
                                    WHERE a.parent_agent_id IS NULL
                                      AND a.provider_config->>'type' = 'acp'
                                      AND a.provider_config->>'clientConfigId' = ANY(?::text[])
                                      AND a.tenant_id = ANY(?::text[])
                                      AND a.owner_user_id = ANY(?::text[])
                                    """.trimIndent(),
                                ).use { stmt ->
                                    stmt.setArray(1, configs)
                                    stmt.setArray(2, tenantArr)
                                    stmt.setArray(3, userArr)
                                    stmt.executeQuery().use { rows ->
                                        while (rows.next()) {
                                            val owner = CatalogOwnerKey(TenantId(rows.getString(1)), UserId(rows.getString(2)))
                                            if (owner !in activeOwners) continue
                                            val b = builder(owner)
                                            b.catalogChanged = true
                                            PostgresSessionType.fromWireName(rows.getString(3))
                                                .rootLifecycleKindOrNull()?.let(b.taskLifecycles::add)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val changes = buildMap {
            for ((owner, b) in builders) {
                b.build()?.let { put(owner, it) }
            }
        }
        return CatalogHintResolution(changes, deletedOwners, overflowAll = false)
    }

    /** Resolves which scopes of [owner] depend on environments entering or leaving the online visible set. */
    internal suspend fun resolveEnvironmentVisibilityChange(
        owner: CatalogOwnerKey,
        toggledEnvIds: Set<String>,
    ): CatalogInvalidation? {
        if (toggledEnvIds.isEmpty()) return null
        return withReadOnlyConnection {
            val b = OwnerChangeBuilder()
            withArray("text", toggledEnvIds.toTypedArray()) { envs ->
                prepareStatement(
                    """
                    SELECT DISTINCT a.parent_agent_id, a.session_type,
                           (a.parent_agent_id IS NULL AND (
                               a.session_type = 'Root.Scheduled' OR
                               EXISTS (SELECT 1 FROM schedules s WHERE s.root_agent_id = a.agent_id)
                           )) AS has_sched
                    FROM agents a
                    WHERE a.tenant_id = ? AND a.owner_user_id = ? AND a.cwd_environment = ANY(?::text[])
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, owner.tenantId.value)
                    stmt.setString(2, owner.userId.value)
                    stmt.setArray(3, envs)
                    stmt.executeQuery().use { rows ->
                        while (rows.next()) {
                            val rawParent = rows.getInt(1)
                            val parent = if (rows.wasNull()) null else AgentId(rawParent)
                            if (parent == null) {
                                b.catalogChanged = true
                                PostgresSessionType.fromWireName(rows.getString(2))
                                    .rootLifecycleKindOrNull()?.let(b.taskLifecycles::add)
                                if (rows.getBoolean(3)) b.schedulesChanged = true
                            } else {
                                b.addParent(parent)
                            }
                        }
                    }
                }
            }
            b.build()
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
                SELECT a.cwd_environment,
                       a.cwd_path,
                       lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
                       bool_or(a.agent_id = ANY(?)),
                       bool_or(a.catalog_frontier = 'error'),
                       max(a.updated_at),
                       bool_or(a.catalog_frontier = 'await_pending')
                FROM agents a
                WHERE a.parent_agent_id IS NULL AND $OwnedAgent
                GROUP BY a.cwd_environment, a.cwd_path, lower(split_part(a.session_type, '.', 2))
                """.trimIndent(),
            ).use { statement ->
                statement.setArray(1, ids)
                statement.bindOwner(2)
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
                   a.archived_at, a.catalog_frontier, ${pendingAskSql("a.agent_id")}, a.created_at, a.updated_at,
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
                            AND a.catalog_frontier NOT IN ('await_pending', 'error')) AS capped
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
                           a.archived_at, a.catalog_frontier, ${pendingAskSql("a.agent_id")}, a.created_at, a.updated_at,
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
                           r.catalog_frontier AS frontier,
                           ${pendingAskSql("r.root_agent_id")} AS has_pending_ask
                    FROM (SELECT DISTINCT s.root_agent_id, a.catalog_frontier FROM schedules s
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
private const val CatalogRevisionSlotCount = 32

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
        val provider = OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, getString(3))
        val frontier = getString(8)
        val environmentId = getString(4)
        entries[page] += UnifiedSessionEntry(
            rootAgentId = root,
            runnerKind = provider.runnerKind(),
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
            clientConfigId = when (provider) {
                is Recorded.Current -> (provider.value as? LlmConfig.Acp)?.clientConfigId
                is Recorded.Legacy -> null
            },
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
