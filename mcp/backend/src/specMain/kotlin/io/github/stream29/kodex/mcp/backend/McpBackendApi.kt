@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.backend

import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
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
import io.github.stream29.kodex.utils.shellclient.HostShellClient
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

/** One HTTP lifetime within a stable server ID. Independent of the editor's row version. */
public data class McpHttpBinding(public val epoch: Long, public val name: String)

/** Each HTTP configuration and its binding must come from the same snapshot. */
public interface BoundMcpSettings : McpSettings {
    public val httpBindings: Map<String, McpHttpBinding>
}

/** Creation binding of a raw publication, absent for unbound services and other transports. */
public expect val McpClient.httpBinding: McpHttpBinding?

/** True for local HTTP clients (including auth-blocked HTTP), regardless of whether a binding is attached. */
public expect val McpClient.isHttpClient: Boolean

/** Compares the connection inputs, excluding enablement, presentation and rotating tokens. */
public expect fun McpServerConfiguration.StreamableHttp.sameConnectionAs(
    other: McpServerConfiguration.StreamableHttp,
): Boolean

/** Coordinates configuration writes and OAuth with runtime management. */
public interface McpBackendManager : McpManager {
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
public expect fun CoroutineScope.createMcpManager(
    store: McpConfigurationStore,
    service: McpService,
    loginPreparer: McpOAuthLoginPreparer,
    authorizingServers: StateFlow<Set<String>>? = null,
): McpBackendManager

/**
 * Optional admission and in-flight join hook for background MCP connects, OAuth token refreshes,
 * and tool-catalog refreshes (e.g. cloud pre-seal withdrawal and drain verification).
 */
public interface McpBackgroundAdmission {
    /** Returns true when new background MCP connects or refreshes may be dispatched. */
    public fun isDispatchAllowed(): Boolean = true

    /**
     * Atomically acquires an in-flight lease before starting an external connect, OAuth token
     * refresh, or tool-catalog refresh. Returns `null` when background admission is closed.
     */
    public fun tryEnterBackground(): AutoCloseable?

    /**
     * Records an external MCP/OAuth side effect whose remote or persistence outcome could not be
     * confirmed (blocking clean drain completion).
     */
    public fun recordUnknownOutcome(code: String) {}
}

/**
 * Application-wide [McpService] backed by the MCP client.
 *
 * Complete settings snapshots retain unchanged client owners and replace only configurations
 * whose connection identity changed. Connecting and failed clients remain published.
 */
public interface ManagedMcpService : McpService, CoroutineScope {
    /** Withdraws new background MCP connect/refresh admission without retiring existing channels. */
    public fun preseal() {}

    /** Re-opens background MCP connect/refresh admission after an authorized reversible revoke. */
    public fun reopenPreseal() {}

    /**
     * Seals this service, stops settings reconciliation, retires all active and pending
     * owners in parallel, closes any service-owned shell client after retirements settle,
     * and waits for completion.
     *
     * @throws Throwable the first saved release failure (with distinct later failures suppressed).
     */
    public suspend fun closeAndJoin()
}

/**
 * Waits only for this local stdio owner's initial attempt. Returns true for an ordinary
 * startup, handshake or catalog failure with no outstanding release, false otherwise.
 * This historical result indicates neither current health nor permission to restart.
 * Cancelling the wait does not cancel the connection attempt.
 */
public expect suspend fun McpClient.awaitOrdinaryStdioInitialFailure(): Boolean

/**
 * Creates an independently cancellable MCP service under this scope.
 * Stdio uses the host user's home unless [stdioWorkingDirectoryOverride] supplies a test home.
 * [httpClientFactory] and [shellClientFactory] are invoked lazily only when a runnable server
 * requires that transport; caller-supplied clients remain caller-owned.
 */
public expect fun CoroutineScope.createMcpService(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore? = null,
    tokenRefresher: McpOAuthTokenRefresher? = null,
    stdioWorkingDirectoryOverride: Path? = null,
    httpClientFactory: (() -> HttpClient)? = null,
    shellClientFactory: (() -> HostShellClient)? = null,
    coordinateRefresh: McpRefreshCoordinator? = null,
    backgroundAdmission: McpBackgroundAdmission? = null,
): ManagedMcpService

/** Shared OAuth browser-login preparation and token-refresh implementation for Streamable HTTP servers. */
public interface McpOAuthOperations : McpOAuthLoginPreparer, McpOAuthTokenRefresher {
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
public expect fun CoroutineScope.createMcpOAuthClient(): McpOAuthOperations

public expect class McpLogin(mcp: McpBackendManager, client: McpOAuthOperations) {
    public suspend fun prepareMcp(serverName: String, redirectUri: String): PreparedMcpOAuthLogin

    public suspend fun completeMcp(
        serverName: String,
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized

    public suspend fun logoutMcpServer(name: String, busy: Boolean)
}
