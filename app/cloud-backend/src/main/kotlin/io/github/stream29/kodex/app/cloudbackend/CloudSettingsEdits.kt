package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.cli.settings.BackendSettingsStore
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.projectMcpServers
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.RemoteMcpService
import io.github.stream29.kodex.mcp.impl.validateMcpConfigurationUpdate
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal class CloudSettingsEdits(
    private val unified: UnifiedSettingsStore,
    private val mcpManager: McpManagerImpl,
    private val mcpService: RemoteMcpService,
    private val isAvailable: suspend (String) -> Boolean,
) {
    private val settings get() = unified.backendStore.settings
    /** Synchronously projects configured-not-yet-ready servers in the same generation. */
    fun projectedMcpServers(): List<McpManagedServerState> =
        projectMcpServers(
            configs = settings.value.mcpServers,
            clients = mcpService.clients.value,
            authStates = mcpManager.currentAuthenticationStates(),
        )

    val projectedMcpServersFlow: Flow<List<McpManagedServerState>> =
        combine(settings, mcpManager.servers) { currentSettings, _ ->
            projectMcpServers(
                configs = currentSettings.mcpServers,
                clients = mcpService.clients.value,
                authStates = mcpManager.currentAuthenticationStates(),
            )
        }.distinctUntilChanged()

    suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState {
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

    suspend fun updateBackend(
        expect: BackendSettings,
        update: BackendSettings,
        providers: ProviderManager,
        acp: AcpClientConfigService,
    ): Boolean {
        val snapshot = unified.current
        if (snapshot.backend != expect) return false
        val normalized = providers.validateSettingsChange(expect, update) { acp.getClientConfig(it)?.environmentId }
        return compareAndSetSettings(snapshot, normalized)
    }

    private suspend fun compareAndSetSettings(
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

    suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean {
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

    /**
     * Resolve durable inventory without holding the settings mutex across database IO.
     * The store rechecks the original snapshot under its lock before persisting.
     */
    private suspend fun unavailableStdioEnvironments(before: BackendSettings, after: BackendSettings): Set<String> {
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
