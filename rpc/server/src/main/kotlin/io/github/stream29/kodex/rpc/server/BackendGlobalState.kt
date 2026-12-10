package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.BackendSettingsStore
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.impl.McpServiceImpl
import io.github.stream29.kodex.mcp.impl.validateMcpConfigurationUpdate
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.io.files.Path

/**
 * Backend resources for the settings/models/MCP slice of GlobalRpc.
 * The OpenAI client is borrowed from the backend authentication owner.
 * No frontend owns or closes these resources, and no partial GlobalRpc is registered.
 */
internal suspend fun <R> withBackendGlobalState(
    unified: UnifiedSettingsStore,
    agentsHome: Path,
    kodexHome: Path,
    codexHome: Path,
    modelCatalog: OpenAiModelCatalogStore,
    tokenRefresher: McpOAuthTokenRefresher,
    loginPreparer: McpOAuthLoginPreparer,
    mcpRuntime: BackendMcpRuntime? = null,
    block: suspend CoroutineScope.(BackendGlobalState) -> R,
): R = withBackendGlobalState(
    unified = unified,
    agentsHome = agentsHome,
    kodexHome = kodexHome,
    codexHome = codexHome,
    modelCatalog = modelCatalog,
    loginPreparer = loginPreparer,
    serviceFactory = { settings, configurations ->
        if (mcpRuntime != null) {
            mcpRuntime.createService(this, unified.backendStore.settings, configurations, tokenRefresher)
        } else {
            McpServiceImpl(settings, configurations, tokenRefresher)
        }
    },
    isStdioEnvironmentAvailable = mcpRuntime?.isStdioEnvironmentAvailable,
    block = block,
)

internal suspend fun <R> withBackendGlobalState(
    unified: UnifiedSettingsStore,
    agentsHome: Path,
    kodexHome: Path,
    codexHome: Path,
    modelCatalog: OpenAiModelCatalogStore,
    loginPreparer: McpOAuthLoginPreparer,
    serviceFactory: CoroutineScope.(StateFlow<McpSettings>, McpConfigurationStore) -> McpService,
    isStdioEnvironmentAvailable: (suspend (String) -> Boolean)? = null,
    block: suspend CoroutineScope.(BackendGlobalState) -> R,
): R = coroutineScope {
    val store = unified.backendStore
    val owner = supervisorChildScope()
    var service: McpService? = null
    var manager: McpManagerImpl? = null
    var failure: Throwable? = null
    try {
        val configurations = BackendMcpConfigurationStore(store)
        val mcpSettings = store.settings.project(owner) { McpSnapshot(it.mcpServers) }
        val context = store.settings.project(owner) {
            ContextSnapshot(agentsHome, kodexHome, codexHome, it)
        }
        service = owner.serviceFactory(mcpSettings, configurations)
        manager = owner.McpManagerImpl(
            store = configurations,
            service = service,
            loginPreparer = loginPreparer,
        )
        val global = BackendGlobalState(
            unified, configurations, context, service, manager, modelCatalog, isStdioEnvironmentAvailable,
        )
        coroutineScope {
            block(global)
        }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        closeBackendResources(
            failure,
            { manager?.close() },
            { service?.close() },
            { owner.cancelAndJoin() },
        )
    }
}

/**
 * Backend-owned settings/models/MCP state; its resource constructor is implementation-only.
 */
