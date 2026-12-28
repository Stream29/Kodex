package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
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
        return when (val runner = settings.runner) {
            is AgentRunnerSettings.Responses -> when (val recorded = runner.providerConfig) {
                is Recorded.Current -> RuntimeRunnerConfiguration.Responses(
                    config = recorded.value,
                    unavailableReason = target.executionUnavailable.value as? ExecutionUnavailableReason.ProviderUnavailable,
                )
                is Recorded.Legacy -> RuntimeRunnerConfiguration.LegacyResponses(
                    legacy = recorded.value,
                    unavailableReason = (target.executionUnavailable.value as? ExecutionUnavailableReason.ProviderUnavailable)
                        ?: ExecutionUnavailableReason.ProviderUnavailable(recorded.value.providerId),
                )
            }
            is AgentRunnerSettings.Gemini -> RuntimeRunnerConfiguration.Gemini(
                config = runner.providerConfig.value,
                unavailableReason = target.executionUnavailable.value as? ExecutionUnavailableReason.ProviderUnavailable,
            )
            is AgentRunnerSettings.Acp -> {
                val config = runner.providerConfig.value
                val client = target.onlineAcpClients.value.firstOrNull { it.id == config.clientConfigId }
                RuntimeRunnerConfiguration.Acp(
                    config = config,
                    clientName = client?.name,
                    lastKnownConfigOptions = runner.lastKnownConfigOptions,
                    frozenDefaultModel = runner.frozenDefaultModel,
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

            override suspend fun select(
                config: LlmConfig,
                resume: Boolean,
            ): RuntimeConfigurationResult =
                target.selectExecution(config, resume)
        },
        ownerScope,
        reportFailure,
    )
}
