package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.mcp.backend.BoundMcpSettings
import io.github.stream29.kodex.mcp.backend.McpHttpBinding
import io.github.stream29.kodex.mcp.backend.isHttpClient
import io.github.stream29.kodex.mcp.backend.sameConnectionAs
import io.github.stream29.kodex.mcp.cloud.McpServerRef
import io.github.stream29.kodex.mcp.cloud.RemoteMcpService
import io.github.stream29.kodex.mcp.cloud.matchesHttpBinding
import io.github.stream29.kodex.mcp.cloud.projectFor
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpLogin
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpManagementSnapshot
import io.github.stream29.kodex.mcp.contract.McpManager
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.Stdio
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.StreamableHttp
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.invalidatedMcpOAuthServerNames
import io.github.stream29.kodex.mcp.contract.matchesPreparationTarget
import io.github.stream29.kodex.mcp.contract.projectMcpServers
import io.github.stream29.kodex.mcp.contract.resolveMcpServerName
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.mcp.contract.validateMcpConfigurationUpdate
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

private val mcpLogger = KotlinLogging.logger {}

/** Carries authority across the existing manager's prepare, commit and logout callbacks. */
internal class McpWrite(
    val caller: UserContext, val owner: ResourceOwner, val serverId: String, val name: String,
    val logout: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<McpWrite>

    var preparationRef: McpServerRef? = null
        private set
    private var canBind = !logout

    fun bindPreparation(ref: McpServerRef) {
        if (canBind) {
            preparationRef = ref
            canBind = false
        }
    }

    fun rejectPreparation() {
        preparationRef = null
        canBind = false
    }
}

internal data class McpRow(val ref: McpServerRef, val config: McpServerConfiguration, val httpEpoch: Long) {
    val serverId get() = ref.serverId
    val http get() = config as? StreamableHttp

    fun invalidatesHttp(next: McpRow, loginCommit: Boolean): Boolean {
        val before = http ?: return next.http != null
        val after = next.http ?: return true
        return ref.owner != next.ref.owner || ref.name != next.ref.name || before.enabled != after.enabled ||
            !before.sameConnectionAs(after) || (loginCommit && before.oauth != after.oauth)
    }
}

private const val McpRowColumns: String =
    "owner_kind, tenant_id, user_id, server_id, name, generation, config_json, oauth_state_json, http_epoch"

private const val AliasedMcpRowColumns: String =
    "m.owner_kind, m.tenant_id, m.user_id, m.server_id, m.name, m.generation, m.config_json, m.oauth_state_json, m.http_epoch"

private fun ResultSet.mcpRow(): McpRow {
    val owner = resourceOwner(getString("owner_kind"), getString("tenant_id"), getString("user_id"))
    val ref = McpServerRef(getString("server_id"), owner, getString("name"), getLong("generation"))
    val config = Json.decodeFromString<McpServerConfiguration>(getString("config_json"))
    val oauth = getString("oauth_state_json")?.let { Json.decodeFromString<McpOAuthConfiguration>(it) }
    val epoch = getLong("http_epoch")
    check(!wasNull() && epoch in 0..ref.generation)
    return McpRow(ref, if (config is StreamableHttp) config.copy(oauth = oauth) else config, epoch)
}

internal fun JdbcTransaction.requireMcpServer(owner: ResourceOwner, name: String): McpRow = statement(
    "SELECT $McpRowColumns FROM cloud_mcp_servers WHERE $oauthOwnerSql AND name=? FOR UPDATE", *owner.oauthArgs, name,
) { stmt ->
    stmt.executeQuery().use { rows ->
        if (!rows.next()) rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        rows.mcpRow()
    }
}

internal fun JdbcTransaction.mcpById(
    owner: ResourceOwner,
    id: String,
    lock: Boolean = false,
    requireActiveTenant: Boolean = false,
): McpRow? {
    val activeTenantClause = if (requireActiveTenant) {
        " AND EXISTS (SELECT 1 FROM tenants t WHERE t.tenant_id = cloud_mcp_servers.tenant_id AND t.deleting_at IS NULL)"
    } else ""
    return statement(
        "SELECT $McpRowColumns FROM cloud_mcp_servers WHERE $oauthOwnerSql AND server_id=?$activeTenantClause" + if (lock) " FOR UPDATE" else "",
        *owner.oauthArgs, id,
    ) { stmt -> stmt.executeQuery().use { if (it.next()) it.mcpRow() else null } }
}