public class BackendGlobalState internal constructor(
    public val unified: UnifiedSettingsStore,
    internal val mcpConfigurations: McpConfigurationStore,
    internal val contextSettings: StateFlow<AgentContextSettings>,
    internal val mcpService: McpService,
    internal val mcpManager: McpManagerImpl,
    internal val modelCatalog: OpenAiModelCatalogStore,
    private val isStdioEnvironmentAvailable: (suspend (String) -> Boolean)?,
) {
    internal val store: BackendSettingsStore get() = unified.backendStore
    internal val settings: StateFlow<BackendSettings> get() = store.settings
    internal val models: StateFlow<List<ModelInfo>> get() = modelCatalog.models
    internal fun modelCatalogStatus(): ModelCatalogStatus = modelCatalog.status.value
    internal suspend fun refreshModelCatalog(): ModelCatalogRefreshResult = modelCatalog.refresh()
    internal val mcpServers: StateFlow<List<McpManagedServerState>> get() = mcpManager.servers

    /** Synchronously projects configured-not-yet-ready servers in the same generation. */
    internal fun projectedMcpServers(): List<McpManagedServerState> =
        mergeConfiguredMcpServers(settings.value.mcpServers, mcpServers.value)

    internal val projectedMcpServersFlow: Flow<List<McpManagedServerState>> =
        combine(settings, mcpServers) { currentSettings, managerStates ->
            mergeConfiguredMcpServers(currentSettings.mcpServers, managerStates)
        }.distinctUntilChanged()

    internal suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState {
        while (true) {
            val current = settings.value
            val existing = current.mcpServers[serverName]
                ?: throw globalRejection(
                    BusinessErrorCode.MCP_SERVER_NOT_FOUND, "MCP server '$serverName' is not configured.",
                )
            if (existing.enabled != enabled) {
                val updatedConfig = when (existing) {
                    is McpServerConfiguration.StreamableHttp -> existing.copy(enabled = enabled)
                    is McpServerConfiguration.Stdio -> existing.copy(enabled = enabled)
                }
                val updated = current.copy(mcpServers = current.mcpServers + (serverName to updatedConfig))
                if (!compareAndSetSettings(current, updated, stdioRejection = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)) {
                    delay(25)
                    continue
                }
            }
            return projectedMcpServers().firstOrNull { it.serverName == serverName }
                ?: throw globalRejection(
                    BusinessErrorCode.MCP_SERVER_NOT_FOUND, "MCP server '$serverName' is not configured.",
                    BusinessEffect.Unknown,
                )
        }
    }

    internal suspend fun compareAndSetSettings(
        expect: BackendSettings,
        update: BackendSettings,
        stdioRejection: BusinessErrorCode = BusinessErrorCode.INVALID_SETTINGS,
    ): Boolean =
        mcpManager.commitConfigurationChange(expect.mcpServers, update.mcpServers) {
            if (settings.value != expect) return@commitConfigurationChange false
            val unavailableMcp = unavailableStdioEnvironments(expect, update)
            val unavailableHooks = unavailableHookEnvironments(expect.hooks, update.hooks)
            store.compareAndSet(expect, update) { current, proposed ->
                try {
                    validateMcpConfigurationUpdate(current.mcpServers, proposed.mcpServers) { id ->
                        if (id in unavailableMcp) throw globalRejection(
                            stdioRejection, "MCP stdio environment '$id' does not exist or is revoked.",
                        )
                    }
                    validateHookEnvironmentsUpdate(current.hooks, proposed.hooks) { id ->
                        if (id in unavailableHooks) throw globalRejection(
                            BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                            "Notification hook environment '$id' does not exist or is revoked.",
                        )
                    }
                } catch (failure: IllegalArgumentException) {
                    if (failure.cause is GlobalOperationRejected) throw failure
                    // This block is only the pure validator, not a store write or MCP reconnect.
                    throw globalRejection(
                        BusinessErrorCode.INVALID_SETTINGS, failure.message ?: "Invalid backend settings.",
                    )
                }
            }
        }

    internal suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean {
        if (unified.current.frontend != expect) return false
        val unavailableHooks = unavailableHookEnvironments(expect.hooks, update.hooks)
        return unified.compareAndSetFrontend(expect, update) { current, proposed ->
            validateHookEnvironmentsUpdate(current.hooks, proposed.hooks) { id ->
                if (id in unavailableHooks) throw globalRejection(
                    BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "Notification hook environment '$id' does not exist or is revoked.",
                )
            }
        }
    }

    internal suspend fun reconnectMcpServer(name: String): Unit = mcpManager.reconnect(name)

    /**
     * Explicitly reloads settings and applies MCP configuration coordination.
     *
     * @throws IllegalStateException if settings changed while the reload candidate was read.
     * @throws Throwable if reading, validation, persistence or MCP coordination fails.
     */
    public suspend fun reloadSettings() {
        val expected = unified.current
        val candidate = unified.readCandidate()
        val accepted = mcpManager.commitConfigurationChange(expected.backend.mcpServers, candidate.backend.mcpServers) {
            if (unified.current != expected) return@commitConfigurationChange false
            val unavailableMcp = unavailableStdioEnvironments(expected.backend, candidate.backend)
            val unavailableBackendHooks = unavailableHookEnvironments(expected.backend.hooks, candidate.backend.hooks)
            val unavailableFrontendHooks = unavailableHookEnvironments(expected.frontend.hooks, candidate.frontend.hooks)
            unified.acceptReload(
                expected = expected,
                candidate = candidate,
                validate = { before, after ->
                    validateMcpConfigurationUpdate(before.mcpServers, after.mcpServers) { id ->
                        requireStdioEnvironmentAvailable(id, unavailableMcp)
                    }
                    validateHookEnvironmentsUpdate(before.hooks, after.hooks) { id ->
                        requireHookEnvironmentAvailable(id, unavailableBackendHooks)
                    }
                },
                validateFrontendUpdate = { before, after ->
                    validateHookEnvironmentsUpdate(before.hooks, after.hooks) { id ->
                        requireHookEnvironmentAvailable(id, unavailableFrontendHooks)
                    }
                },
            )
        }
        check(accepted) { "Settings changed during reload; retry the explicit reload." }
    }

    /**
     * Resolve durable inventory without holding the settings file mutex across database IO.
     * The store still validates against its actual expected value before persisting.
     */
    private suspend fun unavailableStdioEnvironments(before: BackendSettings, after: BackendSettings): Set<String> {
        val isAvailable = isStdioEnvironmentAvailable ?: return emptySet()
        if (before.mcpServers == after.mcpServers) return emptySet()
        val changedIds = after.mcpServers.mapNotNull { (name, configuration) ->
            val stdio = configuration as? McpServerConfiguration.Stdio ?: return@mapNotNull null
            val previous = before.mcpServers[name] as? McpServerConfiguration.Stdio
            stdio.environmentId.takeIf { it != previous?.environmentId }
        }.toSet()
        return changedIds.filterNot { isAvailable(it) }.toSet()
    }

    private suspend fun unavailableHookEnvironments(
        before: List<io.github.stream29.kodex.rpc.models.NotificationHook>,
        after: List<io.github.stream29.kodex.rpc.models.NotificationHook>,
    ): Set<String> {
        val isAvailable = isStdioEnvironmentAvailable ?: return emptySet()
        if (before == after) return emptySet()
        val previousByName = before.associateBy { it.name }
        val changedIds = after.mapNotNull { hook ->
            val previous = previousByName[hook.name]
            hook.environmentId.takeIf { it != previous?.environmentId }
        }.toSet()
        return changedIds.filterNot { isAvailable(it) }.toSet()
    }

    private fun validateHookEnvironmentsUpdate(
        before: List<io.github.stream29.kodex.rpc.models.NotificationHook>,
        after: List<io.github.stream29.kodex.rpc.models.NotificationHook>,
        requireAvailable: (String) -> Unit,
    ) {
        val previousByName = before.associateBy { it.name }
        for (hook in after) {
            val previous = previousByName[hook.name]
            if (hook.environmentId != previous?.environmentId) {
                requireAvailable(hook.environmentId)
            }
        }
    }

    private fun requireStdioEnvironmentAvailable(environmentId: String, unavailable: Set<String>) {
        require(environmentId !in unavailable) {
            "MCP stdio environment '$environmentId' does not exist or is revoked."
        }
    }

    private fun requireHookEnvironmentAvailable(environmentId: String, unavailable: Set<String>) {
        require(environmentId !in unavailable) {
            "Notification hook environment '$environmentId' does not exist or is revoked."
        }
    }
}

