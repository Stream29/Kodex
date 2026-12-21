@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpManager
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.PreparedMcpOAuthLogin
import io.github.stream29.kodex.mcp.contract.projectMcpServers
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Default application-wide [McpManager] implementation. */
public actual class McpManagerImpl internal constructor(
    scope: CoroutineScope,
    private val store: McpConfigurationStore,
    private val service: McpService,
    private val loginPreparer: McpOAuthLoginPreparer,
) : McpManager {
    private val scope = scope.supervisorChildScope()
    private val commandMutex = Mutex()
    private val publishMutex = Mutex()
    private val authenticationOverrides =
        MutableStateFlow<Map<String, McpAuthenticationState>>(emptyMap())
    private val mutableServers = MutableStateFlow(projectNow())
    private var closed = false

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    actual override val servers: StateFlow<List<McpManagedServerState>> =
        object : StateFlow<List<McpManagedServerState>> {
            override val value: List<McpManagedServerState> get() = projectNow()
            override val replayCache: List<List<McpManagedServerState>> get() = listOf(value)
            override suspend fun collect(collector: FlowCollector<List<McpManagedServerState>>): Nothing {
                publishNow()
                mutableServers.collect(collector)
            }
        }

    init {
        this.scope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            val clientStates = service.clients.flatMapLatest { clients ->
                val activeClients = clients.values.toList()
                if (activeClients.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(activeClients.map(McpClient::state)) { states -> states.toList() }
                }
            }
            combine(
                store.configurations,
                clientStates,
                service.authentication,
                authenticationOverrides,
            ) { _, _, _, _ -> Unit }
                .collect { publishNow() }
        }
    }

    public actual suspend fun prepareLogin(
        serverName: String,
        expectedRedirectUri: String?,
    ): PreparedMcpOAuthLogin =
        command {
            // Read through the store: registration on another replica may precede its notification.
            val configuration = store.update { it }[serverName]
                as? McpServerConfiguration.StreamableHttp
                ?: throw IllegalArgumentException(
                    "MCP server '$serverName' does not support browser OAuth.",
                )
            val oauth = configuration.oauth
                ?: throw IllegalArgumentException(
                    "MCP server '$serverName' has no OAuth configuration.",
                )
            require(expectedRedirectUri == null || oauth.client.redirectUri == expectedRedirectUri) {
                "The callback address does not match the MCP configuration."
            }
            val uninitialized = oauth.toUninitialized()
            val loginConfiguration = configuration.copy(oauth = uninitialized)
            authenticationOverrides.value -= serverName
            val preparedLogin = try {
                loginPreparer.prepare(loginConfiguration)
            } catch (cancellation: CancellationException) {
                authenticationOverrides.value -= serverName
                throw cancellation
            } catch (failure: Throwable) {
                val diagnostic = failure.asMcpDiagnosticException("Authorization preparation failed", configuration.diagnosticSecrets())
                authenticationOverrides.value +=
                    serverName to McpAuthenticationState.Failed(checkNotNull(diagnostic.message))
                if (failure is IllegalArgumentException) throw IllegalArgumentException(diagnostic.message)
                throw diagnostic
            }
            val prepared = preparedLogin.preparedConfiguration
            try {
                require(expectedRedirectUri == null || prepared.client.redirectUri == expectedRedirectUri) {
                    "The callback address does not match the MCP configuration."
                }
                if (prepared != uninitialized) {
                    store.update { current ->
                        val latest = current[serverName]
                            as? McpServerConfiguration.StreamableHttp
                            ?: throw IllegalStateException(
                                "MCP server '$serverName' changed during authorization.",
                            )
                        require(
                            latest.url == configuration.url &&
                                latest.oauth?.loginIdentity() == uninitialized.loginIdentity(),
                        ) {
                            "MCP server '$serverName' changed during authorization."
                        }
                        current + (serverName to latest.copy(oauth = prepared))
                    }
                }
            } catch (cancellation: CancellationException) {
                authenticationOverrides.value -= serverName
                throw cancellation
            } catch (failure: Throwable) {
                val diagnostic = failure.asMcpDiagnosticException(
                    "Saving prepared authorization failed",
                    configuration.diagnosticSecrets() + listOfNotNull(prepared.client.clientSecret?.value),
                )
                authenticationOverrides.value +=
                    serverName to McpAuthenticationState.Failed(checkNotNull(diagnostic.message))
                if (failure is IllegalArgumentException) throw IllegalArgumentException(diagnostic.message)
                throw diagnostic
            }
            preparedLogin
        }

    public actual suspend fun commitLogin(
        serverName: String,
        context: McpOAuthPendingContext,
        initialized: McpOAuthConfiguration.Initialized,
    ): Unit = command {
        store.update { current ->
            val latest = current[serverName] as? McpServerConfiguration.StreamableHttp
            check(latest != null && latest.url == context.serverUrl &&
                latest.oauth?.loginIdentity() == context.oauth.loginIdentity()
            ) {
                "MCP server '$serverName' changed during authorization."
            }
            current + (serverName to latest.copy(oauth = initialized))
        }
        authenticationOverrides.value -= serverName
    }

    /*
     * Keep logout independent from browser-attempt cancellation: the caller
     * explicitly cancels first when dismissing a pending authorization.
     */
    actual override suspend fun logout(serverName: String) {
        command {
            store.update { current ->
                val latest = current[serverName]
                val http = latest as? McpServerConfiguration.StreamableHttp
                    ?: throw IllegalArgumentException(
                        "MCP server '$serverName' does not support OAuth.",
                        if (latest == null) McpOperationRejected(McpOperationRejected.Reason.MissingServer) else null,
                    )
                val oauth = http.oauth
                    ?: throw IllegalArgumentException(
                        "MCP server '$serverName' has no OAuth configuration.",
                    )
                current + (serverName to http.copy(oauth = oauth.toUninitialized()))
            }
            authenticationOverrides.value -= serverName
        }
    }

    actual override suspend fun reconnect(serverName: String) {
        val client = service.clients.value[serverName] ?: run {
            val reason = when (store.configurations.value[serverName]?.enabled) {
                null -> McpOperationRejected.Reason.MissingServer
                false -> McpOperationRejected.Reason.DisabledServer
                true -> McpOperationRejected.Reason.ClientUnavailable
            }
            throw IllegalArgumentException("MCP server '$serverName' is not connected.", McpOperationRejected(reason))
        }
        client.reconnect()
    }

    /**
     * Coordinates a full-value settings commit with manager commands.
     * [commit] must compare/persist at the actual store's write boundary; this
     * command lock is not a replacement for file CAS or token-refresh locking.
     * No Replace intent, invalidate or reconnect is inferred from equal values.
     */
    public actual suspend fun commitConfigurationChange(
        expect: Map<String, McpServerConfiguration>,
        update: Map<String, McpServerConfiguration>,
        commit: suspend () -> Boolean,
    ): Boolean = command {
        if (!commit()) return@command false
        val changedNames = (expect.keys + update.keys).filter { expect[it] != update[it] }
        authenticationOverrides.value -= changedNames.toSet()
        true
    }

    actual override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
    }

    private suspend fun <T> command(block: suspend () -> T): T {
        check(!closed) { "The MCP manager is closed." }
        return commandMutex.withLock { block() }
    }

    private fun projectNow(): List<McpManagedServerState> =
        projectMcpServers(
            configs = store.configurations.value,
            clients = service.clients.value,
            authStates = service.authentication.value + authenticationOverrides.value,
        )

    private suspend fun publishNow() {
        publishMutex.withLock {
            mutableServers.value = projectNow()
        }
    }
}

/** Creates an independently owned manager under this scope. */
public actual fun CoroutineScope.McpManagerImpl(
    store: McpConfigurationStore,
    service: McpService,
    loginPreparer: McpOAuthLoginPreparer,
): McpManagerImpl =
    McpManagerImpl(
        scope = this,
        store = store,
        service = service,
        loginPreparer = loginPreparer,
    )

private fun McpOAuthConfiguration.toUninitialized(): McpOAuthConfiguration.Uninitialized =
    McpOAuthConfiguration.Uninitialized(
        client = client,
        resource = resource,
        scopes = scopes,
    )

private data class OAuthLoginIdentity(
    val clientId: String?,
    val clientSecret: McpSecret?,
    val redirectUri: String,
    val authorizationEndpoint: String?,
    val tokenEndpoint: String?,
    val resource: String?,
    val scopes: List<String>,
)

private fun McpOAuthConfiguration.loginIdentity(): OAuthLoginIdentity =
    OAuthLoginIdentity(
        clientId = client.clientId,
        clientSecret = client.clientSecret,
        redirectUri = client.redirectUri,
        authorizationEndpoint = client.authorizationEndpoint,
        tokenEndpoint = client.tokenEndpoint,
        resource = resource,
        scopes = scopes,
    )
