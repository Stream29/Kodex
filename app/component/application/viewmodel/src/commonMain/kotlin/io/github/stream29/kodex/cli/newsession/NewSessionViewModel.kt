@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

public actual class DefaultNewSessionViewModelFactory actual constructor(
    private val createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
    private val models: StateFlow<List<ModelInfo>>,
    private val sessions: AgentTabRegistry,
    private val scope: CoroutineScope,
    private val acpClients: NewSessionAcpClientsPort?,
) : NewSessionViewModelFactory {
    actual override fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel =
        DefaultNewSessionViewModel(arguments, createDraft, models, sessions, scope, acpClients)
}

private class DefaultNewSessionViewModel(
    arguments: NewSessionViewModelArguments,
    createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
    override val models: StateFlow<List<ModelInfo>>,
    private val sessions: AgentTabRegistry,
    scope: CoroutineScope,
    private val acpPort: NewSessionAcpClientsPort?,
) : NewSessionViewModel {
    private val owner = Job(requireNotNull(scope.coroutineContext[Job]) {
        "New Session requires an explicit frontend owner."
    })
    private val local = CoroutineScope(scope.coroutineContext + owner)
    private val draft = createDraft(arguments, local)
    override val settings = draft.settings
    override val providerCatalog = draft.providerCatalog
    override val environmentId = draft.environmentId
    override val environments = draft.environments
    override val composer = draft.composer
    override val localOverrides = draft.localOverrides
    override val daemonRegistrationCommand = daemonRegistrationCommand(arguments.backendUrl)

    private val clients = MutableStateFlow<List<AcpClientConfig>?>(null)
    private val refresh = MutableStateFlow(0L)

    private data class ProbeTarget(val cwd: AgentCwd, val clientId: String)
    private data class Probe(val target: ProbeTarget, val result: Result<AcpClientConfig>? = null)
    private val probe = MutableStateFlow<Probe?>(null)

    private val onlineClients = combine(clients, environments, ::withEnvironmentStatus)
        .stateIn(local, SharingStarted.Eagerly, withEnvironmentStatus(clients.value, environments.value))
    private val menuClients = combine(onlineClients, settings, probe) { configs, settings, probe ->
        val result = probe?.takeIf { it.target == probeTarget(settings) }?.result?.getOrNull()
        if (result == null) configs else configs?.map { client ->
            if (client.id == result.id &&
                client.environmentId == result.environmentId &&
                client.command == result.command &&
                client.args == result.args
            ) {
                client.copy(cachedConfigOptions = result.cachedConfigOptions, defaults = result.defaults)
            } else client
        }
    }.stateIn(local, SharingStarted.Eagerly, onlineClients.value)

    override val submissionBlock = combine(settings, onlineClients, environments, providerCatalog, ::submissionBlock)
        .stateIn(local, SharingStarted.Eagerly, submissionBlock(settings.value, onlineClients.value, environments.value, providerCatalog.value))

    private val runner = combine(settings, menuClients, probe, providerCatalog, ::projectRunner)
        .stateIn(local, SharingStarted.Eagerly, projectRunner(settings.value, menuClients.value, null, providerCatalog.value))

    override val runtimeConfiguration = createRuntimeConfigurationViewModel(
        object : RuntimeConfigurationDependencies {
            override val runner = this@DefaultNewSessionViewModel.runner
            override val providerCatalog = this@DefaultNewSessionViewModel.providerCatalog
            override val effectiveEnvironmentId = environmentId
            override val acpClients = menuClients.map { it.orEmpty() }
                .stateIn(local, SharingStarted.Eagerly, menuClients.value.orEmpty())

            override suspend fun updateModelConfiguration(
                providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier,
            ): RuntimeConfigurationResult {
                this@DefaultNewSessionViewModel.updateModelConfiguration(providerId, model, effort, tier)
                return RuntimeConfigurationResult.Applied
            }

            override suspend fun selectAcpConfiguration(
                clientConfigId: String, configOverrides: Map<String, String>,
            ): RuntimeConfigurationResult {
                val cwd = settings.value.cwd
                val config = AgentProviderConfig.Acp(clientConfigId, configOverrides)
                check(cwd != null && canUseAcp(cwd, config)) { "Select an online ACP provider for this workspace." }
                draft.selectProvider(cwd, config)
                return RuntimeConfigurationResult.Applied
            }

            override suspend fun selectGeminiConfiguration(providerId: String, model: OpenAiModelId): RuntimeConfigurationResult {
                val cwd = checkNotNull(settings.value.cwd) { "Select a workspace first." }
                val config = checkNotNull(providerCatalog.value.llmProviderFor(providerId)?.chooseGemini(model)) {
                    "This Gemini provider or model is unavailable."
                }
                draft.selectProvider(cwd, config)
                return RuntimeConfigurationResult.Applied
            }

            override suspend fun updateAcpConfigOption(configId: String, value: String) {
                val provider = settings.value.providerConfig as? AgentProviderConfig.Acp
                    ?: error("Select an ACP provider first.")
                selectAcpConfiguration(provider.clientConfigId, provider.configOverrides + (configId to value))
            }

            override fun retryAcpProbe() {
                val target = probeTarget(settings.value)
                if (target != null && probe.value?.takeIf { it.target == target }?.result?.isFailure == true) {
                    refreshAcpClients()
                }
            }
        },
        local,
        reportFailure = { failure ->
            if (acpPort != null) acpPort.reportFailure(failure) else throw failure
        },
    )

    init {
        owner.invokeOnCompletion { close() }
        if (acpPort != null) {
            local.launch {
                refresh.collectLatest {
                    try {
                        val current = acpPort.listClientConfigs()
                        ensureActive()
                        clients.value = current
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // A failed refresh must not leave stale clients eligible to send.
                        ensureActive()
                        clients.value = emptyList()
                        acpPort.reportFailure(IllegalStateException("Could not load ACP clients: $failure", failure))
                    }
                }
            }
            local.launch {
                combine(settings, onlineClients, refresh) { settings, configs, revision ->
                    val target = probeTarget(settings)
                    target?.takeIf { configTarget ->
                        configs.orEmpty().any {
                            it.id == configTarget.clientId && it.environmentId == configTarget.cwd.environmentId && it.online &&
                                (it.cachedConfigOptions.isEmpty() ||
                                    probe.value?.takeIf { probe -> probe.target == configTarget }?.result?.isFailure == true)
                        }
                    }?.let { it to revision }
                }.distinctUntilChanged().collectLatest { request ->
                    if (request == null) {
                        probe.value = null
                    } else {
                        val (target) = request
                        probe.value = Probe(target)
                        val result = try {
                            Result.success(acpPort.probeClientConfigOptions(target.clientId, target.cwd.path))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        }
                        ensureActive()
                        if (target == probeTarget(settings.value)) probe.value = Probe(target, result)
                    }
                }
            }
        }
    }

    private fun canUseAcp(cwd: AgentCwd, config: AgentProviderConfig.Acp): Boolean =
        environments.value.isOnline(cwd.environmentId) && clients.value.orEmpty().any {
            it.id == config.clientConfigId && it.environmentId == cwd.environmentId && it.online
        }

    override fun refreshAcpClients() = refresh.update { it + 1 }

    private suspend fun editResponses(
        model: OpenAiModelId? = null,
        effort: ReasoningEffort? = null,
        tier: ServiceTier? = null,
    ) = draft.editResponses({ it }) { current ->
        val entry = providerCatalog.value.responsesProviderFor(current.providerId)
        val selected = requireNotNull(entry?.chooseResponses(
            current.copy(providerId = entry.provider.id), model ?: current.model, effort, tier,
        )) { "Choose a supported model, reasoning effort and service tier." }
        selected.copy(providerId = current.providerId)
    }

    override suspend fun updateModel(model: OpenAiModelId): Unit = editResponses(model = model)
    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit =
        draft.updateWorkingDirectory(workingDirectory)
    override suspend fun updateEnvironmentAndDirectory(environmentId: String, workingDirectory: String): Unit =
        draft.updateEnvironmentAndDirectory(environmentId, workingDirectory)
    override suspend fun selectEnvironment(environmentId: String): Unit = draft.selectEnvironment(environmentId)
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        editResponses(effort = reasoningEffort)
    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        editResponses(tier = serviceTier)
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier): Unit =
        editResponses(model, reasoningEffort, serviceTier)

    override suspend fun updateModelConfiguration(
        providerId: String?, model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier,
    ) {
        if (providerId == null) {
            updateModelConfiguration(model, reasoningEffort, serviceTier)
        } else {
            val entry = providerCatalog.value.responsesProviderFor(providerId)
            val selected = requireNotNull(entry?.chooseResponses(model = model, reasoningEffort = reasoningEffort, serviceTier = serviceTier)) {
                "The selected model, reasoning effort or service tier is no longer available."
            }
            draft.selectProvider(settings.value.cwd, selected.bind(providerId))
        }
    }

    override suspend fun submit(expectedRevision: Long): AgentTabViewModel? =
        submit(expectedRevision) { id -> sessions.acquire(id, activate = true) }

    override fun detachFirstSubmit(rootAgentId: AgentId) = draft.detachFirstSubmit(rootAgentId)

    override fun restoreLocalOverrides(overrides: NewSessionLocalOverrides, onlyIfUntouched: Boolean) =
        draft.restoreLocalOverrides(overrides, onlyIfUntouched)

    override suspend fun submit(
        expectedRevision: Long,
        open: suspend (AgentId) -> AgentTabViewModel,
    ): AgentTabViewModel? {
        owner.ensureActive()
        return draft.submit(expectedRevision, ::canUseAcp, open)
    }

    override fun close() { runtimeConfiguration.close(); draft.close(); owner.cancel() }

    private fun probeTarget(settings: NewSessionDraftSettings): ProbeTarget? {
        val provider = settings.providerConfig as? AgentProviderConfig.Acp ?: return null
        return settings.cwd?.let { ProbeTarget(it, provider.clientConfigId) }
    }

    private fun projectRunner(
        settings: NewSessionDraftSettings, configs: List<AcpClientConfig>?, probe: Probe?,
        catalog: List<ProviderCatalogEntry>,
    ): RuntimeRunnerConfiguration = when (val provider = settings.providerConfig) {
        null -> RuntimeRunnerConfiguration.Unselected(settings.cwd?.environmentId.orEmpty())
        is AgentProviderSelection.Responses -> RuntimeRunnerConfiguration.Responses(
            provider.providerId, provider.model, provider.reasoningEffort, provider.serviceTier,
            unavailableReason = provider.providerId?.takeIf { catalog.responsesProviderFor(it) == null }
                ?.let { ExecutionUnavailableReason.ProviderUnavailable(it) },
        )
        is AgentProviderConfig.Gemini -> RuntimeRunnerConfiguration.Gemini(
            provider.providerId, provider.model,
            unavailableReason = if (catalog.llmProviderFor(provider.providerId)?.chooseGemini(provider.model) == null)
                ExecutionUnavailableReason.ProviderUnavailable(provider.providerId) else null,
        )
        is AgentProviderConfig.Acp -> {
            val client = configs?.firstOrNull { it.id == provider.clientConfigId && it.environmentId == settings.cwd?.environmentId }
            val currentProbe = probe?.takeIf { it.target == probeTarget(settings) }
            RuntimeRunnerConfiguration.Acp(
                clientConfigId = provider.clientConfigId,
                clientName = client?.name,
                configOverrides = provider.configOverrides,
                configOptions = client?.let { config ->
                    config.cachedConfigOptions.map { option ->
                        config.defaults[option.id]?.let { option.copy(currentValue = it) } ?: option
                    }
                }.orEmpty(),
                unavailableReason = if (client == null && configs != null)
                    ExecutionUnavailableReason.AcpClientUnavailable(provider.clientConfigId) else null,
                probingOptions = currentProbe != null && currentProbe.result == null,
                probeError = currentProbe?.result?.exceptionOrNull()?.let { "Could not load ACP options: $it" },
                online = client?.online ?: (configs == null),
            )
        }
    }
}