/** Token refresh and manager edits share the very same file update lock as CAS. */
internal class BackendMcpConfigurationStore(
    private val store: BackendSettingsStore,
) : McpConfigurationStore {
    // A retry after completing preparation must see its saved registration, even before
    // collectors have processed the settings publication.
    @OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)
    override val configurations: StateFlow<Map<String, McpServerConfiguration>> =
        object : StateFlow<Map<String, McpServerConfiguration>> {
            override val value get() = store.settings.value.mcpServers
            override val replayCache get() = listOf(value)
            override suspend fun collect(collector: FlowCollector<Map<String, McpServerConfiguration>>): Nothing {
                store.settings.map { it.mcpServers }.distinctUntilChanged().collect(collector)
                error("Backend settings flow cannot complete.")
            }
        }

    override suspend fun update(
        transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
    ): Map<String, McpServerConfiguration> {
        val next = store.update { current ->
            val updated = transform(current.mcpServers)
            current.copy(mcpServers = updated)
        }
        return next.mcpServers
    }
}

private fun <T, R> StateFlow<T>.project(owner: CoroutineScope, transform: (T) -> R): StateFlow<R> =
    map(transform).stateIn(owner, SharingStarted.Eagerly, transform(value))

private data class McpSnapshot(override val mcpServers: Map<String, McpServerConfiguration>) : McpSettings

private data class ContextSnapshot(
    override val agentsHome: Path,
    override val kodexHome: Path,
    override val codexHome: Path,
    private val settings: BackendSettings,
) : AgentContextSettings {
    override val shell get() = settings.shell
    override val sources get() = settings.contextSources
}

private fun mergeConfiguredMcpServers(
    configured: Map<String, McpServerConfiguration>,
    managerStates: List<McpManagedServerState>,
): List<McpManagedServerState> {
    if (configured.isEmpty()) return emptyList()
    val byName = managerStates.associateBy { it.serverName }
    return configured.entries
        .sortedBy { it.key }
        .map { (name, config) ->
            val existing = byName[name]
            if (existing != null && existing.enabled == config.enabled) {
                existing
            } else {
                when (config) {
                    is McpServerConfiguration.StreamableHttp -> McpManagedServerState(
                        serverName = name,
                        transport = McpTransportKind.StreamableHttp,
                        enabled = config.enabled,
                        authentication = existing?.authentication ?: McpAuthenticationState.NotConfigured,
                        connection = if (config.enabled) existing?.connection ?: McpClientState.Connecting else null,
                        toolCount = if (config.enabled) existing?.toolCount ?: 0 else 0,
                        headerNames = config.headers.keys.distinct().sorted(),
                        streamableHttpUrl = config.url,
                        description = config.description,
                    )
                    is McpServerConfiguration.Stdio -> McpManagedServerState(
                        serverName = name,
                        transport = McpTransportKind.Stdio,
                        enabled = config.enabled,
                        authentication = McpAuthenticationState.NotConfigured,
                        connection = if (config.enabled) existing?.connection ?: McpClientState.Connecting else null,
                        toolCount = if (config.enabled) existing?.toolCount ?: 0 else 0,
                        description = config.description,
                        stdioEnvironmentId = config.environmentId,
                        stdioCommand = config.command,
                    )
                }
            }
        }
}
