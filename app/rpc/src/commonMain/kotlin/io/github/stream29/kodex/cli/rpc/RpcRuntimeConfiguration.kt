package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

internal fun createBoundRuntimeConfigurationViewModel(
    target: RpcAgentViewModel,
    ownerScope: CoroutineScope,
    reportFailure: (Throwable) -> Unit,
): RuntimeConfigurationViewModel {
    fun project(pendingEnvironmentId: String? = target.pendingWorkspace.value?.environmentId): RuntimeRunnerConfiguration {
        if (pendingEnvironmentId != null) return RuntimeRunnerConfiguration.Unselected(pendingEnvironmentId)
        val settings = target.settings.value
        return when (val provider = settings.runner.providerConfig) {
            is AgentProviderConfig.Responses -> RuntimeRunnerConfiguration.Responses(
                provider.providerId, provider.model, provider.reasoningEffort, provider.serviceTier,
                target.executionUnavailable.value as? ExecutionUnavailableReason.ProviderUnavailable,
            )
            is AgentProviderConfig.Gemini -> RuntimeRunnerConfiguration.Gemini(
                provider.providerId, provider.model, provider.reasoningEffort,
                target.executionUnavailable.value as? ExecutionUnavailableReason.ProviderUnavailable,
            )
            is AgentProviderConfig.Acp -> {
                val acpRunner = settings.runner as AgentRunnerSettings.Acp
                val client = target.onlineAcpClients.value.firstOrNull { it.id == provider.clientConfigId }
                RuntimeRunnerConfiguration.Acp(
                    clientConfigId = provider.clientConfigId,
                    clientName = client?.name,
                    configOverrides = provider.configOverrides,
                    lastKnownConfigOptions = acpRunner.lastKnownConfigOptions,
                    frozenDefaultModel = acpRunner.frozenDefaultModel,
                    unavailableReason = target.executionUnavailable.value as? ExecutionUnavailableReason.AcpClientUnavailable,
                    online = client?.online ?: (target.acpClients.value == null),
                )
            }
        }
    }
    val runnerFlow = combine(
        target.pendingWorkspace, target.settings, target.executionUnavailable, target.onlineAcpClients,
    ) { pending, _, _, _ -> project(pending?.environmentId) }
        .stateIn(ownerScope, SharingStarted.Eagerly, project())
    val workspace = combine(target.pendingWorkspace, target.settings) { pending, settings ->
        (pending ?: settings.cwd).environmentId
    }.stateIn(ownerScope, SharingStarted.Eagerly,
        (target.pendingWorkspace.value ?: target.settings.value.cwd).environmentId)

    return createRuntimeConfigurationViewModel(
        object : RuntimeConfigurationDependencies {
            override val runner = runnerFlow
            override val liveAcpConfigOptions = target.acpConfigOptions
            override val providerCatalog = target.providerCatalog
            override val effectiveEnvironmentId = workspace
            override val acpClients = target.onlineAcpClients
            override val canApplyAndResume: Boolean get() = true

            override suspend fun updateModelConfiguration(
                providerId: String?,
                model: OpenAiModelId,
                effort: ReasoningEffort,
                tier: ServiceTier,
                resume: Boolean,
            ): RuntimeConfigurationResult =
                target.tryUpdateRuntimeModelConfiguration(providerId, model, effort, tier, resume)

            override suspend fun selectAcpConfiguration(
                clientConfigId: String,
                configOverrides: Map<String, String>,
                resume: Boolean,
            ): RuntimeConfigurationResult =
                target.selectAcpConfiguration(clientConfigId, configOverrides, resume)

            override suspend fun selectGeminiConfiguration(
                providerId: String,
                model: OpenAiModelId,
                reasoningEffort: ReasoningEffort?,
                resume: Boolean,
            ): RuntimeConfigurationResult =
                target.selectGeminiConfiguration(providerId, model, reasoningEffort, resume)

            override suspend fun applyAcpConfigOption(
                configId: String,
                value: String,
                resume: Boolean,
            ): RuntimeConfigurationResult =
                target.applyAcpConfigOption(configId, value, resume)
        },
        ownerScope,
        reportFailure,
    )
}
