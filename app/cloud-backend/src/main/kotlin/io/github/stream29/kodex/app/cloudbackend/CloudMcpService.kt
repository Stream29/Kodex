package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.environment.host.StdioMcpTarget
import io.github.stream29.kodex.environment.host.enabledStdioTarget
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.impl.McpServiceImpl
import io.github.stream29.kodex.mcp.impl.validateMcpConfigurationUpdate
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.server.BackendMcpRuntime
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal fun CloudEnvironmentRuntimeBridge.cloudMcpRuntime(
    tokenStore: PostgresDeviceTokenStore,
    persistence: PostgresUnifiedSettingsPersistence? = null,
): BackendMcpRuntime =
    BackendMcpRuntime(
        createService = { settings, store, refresher ->
            cloudMcpService(settings, store, refresher, this@cloudMcpRuntime, persistence?.let(::PostgresMcpRefresh))
        },
        isStdioEnvironmentAvailable = tokenStore::isMcpStdioEnvironmentAvailable,
    )

internal fun CoroutineScope.cloudMcpService(
    settings: StateFlow<BackendSettings>,
    store: McpConfigurationStore,
    refresher: McpOAuthTokenRefresher,
    bridge: CloudEnvironmentRuntimeBridge,
    coordinator: PostgresMcpRefresh? = null,
): McpService {
    val initial = settings.value.mcpServers
    validateMcpConfigurationUpdate(initial, initial)
    val scope = supervisorChildScope()
    return try {
        CloudMcpService(scope, settings, store, refresher, bridge, coordinator)
    } catch (failure: Throwable) {
        scope.cancel()
        throw failure
    }
}

/** Stdio is unrepresentable in the input to the cloud's local client service. */
private class CloudMcpService(
    private val scope: CoroutineScope,
    settings: StateFlow<BackendSettings>,
    store: McpConfigurationStore,
    refresher: McpOAuthTokenRefresher,
    bridge: CloudEnvironmentRuntimeBridge,
    coordinator: PostgresMcpRefresh?,
) : McpService {
    private val httpSettings: StateFlow<McpSettings> = settings.map(::httpOnlySettings)
        .stateIn(scope, SharingStarted.Eagerly, httpOnlySettings(settings.value))
    private val localHttpClients = scope.McpServiceImpl(
        settings = httpSettings,
        configurationStore = store,
        tokenRefresher = refresher,
        coordinateRefresh = coordinator,
        processClientFactory = { error("Cloud MCP service must not instantiate ProcessClient.") },
    )
    private val remoteStdioProxyClients = RemoteStdioProxyClients(scope, settings, bridge)

    override val clients: StateFlow<Map<String, McpClient>> =
        combine(settings, localHttpClients.clients, remoteStdioProxyClients.clients, ::routeClients)
            .stateIn(scope, SharingStarted.Eagerly, routeClients(
                settings.value, localHttpClients.clients.value, remoteStdioProxyClients.clients.value,
            ))

    override val authentication: StateFlow<Map<String, McpAuthenticationState>> =
        combine(settings, localHttpClients.authentication, ::routeAuthentication)
            .stateIn(scope, SharingStarted.Eagerly, routeAuthentication(
                settings.value, localHttpClients.authentication.value,
            ))

    override fun close() {
        scope.cancel()
        remoteStdioProxyClients.close()
        localHttpClients.close()
    }
}

internal fun BackendSettings.enabledStdioTargets(): Map<String, StdioMcpTarget> =
    mcpServers.mapNotNull { (name, config) -> config.enabledStdioTarget()?.let { name to it } }.toMap()

private fun httpOnlySettings(settings: BackendSettings): McpSettings =
    HttpMcpSettings(settings.mcpServers.filterValues { it is McpServerConfiguration.StreamableHttp })

private data class HttpMcpSettings(
    override val mcpServers: Map<String, McpServerConfiguration>,
) : McpSettings

private fun routeClients(
    settings: BackendSettings,
    http: Map<String, McpClient>,
    stdio: Map<String, RemoteStdioMcpClient>,
): Map<String, McpClient> = settings.mcpServers.mapNotNull { (name, config) ->
    if (!config.enabled) return@mapNotNull null
    val client = when (config) {
        is McpServerConfiguration.StreamableHttp -> http[name]
        is McpServerConfiguration.Stdio -> stdio[name]?.takeIf { it.target == config.enabledStdioTarget() }
    }
    client?.let { name to it }
}.toMap()

private fun routeAuthentication(
    settings: BackendSettings, http: Map<String, McpAuthenticationState>,
): Map<String, McpAuthenticationState> = settings.mcpServers.mapValues { (name, config) ->
    when (config) {
        is McpServerConfiguration.StreamableHttp -> http[name] ?: McpAuthenticationState.NotConfigured
        is McpServerConfiguration.Stdio -> McpAuthenticationState.NotConfigured
    }
}
