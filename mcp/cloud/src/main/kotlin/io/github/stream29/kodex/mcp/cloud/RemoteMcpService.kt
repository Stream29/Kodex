package io.github.stream29.kodex.mcp.cloud

import io.github.stream29.kodex.mcp.backend.BoundMcpSettings
import io.github.stream29.kodex.mcp.backend.ManagedMcpService
import io.github.stream29.kodex.mcp.backend.McpBackgroundAdmission
import io.github.stream29.kodex.mcp.backend.McpHttpBinding
import io.github.stream29.kodex.mcp.backend.createMcpService
import io.github.stream29.kodex.mcp.backend.httpBinding
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.validateMcpConfigurationUpdate
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

public fun CoroutineScope.remoteMcpService(
    settings: StateFlow<McpSettings>,
    store: McpConfigurationStore,
    refresher: McpOAuthTokenRefresher,
    bridge: RemoteStdioBinding,
    coordinator: McpRefreshCoordinator? = null,
    backgroundAdmission: McpBackgroundAdmission? = null,
): RemoteMcpService {
    val initial = settings.value.mcpServers
    validateMcpConfigurationUpdate(initial, initial)
    val scope = supervisorChildScope()
    return try {
        RemoteMcpService(scope, settings, store, refresher, bridge, coordinator, backgroundAdmission)
    } catch (failure: Throwable) {
        scope.cancel()
        throw failure
    }
}

/** Stdio is unrepresentable in the input to the cloud's local client service. */
public class RemoteMcpService internal constructor(
    private val scope: CoroutineScope,
    settings: StateFlow<McpSettings>,
    store: McpConfigurationStore,
    refresher: McpOAuthTokenRefresher,
    bridge: RemoteStdioBinding,
    coordinator: McpRefreshCoordinator?,
    backgroundAdmission: McpBackgroundAdmission? = null,
) : McpService {
    private val httpSettings: StateFlow<McpSettings> = settings.map(::httpOnlySettings)
        .stateIn(scope, SharingStarted.Eagerly, httpOnlySettings(settings.value))
    private val localHttpClients: ManagedMcpService = scope.createMcpService(
        settings = httpSettings,
        configurationStore = store,
        tokenRefresher = refresher,
        coordinateRefresh = coordinator,
        shellClientFactory = { error("Cloud MCP service must not instantiate HostShellClient.") },
        backgroundAdmission = backgroundAdmission,
    )
    private val remoteStdioProxyClients = RemoteStdioProxyClients(scope, settings, bridge)

    /** Withdraws new HTTP MCP connects/refreshes without disrupting existing stdio settlement channels. */
    public fun preseal() {
        localHttpClients.preseal()
    }

    /** Re-opens HTTP MCP connects/refreshes after an authorized reversible pre-seal revoke. */
    public fun reopenPreseal() {
        localHttpClients.reopenPreseal()
    }

    /** A combined route may lag either source. Bind only the actual publication, never a wrapper. */
    public fun canBind(settings: BoundMcpSettings, id: String, client: McpClient): Boolean =
        settings.matchesRoute(id, client) &&
            (client is RemoteStdioMcpClient || isPublishedHttp(id, client))

    public fun isPublishedHttp(id: String, client: McpClient): Boolean =
        localHttpClients.clients.value[id] === client

    public override val clients: StateFlow<Map<String, McpClient>> =
        combine(settings, localHttpClients.clients, remoteStdioProxyClients.clients, ::routeClients)
            .stateIn(scope, SharingStarted.Eagerly, routeClients(
                settings.value, localHttpClients.clients.value, remoteStdioProxyClients.clients.value,
            ))

    public override val authentication: StateFlow<Map<String, McpAuthenticationState>> =
        combine(settings, localHttpClients.authentication, ::routeAuthentication)
            .stateIn(scope, SharingStarted.Eagerly, routeAuthentication(
                settings.value, localHttpClients.authentication.value,
            ))

    public override fun close() {
        scope.cancel()
        remoteStdioProxyClients.close()
        localHttpClients.close()
    }
}

internal fun McpSettings.enabledStdioTargets(): Map<String, StdioMcpTarget> =
    mcpServers.mapNotNull { (name, config) -> config.enabledStdioTarget()?.let { name to it } }.toMap()

private fun httpOnlySettings(settings: McpSettings): McpSettings {
    val http = settings.mcpServers.filterValues { it is McpServerConfiguration.StreamableHttp }
    return if (settings is BoundMcpSettings) BoundHttpSettings(http, settings.httpBindings)
        else HttpMcpSettings(http)
}

private data class HttpMcpSettings(
    public override val mcpServers: Map<String, McpServerConfiguration>,
) : McpSettings

private data class BoundHttpSettings(
    override val mcpServers: Map<String, McpServerConfiguration>,
    override val httpBindings: Map<String, McpHttpBinding>,
) : BoundMcpSettings

/** Binding equality is independent of catalog publication (e.g. for explicit reconnect). */
public fun McpClient.matchesHttpBinding(
    id: String, config: McpServerConfiguration, expected: McpHttpBinding,
): Boolean = serverName == id && config is McpServerConfiguration.StreamableHttp &&
    config.enabled && httpBinding == expected

private fun McpSettings.matchesRoute(id: String, client: McpClient): Boolean {
    val config = mcpServers[id] ?: return false
    return when (config) {
        is McpServerConfiguration.StreamableHttp -> if (this is BoundMcpSettings) {
            client.matchesHttpBinding(id, config, httpBindings[id] ?: return false)
        } else config.enabled && client.serverName == id && client.httpBinding == null
        is McpServerConfiguration.Stdio -> client is RemoteStdioMcpClient &&
            client.serverName == id && client.target == config.enabledStdioTarget()
    }
}

private fun routeClients(
    settings: McpSettings,
    http: Map<String, McpClient>,
    stdio: Map<String, RemoteStdioMcpClient>,
): Map<String, McpClient> = settings.mcpServers.mapNotNull { (name, config) ->
    val client = when (config) {
        is McpServerConfiguration.StreamableHttp -> http[name]
        is McpServerConfiguration.Stdio -> stdio[name]
    }
    client?.takeIf { settings.matchesRoute(name, it) }?.let { name to it }
}.toMap()

private fun routeAuthentication(
    settings: McpSettings, http: Map<String, McpAuthenticationState>,
): Map<String, McpAuthenticationState> = settings.mcpServers.mapValues { (name, config) ->
    when (config) {
        is McpServerConfiguration.StreamableHttp -> http[name] ?: McpAuthenticationState.NotConfigured
        is McpServerConfiguration.Stdio -> McpAuthenticationState.NotConfigured
    }
}