private fun McpServerConfiguration.enabled(value: Boolean): McpServerConfiguration = when (this) {
    is StreamableHttp -> copy(enabled = value)
    is Stdio -> copy(enabled = value)
}

private data class McpSnapshot(
    val rows: Map<String, McpRow>,
    override val mcpServers: Map<String, McpServerConfiguration>,
) : BoundMcpSettings {
    override val httpBindings = rows.filterValues { it.http != null }
        .mapValues { (_, row) -> McpHttpBinding(row.httpEpoch, row.ref.name) }
    val configurations = rows.mapValues { it.value.config }

    // Derive once per snapshot without participating in snapshot equality.
    val base = projectMcpServers(configurations, emptyMap(), emptyMap())
        .associateBy(McpManagedServerState::serverName)
}

// Identity distinguishes two attempts with identical sanitized diagnostics.
private class PreparationFailure(
    val ref: McpServerRef, configuration: StreamableHttp, val diagnostic: McpAuthenticationState.Failed,
) {
    private val url = configuration.url
    private val oauth = checkNotNull(configuration.oauth)

    fun matches(row: McpRow): Boolean = row.ref.owner == ref.owner && row.ref.name == ref.name &&
        row.config.matchesPreparationTarget(url, oauth)
}

// Reference equality makes a write followed by a clear observable even across a conflated collection.
private class McpManagement(
    private val snapshot: McpSnapshot,
    val failures: Map<String, PreparationFailure> = emptyMap(),
) : McpManagementSnapshot {
    override val configurations get() = snapshot.configurations
    override val preparationFailures = buildMap<String, McpAuthenticationState.Failed> {
        for ((id, failure) in failures) {
            val row = snapshot.rows[id] ?: continue
            if (row.ref.generation >= failure.ref.generation) put(id, failure.diagnostic)
        }
    }

    fun reconcile(
        current: McpSnapshot = snapshot,
        candidates: Map<String, PreparationFailure> = failures,
        beforeRead: Map<String, PreparationFailure> = emptyMap(),
    ): McpManagement {
        val retained = candidates.filter { (id, failure) ->
            val row = current.rows[id]
            when {
                row == null -> beforeRead[id] !== failure
                row.ref.generation < failure.ref.generation -> true
                else -> failure.matches(row)
            }
        }
        return if (current == snapshot && retained == failures) this else McpManagement(current, retained)
    }

    override fun bind(states: List<McpManagedServerState>): List<McpManagedServerState> {
        val byId = states.associateBy(McpManagedServerState::serverName)
        return snapshot.base.mapNotNull { (id, baseState) ->
            val selected = if (id !in snapshot.mcpServers) {
                // A stale manager state can still describe the previous binding or even another transport.
                if (baseState.enabled) baseState.copy(connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline))
                else baseState
            } else {
                val candidate = byId[id]
                if (
                    candidate != null &&
                    candidate.copy(
                        authentication = baseState.authentication,
                        connection = baseState.connection,
                        toolCount = baseState.toolCount,
                    ) == baseState
                ) candidate else baseState
            }
            snapshot.rows.getValue(id).ref.bind(selected)
        }
    }
}

