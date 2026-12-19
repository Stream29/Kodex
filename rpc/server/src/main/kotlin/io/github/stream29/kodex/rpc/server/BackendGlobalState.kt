package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.globalRejection

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.BackendSettingsStore
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.projectMcpServers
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Backend resources for the settings/models/MCP slice of global services.
 * The OpenAI client is borrowed from the backend authentication owner.
 * No frontend owns or closes these resources.
 */
internal suspend fun <R> withBackendGlobalState(
    unified: UnifiedSettingsStore,
    modelCatalog: OpenAiModelCatalogStore,
    tokenRefresher: McpOAuthTokenRefresher,
    loginPreparer: McpOAuthLoginPreparer,
    mcpRuntime: BackendMcpRuntime? = null,
    block: suspend CoroutineScope.(BackendGlobalState) -> R,
): R = withBackendGlobalState(
    unified = unified,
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
        owner.launch { unified.observeRevisions() }
        val configurations = BackendMcpConfigurationStore(store)
        val mcpSettings = store.settings.project(owner) { McpSnapshot(it.mcpServers) }
        val context = store.settings.project(owner) { ContextSnapshot(it.contextSources) }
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
        projectMcpServers(
            configs = settings.value.mcpServers,
            clients = mcpService.clients.value,
            authStates = mcpManager.currentAuthenticationStates(),
        )

    internal val projectedMcpServersFlow: Flow<List<McpManagedServerState>> =
        combine(settings, mcpServers) { currentSettings, _ ->
            projectMcpServers(
                configs = currentSettings.mcpServers,
                clients = mcpService.clients.value,
                authStates = mcpManager.currentAuthenticationStates(),
            )
        }.distinctUntilChanged()

    internal suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState {
        repeat(3) {
            val snapshot = unified.current
            val current = snapshot.backend
            val existing = current.mcpServers[serverName]
                ?: throw globalRejection(
                    BusinessErrorCode.MCP_SERVER_NOT_FOUND, "MCP server '$serverName' is not configured.",
                )
            // Only the enabled flag is rebased; environment bindings never change on this path.
            val updated = if (existing.enabled == enabled) current else {
                val updatedConfig = when (existing) {
                    is McpServerConfiguration.StreamableHttp -> existing.copy(enabled = enabled)
                    is McpServerConfiguration.Stdio -> existing.copy(enabled = enabled)
                }
                current.copy(mcpServers = current.mcpServers + (serverName to updatedConfig))
            }
            if (!compareAndSetSettings(snapshot, updated, stdioRejection = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)) {
                return@repeat
            }
            return projectedMcpServers().firstOrNull { it.serverName == serverName }
                ?: throw globalRejection(
                    BusinessErrorCode.MCP_SERVER_NOT_FOUND, "MCP server '$serverName' is not configured.",
                    BusinessEffect.Unknown,
                )
        }
        throw globalRejection(BusinessErrorCode.INVALID_SETTINGS, "Settings changed concurrently; retry the update.")
    }

    internal suspend fun compareAndSetSettings(
        expect: BackendSettings,
        update: BackendSettings,
        stdioRejection: BusinessErrorCode = BusinessErrorCode.INVALID_SETTINGS,
    ): Boolean {
        val snapshot = unified.current
        if (snapshot.backend != expect) return false
        return compareAndSetSettings(snapshot, update, stdioRejection)
    }

    internal suspend fun compareAndSetSettings(
        snapshot: UnifiedSettings,
        update: BackendSettings,
        stdioRejection: BusinessErrorCode = BusinessErrorCode.INVALID_SETTINGS,
    ): Boolean =
        mcpManager.commitConfigurationChange(snapshot.backend.mcpServers, update.mcpServers) {
            if (unified.current != snapshot) return@commitConfigurationChange false
            val expect = snapshot.backend
            val unavailableMcp = unavailableStdioEnvironments(expect, update)
            val unavailableHooks = unavailableHookEnvironments(expect.hooks, update.hooks)
            unified.compareAndSetBackend(snapshot, update) { current, proposed ->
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
        val snapshot = unified.current
        if (snapshot.frontend != expect) return false
        val unavailableHooks = unavailableHookEnvironments(expect.hooks, update.hooks)
        return unified.compareAndSetFrontend(snapshot, update) { current, proposed ->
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
     * Resolve durable inventory without holding the settings mutex across database IO.
     * The store rechecks the original snapshot under its lock before persisting.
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

}

/** Token refresh and manager edits share the same revision as settings CAS. */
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

private data class ContextSnapshot(override val sources: AgentContextSourceSettings) : AgentContextSettings
