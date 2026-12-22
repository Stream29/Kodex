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
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.PreparedMcpOAuthLogin
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext

/** Default application-wide [McpManager] implementation. */
public expect class McpManagerImpl : McpManager {
    override val servers: StateFlow<List<McpManagedServerState>>

    override suspend fun logout(serverName: String)
    override suspend fun reconnect(serverName: String)
    override fun close()

    public suspend fun prepareLogin(
        serverName: String,
        expectedRedirectUri: String? = null,
    ): PreparedMcpOAuthLogin

    public suspend fun commitLogin(
        serverName: String,
        context: McpOAuthPendingContext,
        initialized: McpOAuthConfiguration.Initialized,
    )

    /**
     * Coordinates a full-value settings commit with manager commands.
     * [commit] must compare/persist at the actual store's write boundary; this
     * command lock is not a replacement for file CAS or token-refresh locking.
     * No Replace intent, invalidate or reconnect is inferred from equal values.
     * @throws IllegalStateException If the manager is closed.
     * @throws Throwable If [commit] fails.
     */
    public suspend fun commitConfigurationChange(
        expect: Map<String, McpServerConfiguration>,
        update: Map<String, McpServerConfiguration>,
        commit: suspend () -> Boolean,
    ): Boolean
}

/** Creates an independently owned manager under this scope. */
public expect fun CoroutineScope.McpManagerImpl(
    store: McpConfigurationStore,
    service: McpService,
    loginPreparer: McpOAuthLoginPreparer,
    authorizingServers: StateFlow<Set<String>>? = null,
): McpManagerImpl

/**
 * Application-wide [McpService] backed by the MCP client.
 *
 * Complete settings snapshots retain unchanged client owners and replace only configurations
 * whose connection identity changed. Connecting and failed clients remain published.
 */
public expect class McpServiceImpl : McpService, CoroutineScope {
    override val coroutineContext: CoroutineContext
    override val clients: StateFlow<Map<String, McpClient>>
    override val authentication: StateFlow<Map<String, McpAuthenticationState>>
    override fun close()

    /**
     * Seals this service, stops settings reconciliation, retires all active and pending
     * owners in parallel, closes any service-owned process client after retirements settle,
     * and waits for completion.
     *
     * @throws Throwable the first saved release failure (with distinct later failures suppressed).
     */
    public suspend fun closeAndJoin()
}

/**
 * Creates an independently cancellable MCP service under this scope.
 * Stdio uses the host user's home unless [stdioWorkingDirectoryOverride] supplies a test home.
 * [httpClientFactory] and [processClientFactory] are invoked lazily only when a runnable server
 * requires that transport; caller-supplied clients remain caller-owned.
 */
public expect fun CoroutineScope.McpServiceImpl(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore? = null,
    tokenRefresher: McpOAuthTokenRefresher? = null,
    stdioWorkingDirectoryOverride: Path? = null,
    httpClientFactory: (() -> HttpClient)? = null,
    processClientFactory: (() -> ProcessClient)? = null,
    coordinateRefresh: McpRefreshCoordinator? = null,
): McpServiceImpl

/** Shared OAuth browser-login preparation and token-refresh implementation for Streamable HTTP servers. */
public expect class DefaultMcpOAuthClient : McpOAuthLoginPreparer, McpOAuthTokenRefresher {
    /**
     * Discovers/registers and prepares PKCE without opening a callback listener.
     *
     * @throws IllegalArgumentException if the configuration is not OAuth-uninitialized or OAuth
     * identity/capability validation fails.
     * @throws IllegalStateException if required metadata fields are missing, neither a client id
     * nor a registration endpoint is available, or dynamic registration is rejected.
     */
    override suspend fun prepare(
        configuration: McpServerConfiguration.StreamableHttp,
    ): PreparedMcpOAuthLogin

    public suspend fun exchangeAuthorizationCode(
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized

    override suspend fun refresh(
        configuration: McpOAuthConfiguration.Initialized,
    ): McpOAuthConfiguration.Initialized
}

/** Creates one OAuth client whose HTTP lifetime follows this scope. */
public expect fun CoroutineScope.DefaultMcpOAuthClient(): DefaultMcpOAuthClient
