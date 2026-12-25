package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.UnifiedSettings
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.invalidatedMcpOAuthServerNames
import io.github.stream29.kodex.mcp.contract.validateMcpConfigurationUpdate
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal class CloudSettingsEdits(
    private val unified: PostgresUnifiedSettingsStore,
    private val mcpManager: McpBackendManager,
    private val isAvailable: suspend (String) -> Boolean,
) {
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
            return mcpManager.servers.value.firstOrNull { it.serverName == serverName }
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
        hookRejection: BusinessErrorCode = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
    ): Boolean {
        val snapshot = unified.current
        if (snapshot.backend != expect) return false
        val validated = providers.validateSettingsChangeWithRevalidation(expect, update) { acp.getClientConfig(it)?.environmentId }
        return compareAndSetSettings(
            snapshot,
            validated.settings,
            hookRejection = hookRejection,
            extraValidate = validated.revalidateAtCas,
        )
    }

    private suspend fun compareAndSetSettings(
        snapshot: UnifiedSettings,
        update: BackendSettings,
        stdioRejection: BusinessErrorCode = BusinessErrorCode.INVALID_SETTINGS,
        hookRejection: BusinessErrorCode = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
        extraValidate: () -> Unit = {},
    ): Boolean =
        mcpManager.commitConfigurationChange(snapshot.backend.mcpServers, update.mcpServers) {
            if (unified.current != snapshot) return@commitConfigurationChange false
            val expect = snapshot.backend
            val unavailableMcp = unavailableStdioEnvironments(expect, update)
            val unavailableHooks = unavailableHookEnvironments(expect.hooks, update.hooks)
            val unavailableFrontendErrorHooks = unavailableHookEnvironments(
                expect.frontendErrorHooks,
                update.frontendErrorHooks,
            )
            val invalidatedMcpTargets = invalidatedMcpOAuthServerNames(expect.mcpServers, update.mcpServers)
                .mapTo(linkedSetOf()) { OAuthTarget.Mcp(it) }
            unified.compareAndSetBackend(snapshot, update, invalidateOAuthTargets = invalidatedMcpTargets) { current, proposed ->
                try {
                    validateMcpConfigurationUpdate(current.mcpServers, proposed.mcpServers) { id ->
                        if (id in unavailableMcp) throw globalRejection(
                            stdioRejection, "MCP stdio environment '$id' does not exist or is revoked.",
                        )
                    }
                    validateHookEnvironmentsUpdate(current.hooks, proposed.hooks, unavailableHooks, hookRejection)
                    validateHookEnvironmentsUpdate(
                        current.frontendErrorHooks,
                        proposed.frontendErrorHooks,
                        unavailableFrontendErrorHooks,
                        hookRejection,
                    )
                    extraValidate()
                } catch (failure: IllegalArgumentException) {
                    if (failure.cause is GlobalOperationRejected) throw failure
                    // This block is only the pure validator, not a store write or MCP reconnect.
                    throw globalRejection(
                        BusinessErrorCode.INVALID_SETTINGS, failure.message ?: "Invalid backend settings.",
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
        before: List<NotificationHook>,
        after: List<NotificationHook>,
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
        before: List<NotificationHook>,
        after: List<NotificationHook>,
        unavailable: Set<String>,
        rejection: BusinessErrorCode,
    ) {
        val previousByName = before.associateBy { it.name }
        for (hook in after) {
            val previous = previousByName[hook.name]
            if (hook.environmentId != previous?.environmentId && hook.environmentId in unavailable) throw globalRejection(
                rejection,
                "Notification hook environment '${hook.environmentId}' does not exist or is revoked.",
            )
        }
    }

}

/** Token refresh and manager edits share the same revision as settings CAS. */
internal class BackendMcpConfigurationStore(
    private val store: PostgresUnifiedSettingsStore,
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
    ): Map<String, McpServerConfiguration> =
        store.update { current, _ -> current.copy(mcpServers = transform(current.mcpServers)) }.mcpServers
}
