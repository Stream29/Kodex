package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

internal fun createBoundRuntimeConfigurationViewModel(
    target: RpcAgentViewModel,
    ownerScope: CoroutineScope,
    reportFailure: (Throwable) -> Unit,
): RuntimeConfigurationViewModel {
    fun buildInput(
        pendingWorkspace: AgentCwd?,
        settings: KodexAgentSettings,
        catalogs: List<ProviderCatalogEntry>,
        rawAcpClients: List<AcpClientConfig>?,
        environments: List<EnvironmentDescriptor>,
    ): RuntimeConfigurationInput {
        val onlineAcpClients = rawAcpClients.orEmpty().withWorkspaceOnlineStatus(environments)
        val effectiveEnvId = (pendingWorkspace ?: settings.cwd).environmentId
        val runner = if (pendingWorkspace != null) {
            RuntimeRunnerConfiguration.Unselected(pendingWorkspace.environmentId)
        } else {
            when (val current = settings.runner) {
                is AgentRunnerSettings.Responses -> when (val recorded = current.providerConfig) {
                    is Recorded.Current -> RuntimeRunnerConfiguration.Responses(config = recorded.value)
                    is Recorded.Legacy -> RuntimeRunnerConfiguration.LegacyResponses(legacy = recorded.value)
                }
                is AgentRunnerSettings.Gemini -> RuntimeRunnerConfiguration.Gemini(config = current.providerConfig.value)
                is AgentRunnerSettings.Acp -> {
                    val config = current.providerConfig.value
                    val client = onlineAcpClients.firstOrNull { it.id == config.clientConfigId }
                    val acpUnavailable = if (rawAcpClients != null && rawAcpClients.none { it.id == config.clientConfigId }) {
                        ExecutionUnavailableReason.AcpClientUnavailable(config.clientConfigId)
                    } else null
                    RuntimeRunnerConfiguration.Acp(
                        config = config,
                        clientName = client?.name,
                        lastKnownConfigOptions = current.lastKnownConfigOptions,
                        frozenDefaultModel = current.frozenDefaultModel,
                        unavailableReason = acpUnavailable,
                        online = client?.online ?: (rawAcpClients == null),
                    )
                }
            }
        }
        return RuntimeConfigurationInput(
            runner = runner,
            providerCatalog = catalogs,
            effectiveEnvironmentId = effectiveEnvId,
            acpClients = onlineAcpClients,
        )
    }

    val initialInput = buildInput(
        pendingWorkspace = target.pendingWorkspace.value,
        settings = target.settings.value,
        catalogs = target.providerCatalog.value,
        rawAcpClients = target.acpClients.value,
        environments = target.environments.value,
    )
    val inputFlow = combine(
        target.pendingWorkspace,
        target.settings,
        target.providerCatalog,
        target.acpClients,
        target.environments,
        ::buildInput,
    ).stateIn(ownerScope, SharingStarted.Eagerly, initialInput)

    return createRuntimeConfigurationViewModel(
        object : RuntimeConfigurationDependencies {
            override val input = inputFlow
            override val liveAcpConfigOptions = target.acpConfigOptions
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
