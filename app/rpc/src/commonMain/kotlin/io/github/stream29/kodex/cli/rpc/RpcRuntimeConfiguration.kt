package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationDependencies
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.createRuntimeConfigurationViewModel
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

private val emptyAcpClients: StateFlow<List<AcpClientConfig>?> = MutableStateFlow<List<AcpClientConfig>?>(null).asStateFlow()

internal fun createBoundRuntimeConfigurationViewModel(
    target: AgentSettingsViewModel,
    ownerScope: CoroutineScope,
    acpClients: StateFlow<List<AcpClientConfig>?> = emptyAcpClients,
): RuntimeConfigurationViewModel {
    val runnerFlow: StateFlow<RuntimeRunnerConfiguration> = if (target is AgentViewModel) {
        combine(
            target.settings,
            target.acpConfigOptions,
            target.executionUnavailable,
            acpClients,
        ) { settings, liveOptions, unavailable, clients ->
            projectRunner(settings.runner.providerConfig.toSelection(), settings.requestUserInputMode, liveOptions, unavailable, clients)
        }.stateIn(
            ownerScope,
            SharingStarted.Eagerly,
            projectRunner(
                target.settings.value.runner.providerConfig.toSelection(),
                target.settings.value.requestUserInputMode,
                target.acpConfigOptions.value,
                target.executionUnavailable.value,
                acpClients.value,
            ),
        )
    } else {
        target.settings.projectState { settings ->
            projectRunner(settings.runner.providerConfig.toSelection(), settings.requestUserInputMode)
        }
    }

    return createConfiguration(target, runnerFlow, ownerScope)
}

internal fun createDraftRuntimeConfigurationViewModel(
    target: NewSessionViewModel,
    ownerScope: CoroutineScope,
): RuntimeConfigurationViewModel = createConfiguration(target, target.settings.projectState {
    projectRunner(it.providerConfig, it.requestUserInputMode)
}, ownerScope)

private fun createConfiguration(
    target: ExecutionSettingsEditor,
    runnerFlow: StateFlow<RuntimeRunnerConfiguration>,
    ownerScope: CoroutineScope,
): RuntimeConfigurationViewModel =
    createRuntimeConfigurationViewModel(
        object : RuntimeConfigurationDependencies {
            override val runner: StateFlow<RuntimeRunnerConfiguration> = runnerFlow
            override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = target.providerCatalog
            override val executionConfigurationQueued: StateFlow<Boolean> =
                (target as? RpcAgentViewModel)?.binding?.controls?.projectState { snapshot ->
                    snapshot.commands.any { it is TurnControl.ReconfigureExecution }
                } ?: MutableStateFlow(false)

            override suspend fun updateModelConfiguration(
                providerId: String?,
                model: OpenAiModelId,
                effort: ReasoningEffort,
                tier: ServiceTier,
            ): RuntimeConfigurationResult = if (target is RpcAgentViewModel) {
                target.tryUpdateRuntimeModelConfiguration(providerId, model, effort, tier)
            } else {
                target.updateModelConfiguration(providerId, model, effort, tier)
                RuntimeConfigurationResult.Applied
            }

            override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) =
                target.updateRequestUserInputMode(mode)

            override suspend fun updateAcpConfigOption(configId: String, value: String) {
                if (target is AgentViewModel) {
                    target.setAcpConfigOption(configId, value)
                } else {
                    throw UnsupportedOperationException("ACP config options are not supported on this settings target.")
                }
            }
        },
        ownerScope,
    )

private fun projectRunner(
    runner: AgentProviderSelection,
    requestUserInputMode: RequestUserInputMode,
    liveAcpOptions: List<AcpConfigOption> = emptyList(),
    unavailable: ExecutionUnavailableReason? = null,
    acpClients: List<AcpClientConfig>? = null,
): RuntimeRunnerConfiguration = when (runner) {
    is AgentProviderSelection.Responses -> RuntimeRunnerConfiguration.Responses(
        providerId = runner.providerId,
        model = runner.model,
        reasoning = runner.reasoningEffort,
        tier = runner.serviceTier,
        requestUserInputMode = requestUserInputMode,
        unavailableReason = unavailable as? ExecutionUnavailableReason.ProviderUnavailable,
    )
    is AgentProviderConfig.Acp -> {
        val client = acpClients?.firstOrNull { it.id == runner.clientConfigId }
        RuntimeRunnerConfiguration.Acp(
            clientConfigId = runner.clientConfigId,
            clientName = client?.name,
            configOverrides = runner.configOverrides,
            configOptions = liveAcpOptions.ifEmpty { client?.cachedConfigOptions.orEmpty() },
            unavailableReason = unavailable as? ExecutionUnavailableReason.AcpClientUnavailable,
        )
    }
}

private fun AgentProviderConfig.toSelection(): AgentProviderSelection = when (this) {
    is AgentProviderConfig.Responses -> toSelection()
    is AgentProviderConfig.Acp -> this
}
