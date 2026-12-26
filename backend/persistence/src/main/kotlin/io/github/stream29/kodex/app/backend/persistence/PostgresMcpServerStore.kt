package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.mcp.cloud.McpServerRef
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
import io.github.stream29.kodex.mcp.contract.McpService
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

internal data class McpRow(val ref: McpServerRef, val config: McpServerConfiguration) {
    val serverId get() = ref.serverId
    val http get() = config as? StreamableHttp
}

private fun ResultSet.mcpRow(): McpRow {
    val owner = resourceOwner(getString("owner_kind"), getString("tenant_id"), getString("user_id"))
    val ref = McpServerRef(getString("server_id"), owner, getString("name"), getLong("generation"))
    val config = Json.decodeFromString<McpServerConfiguration>(getString("config_json"))
    val oauth = getString("oauth_state_json")?.let { Json.decodeFromString<McpOAuthConfiguration>(it) }
    return McpRow(ref, if (config is StreamableHttp) config.copy(oauth = oauth) else config)
}

internal fun JdbcTransaction.requireMcpServer(owner: ResourceOwner, name: String): McpRow = statement(
    "SELECT * FROM cloud_mcp_servers WHERE $oauthOwnerSql AND name=? FOR UPDATE", *owner.oauthArgs, name,
) { stmt ->
    stmt.executeQuery().use { rows ->
        if (!rows.next()) rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)
        rows.mcpRow()
    }
}

internal fun JdbcTransaction.mcpById(owner: ResourceOwner, id: String, lock: Boolean = false): McpRow? = statement(
    "SELECT * FROM cloud_mcp_servers WHERE $oauthOwnerSql AND server_id=?" + if (lock) " FOR UPDATE" else "",
    *owner.oauthArgs, id,
) { stmt -> stmt.executeQuery().use { if (it.next()) it.mcpRow() else null } }

private fun McpServerConfiguration.enabled(value: Boolean): McpServerConfiguration = when (this) {
    is StreamableHttp -> copy(enabled = value)
    is Stdio -> copy(enabled = value)
}

private data class McpSnapshot(
    val rows: Map<String, McpRow>,
    override val mcpServers: Map<String, McpServerConfiguration>,
) : McpSettings {
    val configurations = rows.mapValues { it.value.config }

    // A stale manager state can still describe the previous binding or even another transport.
    val unavailable = projectMcpServers(
        configurations.filterKeys { it !in mcpServers }, emptyMap(), emptyMap(),
    ).map { state ->
        if (state.enabled) state.copy(connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline))
        else state
    }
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

    override fun bind(states: List<McpManagedServerState>): List<McpManagedServerState> =
        states.asSequence().filter { it.serverName in snapshot.mcpServers }
            .plus(snapshot.unavailable)
            .mapNotNull { snapshot.rows.getValue(it.serverName).ref.bind(it) }
            .toList()
}