/** Invalid legacy or subsequently revoked bindings remain editable but must not reach a daemon. */
private suspend fun PostgresDatabase.readMcpSnapshot(): McpSnapshot = suspendTransaction {
    statement(
        """SELECT $AliasedMcpRowColumns, e.owner_kind AS env_kind, e.user_id AS env_user, e.tenant_id AS env_tenant
           FROM cloud_mcp_servers m LEFT JOIN cloud_environments e
             ON e.environment_id=m.config_json->>'environment_id' AND e.revoked_at IS NULL
           WHERE EXISTS (SELECT 1 FROM tenants t WHERE t.tenant_id=m.tenant_id AND t.deleting_at IS NULL)
             AND (m.user_id IS NULL OR EXISTS (SELECT 1 FROM users u WHERE u.user_id=m.user_id
                                               AND u.tenant_id=m.tenant_id AND u.deleting_at IS NULL))""",
    ) { stmt ->
        stmt.executeQuery().use { rows ->
            val byId = mutableMapOf<String, McpRow>()
            val runtime = mutableMapOf<String, McpServerConfiguration>()
            while (rows.next()) {
                val row = rows.mcpRow()
                byId[row.serverId] = row
                if (row.config is Stdio) {
                    val kind = rows.getString("env_kind") ?: continue
                    val env = resourceOwner(kind, rows.getString("env_tenant"), rows.getString("env_user"))
                    if (!row.ref.owner.isDownwardClosedReference(env)) continue
                }
                runtime[row.serverId] = row.config
            }
            McpSnapshot(byId, runtime)
        }
    }
}

