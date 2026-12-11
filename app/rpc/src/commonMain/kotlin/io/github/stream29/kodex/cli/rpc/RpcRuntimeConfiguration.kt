package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

internal fun createBoundRuntimeConfigurationViewModel(
    target: RpcAgentViewModel,
    ownerScope: CoroutineScope,
): RuntimeConfigurationViewModel {
    fun project(pendingEnvironmentId: String? = target.pendingWorkspace.value?.environmentId): RuntimeRunnerConfiguration {
        if (pendingEnvironmentId != null) return RuntimeRunnerConfiguration.Unselected(pendingEnvironmentId)
        val settings = target.settings.value
        return when (val provider = settings.runner.providerConfig) {
            is AgentProviderConfig.Responses -> RuntimeRunnerConfiguration.Responses(
                provider.providerId, provider.model, provider.reasoningEffort, provider.serviceTier, settings.requestUserInputMode,
                target.executionUnavailable.value as? ExecutionUnavailableReason.ProviderUnavailable,
            )
            is AgentProviderConfig.Acp -> {
                val client = target.onlineAcpClients.value.firstOrNull { it.id == provider.clientConfigId }
                RuntimeRunnerConfiguration.Acp(
                    clientConfigId = provider.clientConfigId,
                    clientName = client?.name,
                    configOverrides = provider.configOverrides,
                    configOptions = target.acpConfigOptions.value,
                    lastKnownConfigOptions = (settings.runner as AgentRunnerSettings.Acp).lastKnownConfigOptions,
                    unavailableReason = target.executionUnavailable.value as? ExecutionUnavailableReason.AcpClientUnavailable,
                    online = client?.online == true,
                )
            }
        }
    }
    val runnerFlow = combine(
        target.pendingWorkspace, target.settings, target.acpConfigOptions, target.executionUnavailable, target.onlineAcpClients,
    ) { pending, _, _, _, _ -> project(pending?.environmentId) }
        .stateIn(ownerScope, SharingStarted.Eagerly, project())
    val workspace = combine(target.pendingWorkspace, target.workspace, target.settings) { pending, workspace, settings ->
        (pending ?: workspace ?: settings.cwd).environmentId
    }.stateIn(ownerScope, SharingStarted.Eagerly,
        (target.pendingWorkspace.value ?: target.workspace.value ?: target.settings.value.cwd).environmentId)

    return createRuntimeConfigurationViewModel(
        object : RuntimeConfigurationDependencies {
            override val runner = runnerFlow
            override val providerCatalog = target.providerCatalog
            override val effectiveEnvironmentId = workspace
            override val acpClients = target.onlineAcpClients
            override val controlsSnapshot = combine(target.coreSync, target.binding.controls) { sync, controls ->
                controls.takeIf { sync == AgentCoreSyncState.Ready }
            }.stateIn(ownerScope, SharingStarted.Eagerly, target.binding.controls.value)
            override val turnErrors = target.binding.turnErrors

            override suspend fun updateModelConfiguration(
                providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier,
            ): RuntimeConfigurationResult = target.tryUpdateRuntimeModelConfiguration(providerId, model, effort, tier)

            override suspend fun selectAcpConfiguration(
                clientConfigId: String, configOverrides: Map<String, String>,
            ): RuntimeConfigurationResult = target.selectAcpConfiguration(clientConfigId, configOverrides)

            override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit =
                target.updateRequestUserInputMode(mode)

            override suspend fun updateAcpConfigOption(configId: String, value: String) =
                target.setAcpConfigOption(configId, value)

            override suspend fun applyAcpConfigOption(configId: String, value: String): RuntimeConfigurationResult =
                target.applyAcpConfigOption(configId, value)
        },
        ownerScope,
    )
}