private fun withEnvironmentStatus(clients: List<AcpClientConfig>?, environments: List<EnvironmentDescriptor>) =
    clients?.map { it.copy(online = it.online && environments.isOnline(it.environmentId)) }

private fun List<EnvironmentDescriptor>.isOnline(id: String) =
    any { it.environmentId.value == id && it.status == EnvironmentStatus.Online }

private fun submissionBlock(
    settings: NewSessionDraftSettings, clients: List<AcpClientConfig>?, environments: List<EnvironmentDescriptor>,
    catalog: List<ProviderCatalogEntry>,
): String? {
    val provider = settings.providerConfig ?: return SelectProviderToSend
    val cwd = settings.cwd
    if (cwd == null) return "Select an online workspace to send."
    if (provider is AgentProviderSelection.Responses && catalog.responsesProviderFor(provider.providerId) == null) {
        return "No matching Responses provider is available. $SelectProviderToSend"
    }
    if (provider is AgentProviderConfig.Gemini && catalog.llmProviderFor(provider.providerId)?.chooseGemini(provider.model) == null) {
        return "The selected Gemini provider or model is unavailable. $SelectProviderToSend"
    }
    if (provider is AgentProviderConfig.Acp && clients.orEmpty().none {
            it.id == provider.clientConfigId && it.environmentId == cwd.environmentId && it.online
        }) return "The selected ACP provider is offline or unavailable. $SelectProviderToSend"
    if (!environments.isOnline(cwd.environmentId)) return "Select an online workspace to send."
    return null
}