/** API-replica runtime port. Only [servers] and [clients] are caller-facing projections. */
public class PostgresMcpServerStore private constructor(
    internal val database: PostgresDatabase,
    private val redis: SharedRedisClient,
    private val namespace: String,
    private val onMcpLiveChanged: suspend () -> Unit,
    initial: McpSnapshot,
) : McpConfigurationStore {
    public companion object {
        public suspend fun open(
            database: PostgresDatabase, redis: SharedRedisClient, namespace: String,
            onMcpLiveChanged: suspend () -> Unit = { publishMcpOAuthLiveChanged(redis, namespace) },
        ): PostgresMcpServerStore = PostgresMcpServerStore(
            database, redis, namespace, onMcpLiveChanged, database.readMcpSnapshot(),
        )
    }

    private val snapshot = MutableStateFlow(initial)
    private val configs = MutableStateFlow(McpManagement(initial))
    private val refreshMutex = Mutex()
    internal val channel = "kodex:mcp:$namespace"
    internal val bus get() = redis.bus
    public val settings: StateFlow<McpSettings> = snapshot.asStateFlow()
    public override val management: StateFlow<McpManagementSnapshot> = configs.asStateFlow()
    public val mcpRefresh: PostgresMcpRefresh = PostgresMcpRefresh(this)

    internal fun runtimeRef(id: String): McpServerRef? = snapshot.value.rows[id]?.ref

    /** Capture this with the editor snapshot. Writes compare the stable ID and generation under lock. */
    public fun reference(caller: UserContext, name: String): McpServerRef? = snapshot.value.rows.values
        .singleOrNull { it.ref.name == name && it.ref.owner.isVisibleTo(caller) }?.ref

    public fun servers(
        caller: UserContext,
        manager: McpManager,
        includeEditGeneration: Boolean = false,
    ): Flow<List<McpManagedServerState>> =
        manager.servers.map { states ->
            states.mapNotNull { state ->
                state.projectFor(caller)?.let { projected ->
                    if (includeEditGeneration && !projected.readOnly) projected
                    else projected.copy(editGeneration = null)
                }
            }.sortedBy { it.serverName }
        }.distinctUntilChanged()

    public fun clients(caller: UserContext, service: RemoteMcpService): Map<String, McpClient> {
        val current = snapshot.value
        return buildMap {
            for ((id, client) in service.clients.value) {
                if (!service.canBind(current, id, client)) continue
                val row = current.rows.getValue(id)
                val binding = current.httpBindings[id]
                val bound = row.ref.bind(caller, client) { write ->
                    fun unavailable(message: String): Nothing {
                        if (write) throw IllegalArgumentException(message)
                        rejectBusiness(BusinessErrorCode.UNAVAILABLE, message)
                    }

                    val httpTool = !write && binding != null
                    database.suspendTransaction {
                        if (write) requireResourceWrite(caller, row.ref.owner)
                        val guard = if (httpTool) {
                            """http_epoch=? AND name COLLATE "C"=?
                               AND config_json->>'type'='streamable_http'
                               AND coalesce(config_json->'enabled', 'true'::jsonb)='true'::jsonb"""
                        } else "generation=?"
                        val expected = if (httpTool) arrayOf<Any>(binding.epoch, binding.name)
                            else arrayOf(row.ref.generation)
                        statement(
                            """SELECT 1 FROM cloud_mcp_servers WHERE $oauthOwnerSql AND server_id=? AND $guard
                               AND tenant_id=? AND (user_id IS NULL OR user_id=?)
                               AND EXISTS (SELECT 1 FROM tenants WHERE tenant_id=? AND deleting_at IS NULL)
                               AND EXISTS (SELECT 1 FROM users WHERE user_id=? AND tenant_id=? AND deleting_at IS NULL)""",
                            *row.ref.owner.oauthArgs, id, *expected, caller.tenantId.value, caller.userId.value,
                            caller.tenantId.value, caller.userId.value, caller.tenantId.value,
                        ) { stmt ->
                            if (!stmt.executeQuery().use { it.next() }) unavailable("MCP server is unavailable.")
                        }
                        (row.config as? Stdio)?.let {
                            requireEnvironmentBinding(row.ref.owner, it.environmentId, ::unavailable)
                        }
                    }
                    // The same connection may have published a different tool directory during the read.
                    if (httpTool && !service.isPublishedHttp(id, client)) unavailable("MCP server is unavailable.")
                } ?: continue
                put(row.ref.name, bound)
            }
        }
    }

    override suspend fun recordPreparationFailure(
        configuration: StreamableHttp, failure: McpAuthenticationState.Failed,
    ) {
        val ref = currentCoroutineContext()[McpWrite]?.preparationRef ?: return
        val record = PreparationFailure(ref, configuration, failure)
        configs.update { it.reconcile(candidates = it.failures + (ref.serverId to record)) }
    }

    override fun clearPreparationFailures(serverIds: Set<String>) {
        configs.update { it.reconcile(candidates = it.failures - serverIds) }
    }

    private suspend fun refreshLocked() {
        val beforeRead = configs.value.failures
        val current = database.readMcpSnapshot()
        snapshot.value = current
        configs.update { it.reconcile(current, beforeRead = beforeRead) }
    }

    public suspend fun refresh(): Unit = refreshMutex.withLock {
        refreshLocked()
    }

    public suspend fun refreshStdioForHandshake(id: EnvironmentId, owner: ResourceOwner): Unit = refreshMutex.withLock {
        val current = snapshot.value
        val stale = current.rows.values.any { row ->
            val config = row.config
            config is Stdio && config.enabled && config.environmentId == id.value &&
                (row.serverId in current.mcpServers) != row.ref.owner.isDownwardClosedReference(owner)
        }
        if (stale) refreshLocked()
    }

    public suspend fun observe() {
        while (true) {
            try {
                bus.withSubscription<Unit>(channel, capacity = 1) { events ->
                    while (true) {
                        refresh()
                        withTimeoutOrNull(30.seconds) { events.receive() }
                    }
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                mcpLogger.warn { "MCP subscription interrupted: ${failure.javaClass.simpleName}" }
                delay(1.seconds)
                try {
                    refresh()
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }

    internal suspend fun signal(target: String, payload: String) {
        try {
            withTimeoutOrNull(2.seconds) { redis.connectStrings().async().publish(target, payload).awaitRedisCancellable() }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            mcpLogger.warn { "MCP notification failed: ${failure.javaClass.simpleName}" }
        }
    }

    private suspend fun afterCommit(cancelled: List<AttemptRef>?) = withContext(NonCancellable) {
        if (cancelled != null) {
            signal(channel, "changed")
            if (cancelled.isNotEmpty()) {
                publishOAuthAttemptChanged(redis, namespace, cancelled)
                onMcpLiveChanged()
            }
        }
        try {
            refresh()
        } catch (failure: Exception) {
            mcpLogger.warn { "MCP committed; observer will retry reload: ${failure.javaClass.simpleName}" }
        }
    }

    private fun JdbcTransaction.requireMcpServer(owner: ResourceOwner, expected: McpServerRef): McpRow =
        requireMcpServer(owner, expected.name).also { row ->
            if (row.ref != expected) {
                rejectBusiness(
                    BusinessErrorCode.MCP_SERVER_CONFLICT,
                    "The MCP server changed. No changes were applied. Review the current settings before trying again.",
                )
            }
        }

    /** @param expected The captured editor reference, or null to create a new server. */
    public suspend fun save(
        caller: UserContext, owner: ResourceOwner, draft: McpServerDraft, expected: McpServerRef? = null,
    ): McpServerRef = checkNotNull(edit(caller, owner, select = { expected?.let { requireMcpServer(owner, it) } }) { old ->
        val name = resolveMcpServerName(draft.serverName, old?.ref?.name)
        val config = draft.toConfiguration(old?.config, preserveOAuth = old?.ref?.name == name)
        old?.copy(ref = old.ref.copy(name = name), config = config)
            ?: McpRow(McpServerRef(UUID.randomUUID().toString(), owner, name, 0), config, httpEpoch = 0)
    })

    public suspend fun setEnabled(caller: UserContext, expected: McpServerRef, enabled: Boolean): McpServerRef =
        setEnabled(caller, expected.owner, enabled) { requireMcpServer(expected.owner, expected) }

    public suspend fun setEnabled(
        caller: UserContext, owner: ResourceOwner, name: String, enabled: Boolean,
    ): McpServerRef = setEnabled(caller, owner, enabled) { requireMcpServer(owner, name) }

    private suspend fun setEnabled(
        caller: UserContext, owner: ResourceOwner, enabled: Boolean, select: JdbcTransaction.() -> McpRow,
    ): McpServerRef =
        checkNotNull(edit(caller, owner, select, requireStdioBinding = enabled) { old ->
            checkNotNull(old)
            old.copy(config = old.config.enabled(enabled))
        })

    public suspend fun delete(caller: UserContext, expected: McpServerRef) {
        delete(caller, expected.owner) { requireMcpServer(expected.owner, expected) }
    }

    public suspend fun delete(caller: UserContext, owner: ResourceOwner, name: String) {
        delete(caller, owner) { requireMcpServer(owner, name) }
    }

    private suspend fun delete(caller: UserContext, owner: ResourceOwner, select: JdbcTransaction.() -> McpRow) {
        edit(caller, owner, select) { null }
    }

    private fun JdbcTransaction.requireMcpReconnectWrite(caller: UserContext, owner: ResourceOwner) {
        requireResourceWrite(caller, owner) { rejectBusiness(BusinessErrorCode.FORBIDDEN_SCOPE) }
    }

    public suspend fun resolveWriteTarget(
        caller: UserContext,
        owner: ResourceOwner,
        name: String,
        rejectForbiddenScope: Boolean = false,
    ): McpServerRef = database.suspendTransaction {
        if (rejectForbiddenScope) requireMcpReconnectWrite(caller, owner)
        else requireResourceWrite(caller, owner)
        requireMcpServer(owner, name).ref
    }

    public suspend fun reconnect(caller: UserContext, ref: McpServerRef, manager: McpManager) {
        manager.reconnect(ref.serverId) { client ->
            database.suspendTransaction {
                requireMcpReconnectWrite(caller, ref.owner)
                val row = mcpById(ref.owner, ref.serverId)
                    ?.takeIf { it.ref.name == ref.name }
                    ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
                if (!row.config.enabled) rejectBusiness(BusinessErrorCode.MCP_SERVER_DISABLED)
                if (client != null && (client.isHttpClient || row.http != null)) {
                    val expected = McpHttpBinding(row.httpEpoch, row.ref.name)
                    if (!client.matchesHttpBinding(ref.serverId, row.config, expected)) {
                        rejectBusiness(BusinessErrorCode.UNAVAILABLE, "MCP server is unavailable.")
                    }
                }
            }
        }
    }

    public suspend fun logout(caller: UserContext, owner: ResourceOwner, name: String, login: McpLogin) {
        val id = resolveWriteTarget(caller, owner, name).serverId
        withContext(McpWrite(caller, owner, id, name, logout = true)) { login.logoutMcpServer(id, busy = false) }
    }

    public suspend fun transferScope(
        caller: UserContext,
        serverName: String,
        targetScope: ResourceScope,
    ): ResourceOwner = transferScope(caller, column = "name", value = serverName, targetScope = targetScope)

    public suspend fun transferScopeById(
        caller: UserContext,
        serverId: String,
        targetScope: ResourceScope,
    ): ResourceOwner = transferScope(caller, column = "server_id", value = serverId, targetScope = targetScope)

    private suspend fun transferScope(
        caller: UserContext,
        column: String,
        value: String,
        targetScope: ResourceScope,
    ): ResourceOwner {
        val sql = when (column) {
            "name" -> "SELECT $McpRowColumns FROM cloud_mcp_servers WHERE tenant_id=? AND name=? FOR UPDATE"
            "server_id" -> "SELECT $McpRowColumns FROM cloud_mcp_servers WHERE tenant_id=? AND server_id=? FOR UPDATE"
            else -> error("Unsupported MCP transfer lookup column.")
        }
        val (owner, changed) = database.suspendTransaction {
            requireScopeTransfer(caller)
            val old = statement(sql, caller.tenantId.value, value) { stmt ->
                stmt.executeQuery().use { rows ->
                    if (!rows.next()) rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
                    rows.mcpRow()
                }
            }
            val nextOwner = resolveAuthorizedScopeTransfer(caller, old.ref.owner, targetScope)
            if (nextOwner == old.ref.owner) return@suspendTransaction old.ref.owner to false
            persist(old, old.copy(ref = old.ref.copy(owner = nextOwner)))
            nextOwner to true
        }
        if (changed) afterCommit(emptyList())
        return owner
    }

    /**
     * @param select Locks the target after authorization; returns null only for creation.
     * @param transform Receives null on creation and returns null for deletion.
     * @return The saved reference, or null after deletion.
     */
    private suspend fun edit(
        caller: UserContext, owner: ResourceOwner, select: JdbcTransaction.() -> McpRow?,
        requireStdioBinding: Boolean = true,
        transform: (McpRow?) -> McpRow?,
    ): McpServerRef? {
        val (next, cancelled) = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            val old = select()
            val new = transform(old)
            val before = old?.let { mapOf(it.ref.name to it.config) }.orEmpty()
            val after = new?.let { mapOf(it.ref.name to it.config) }.orEmpty()
            validateMcpConfigurationUpdate(before, after)
            val config = new?.config
            if (requireStdioBinding && config is Stdio && !isEnvironmentBindingAvailable(owner, config.environmentId)) {
                rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, "The MCP server environment is unavailable.")
            }
            if (new == old) return@suspendTransaction old?.ref to null
            val result = persist(old, new)
            val targets = invalidatedMcpOAuthServerNames(before, after).map { OAuthTarget.Mcp(it) }
            result to cancelLiveInteractiveAttempts(targets, owner)
        }
        afterCommit(cancelled)
        return next
    }

    /** Only the bound server is exposed to a manager transform, never another owner's settings. */
    override suspend fun update(
        transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
    ): Map<String, McpServerConfiguration> {
        val context = currentCoroutineContext()
        val access = context[McpWrite]
        val commit = context[OAuthCommit]
        val claim = context[RefreshClaim]
        check((access == null) != (claim == null))
        val owner = access?.owner ?: checkNotNull(claim).server.owner
        val id = access?.serverId ?: checkNotNull(claim).server.serverId
        val (result, written, original) = database.suspendTransaction {
            if (access != null) {
                try {
                    requireResourceWrite(access.caller, owner)
                } catch (denied: IllegalArgumentException) {
                    access.rejectPreparation()
                    throw denied
                }
            }
            val old = mcpById(owner, id, lock = true)
            if (old == null) {
                if (access != null) {
                    access.rejectPreparation()
                    rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
                }
                return@suspendTransaction Triple(emptyMap<String, McpServerConfiguration>(), false, null)
            }
            if (access != null) {
                require(old.ref.name == access.name) {
                    access.rejectPreparation()
                    "MCP server changed."
                }
                if (access.logout && oauthBusy(owner, OAuthTarget.Mcp(access.name))) {
                    rejectBusiness(BusinessErrorCode.OAUTH_BUSY)
                }
            }
            val before = mapOf(id to old.config)
            val after = transform(before)
            check(after.keys == before.keys)
            val written = before != after
            if (written) {
                val http = after.getValue(id) as StreamableHttp
                check(old.http?.copy(oauth = http.oauth) == http)
                if (claim != null) {
                    validateMcpConfigurationUpdate(before, after)
                } else if (commit == null && !checkNotNull(access).logout && oauthBusy(owner, OAuthTarget.Mcp(old.ref.name))) {
                    // A concurrent prepare may have won admission while dynamic registration was in flight.
                    rejectBusiness(BusinessErrorCode.OAUTH_BUSY)
                }
                persist(old, old.copy(config = http), loginCommit = commit != null)
            }
            if (commit != null) {
                check(commit.binding.permits(checkNotNull(access).caller, owner, OAuthTarget.Mcp(old.ref.name)))
                commit.complete(this)
            }
            if (claim != null && written) check(claim.finishCommitted(this)) { "MCP refresh claim expired." }
            Triple(after, written, old.ref)
        }
        // Bind only the successful first read, never an intermediate database retry or a later recheck.
        if (access != null && commit == null) access.bindPreparation(checkNotNull(original))
        if (written) {
            claim?.persisted = true
            afterCommit(emptyList())
        }
        return result
    }
}

private fun JdbcTransaction.persist(old: McpRow?, new: McpRow?, loginCommit: Boolean = false): McpServerRef? {
    if (new == null) {
        val ref = checkNotNull(old).ref
        statement("DELETE FROM cloud_mcp_servers WHERE $oauthOwnerSql AND server_id=? AND generation=?",
            *ref.owner.oauthArgs, ref.serverId, ref.generation,
        ) { check(it.executeUpdate() == 1) }
        return null
    }
    val ref = new.ref
    val ownerOnly = old != null && old.ref.owner != ref.owner && old.ref.name == ref.name && old.config == new.config
    val payloadArgs: Array<String?> = if (ownerOnly) {
        emptyArray()
    } else {
        arrayOf(
            ref.name,
            Json.encodeToString<McpServerConfiguration>(new.http?.copy(oauth = null) ?: new.config),
            new.http?.oauth?.let { Json.encodeToString<McpOAuthConfiguration>(it) },
        )
    }
    try {
        if (old == null) {
            statement(
                """INSERT INTO cloud_mcp_servers(owner_kind,tenant_id,user_id,server_id,name,config_json,oauth_state_json,created_at,updated_at)
                   VALUES (?,?,?,?,?,?::jsonb,?::jsonb,now(),now())""",
                *ref.owner.oauthArgs, ref.serverId, *payloadArgs,
            ) { check(it.executeUpdate() == 1) }
            return ref
        }
        val payloadAssignments = if (ownerOnly) "" else "name=?, config_json=?::jsonb, oauth_state_json=?::jsonb, "
        val invalidation = if (old.invalidatesHttp(new, loginCommit)) 1L else 0L
        statement(
            """UPDATE cloud_mcp_servers SET owner_kind=?, user_id=?, ${payloadAssignments}updated_at=now(),
               generation=generation+1, http_epoch=http_epoch+?
               WHERE $oauthOwnerSql AND server_id=? AND generation=?""",
            ref.owner.dbKind, ref.owner.dbUserId, *payloadArgs, invalidation,
            *old.ref.owner.oauthArgs, old.serverId, old.ref.generation,
        ) { check(it.executeUpdate() == 1) }
        return ref.copy(generation = ref.generation + 1)
    } catch (failure: SQLException) {
        if (failure.sqlState == "23505") {
            val code = if (old != null && old.ref.owner != ref.owner) {
                BusinessErrorCode.RESOURCE_NAME_CONFLICT
            } else {
                BusinessErrorCode.INVALID_SETTINGS
            }
            rejectBusiness(code, "MCP server name is already in use.")
        }
        throw failure
    }
}