/** Invalid legacy or subsequently revoked bindings remain editable but must not reach a daemon. */
private suspend fun PostgresDatabase.readMcpSnapshot(): McpSnapshot = suspendTransaction {
    statement(
        """SELECT m.*, e.owner_kind AS env_kind, e.user_id AS env_user, e.tenant_id AS env_tenant
           FROM cloud_mcp_servers m LEFT JOIN cloud_environments e
             ON e.environment_id=m.config_json->>'environment_id' AND e.revoked_at IS NULL
           WHERE m.user_id IS NULL OR EXISTS (SELECT 1 FROM users u WHERE u.user_id=m.user_id
                                             AND u.tenant_id=m.tenant_id AND u.deleting_at IS NULL)""",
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

    public fun servers(caller: UserContext, manager: McpManager): Flow<List<McpManagedServerState>> =
        manager.servers.map { states ->
            states.mapNotNull { it.projectFor(caller) }.sortedBy { it.serverName }
        }.distinctUntilChanged()

    public fun clients(caller: UserContext, service: McpService): Map<String, McpClient> {
        val current = snapshot.value
        return buildMap {
            for ((id, client) in service.clients.value) {
                if (current.mcpServers[id]?.enabled != true) continue
                val row = current.rows.getValue(id)
                val bound = row.ref.bind(caller, client) { write ->
                    database.suspendTransaction {
                        if (write) requireResourceWrite(caller, row.ref.owner)
                        // Reject retained handles after a membership deletion, rename or credential change.
                        statement(
                            """SELECT 1 FROM cloud_mcp_servers WHERE $oauthOwnerSql AND server_id=? AND generation=?
                               AND tenant_id=? AND (user_id IS NULL OR user_id=?)
                               AND EXISTS (SELECT 1 FROM users WHERE user_id=? AND tenant_id=? AND deleting_at IS NULL)""",
                            *row.ref.owner.oauthArgs, id, row.ref.generation, caller.tenantId.value, caller.userId.value,
                            caller.userId.value, caller.tenantId.value,
                        ) { stmt ->
                            require(stmt.executeQuery().use { it.next() }) { "MCP server is unavailable." }
                        }
                        (row.config as? Stdio)?.let { requireEnvironmentBinding(row.ref.owner, it.environmentId) }
                    }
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

    public suspend fun refresh(): Unit = refreshMutex.withLock {
        val beforeRead = configs.value.failures
        val current = database.readMcpSnapshot()
        snapshot.value = current
        configs.update { it.reconcile(current, beforeRead = beforeRead) }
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

    public suspend fun save(
        caller: UserContext, owner: ResourceOwner, draft: McpServerDraft, expected: McpServerRef? = null,
    ): McpServerRef {
        val name = resolveMcpServerName(draft.serverName, expected?.name)
        return checkNotNull(edit(caller, owner, expected) { old ->
            val config = draft.toConfiguration(old?.config, preserveOAuth = old?.ref?.name == name)
            McpRow(old?.ref?.copy(name = name) ?: McpServerRef(UUID.randomUUID().toString(), owner, name, 0), config)
        })
    }

    public suspend fun setEnabled(caller: UserContext, expected: McpServerRef, enabled: Boolean): McpServerRef =
        checkNotNull(edit(caller, expected.owner, expected, requireStdioBinding = enabled) { old ->
            checkNotNull(old)
            old.copy(config = old.config.enabled(enabled))
        })

    public suspend fun delete(caller: UserContext, expected: McpServerRef) {
        edit(caller, expected.owner, expected) { null }
    }

    public suspend fun logout(caller: UserContext, owner: ResourceOwner, name: String, login: McpLogin) {
        val id = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            requireMcpServer(owner, name).serverId
        }
        withContext(McpWrite(caller, owner, id, name, logout = true)) { login.logoutMcpServer(id, busy = false) }
    }

    private suspend fun edit(
        caller: UserContext, owner: ResourceOwner, expected: McpServerRef?,
        requireStdioBinding: Boolean = true,
        transform: (McpRow?) -> McpRow?,
    ): McpServerRef? {
        val (next, cancelled) = database.suspendTransaction {
            requireResourceWrite(caller, owner)
            val old = expected?.let { requireMcpServer(owner, it.name) }
            require(old?.ref == expected) { "MCP server changed." }
            val new = transform(old)
            val before = old?.let { mapOf(it.ref.name to it.config) }.orEmpty()
            val after = new?.let { mapOf(it.ref.name to it.config) }.orEmpty()
            validateMcpConfigurationUpdate(before, after)
            if (requireStdioBinding) {
                (new?.config as? Stdio)?.let { requireEnvironmentBinding(owner, it.environmentId) }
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
                persist(old, old.copy(config = http))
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

private fun JdbcTransaction.persist(old: McpRow?, new: McpRow?): McpServerRef? {
    if (new == null) {
        val ref = checkNotNull(old).ref
        statement("DELETE FROM cloud_mcp_servers WHERE $oauthOwnerSql AND server_id=? AND generation=?",
            *ref.owner.oauthArgs, ref.serverId, ref.generation,
        ) { check(it.executeUpdate() == 1) }
        return null
    }
    val ref = new.ref
    val config = Json.encodeToString<McpServerConfiguration>(new.http?.copy(oauth = null) ?: new.config)
    val oauth = new.http?.oauth?.let { Json.encodeToString<McpOAuthConfiguration>(it) }
    try {
        if (old == null) {
            statement(
                """INSERT INTO cloud_mcp_servers(owner_kind,tenant_id,user_id,server_id,name,config_json,oauth_state_json,created_at,updated_at)
                   VALUES (?,?,?,?,?,?::jsonb,?::jsonb,now(),now())""",
                *ref.owner.oauthArgs, ref.serverId, ref.name, config, oauth,
            ) { check(it.executeUpdate() == 1) }
            return ref
        }
        statement(
            """UPDATE cloud_mcp_servers SET name=?, config_json=?::jsonb, oauth_state_json=?::jsonb,
               updated_at=now(), generation=generation+1 WHERE $oauthOwnerSql AND server_id=? AND generation=?""",
            ref.name, config, oauth, *ref.owner.oauthArgs, ref.serverId, ref.generation,
        ) { check(it.executeUpdate() == 1) }
        return ref.copy(generation = ref.generation + 1)
    } catch (failure: SQLException) {
        if (failure.sqlState == "23505") rejectBusiness(BusinessErrorCode.INVALID_SETTINGS, "MCP server name is already in use.")
        throw failure
    }
}
