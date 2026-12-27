package io.github.stream29.kodex.mcp.contract

import kotlinx.coroutines.flow.StateFlow

/** One replica's management frame. Keys remain stable IDs until [bind] attaches the row identity. */
public interface McpManagementSnapshot {
    public val configurations: Map<String, McpServerConfiguration>
    public val preparationFailures: Map<String, McpAuthenticationState.Failed>
    public fun bind(states: List<McpManagedServerState>): List<McpManagedServerState>
}

/** Preparation depends on the complete OAuth state, not on connection identity or static headers. */
public fun McpServerConfiguration?.matchesPreparationTarget(url: String, oauth: McpOAuthConfiguration?): Boolean =
    this is McpServerConfiguration.StreamableHttp && this.url == url && this.oauth == oauth

/** Atomic persistence port shared by the manager and runtime token refresher. */
public interface McpConfigurationStore {
    public val management: StateFlow<McpManagementSnapshot>

    public suspend fun recordPreparationFailure(
        configuration: McpServerConfiguration.StreamableHttp, failure: McpAuthenticationState.Failed,
    )

    public fun clearPreparationFailures(serverIds: Set<String>)

    public suspend fun update(
        transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
    ): Map<String, McpServerConfiguration>
}

/** Refreshes one initialized OAuth token set without changing client identity. */
public fun interface McpOAuthTokenRefresher {
    public suspend fun refresh(
        configuration: McpOAuthConfiguration.Initialized,
    ): McpOAuthConfiguration.Initialized
}

/**
 * Application-wide MCP sanitized-state observer and runtime action coordinator.
 */
public interface McpManager : AutoCloseable {
    public val servers: StateFlow<List<McpManagedServerState>>

    public suspend fun logout(serverName: String): Unit
    public suspend fun reconnect(serverId: String, validate: suspend (McpClient?) -> Unit): Unit

    override fun close(): Unit
}

/**
 * Projects configured MCP servers, active runtime clients, and authentication states into
 * sorted sanitized [McpManagedServerState] snapshots.
 */
public expect fun projectMcpServers(
    configs: Map<String, McpServerConfiguration>,
    clients: Map<String, McpClient>,
    authStates: Map<String, McpAuthenticationState>,
    authorizingServers: Set<String> = emptySet(),
): List<McpManagedServerState>
