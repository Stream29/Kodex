@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.application.viewmodel.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.session.contract.*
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
    private val sessions: AgentTabRegistry,
    private val scope: CoroutineScope,
    private val acpClients: NewSessionAcpClientsPort?,
) : NewSessionViewModelFactory {
    actual override fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel =
        DefaultNewSessionViewModel(arguments, createDraft, sessions, scope, acpClients)
}

private class DefaultNewSessionViewModel(
    arguments: NewSessionViewModelArguments,
    createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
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
    override val submitting: StateFlow<Boolean> = arguments.submitting
    override val localOverrides = draft.localOverrides
    override val daemonRegistrationCommand = daemonRegistrationCommand(arguments.backendUrl)

    private val observableAcpPort = acpPort as? ObservableNewSessionAcpClientsPort
    private val fallbackClients = if (observableAcpPort == null) MutableStateFlow<List<AcpClientConfig>?>(null) else null
    private val clients: StateFlow<List<AcpClientConfig>?> =
        observableAcpPort?.clientConfigs ?: checkNotNull(fallbackClients)
    private val refresh = MutableStateFlow(0L)

    private data class ProbeTarget(
        val cwd: AgentCwd,
        val clientId: String,
        val command: String,
        val args: List<String>,
    ) {
        fun matchesLaunchIdentity(client: AcpClientConfig): Boolean =
            client.id == clientId &&
                client.environmentId == cwd.environmentId &&
                client.command == command &&
                client.args == args
    }

    private data class ProbeRequest(
        val target: ProbeTarget,
        val refreshRevision: Long,
    )

    private data class Probe(val target: ProbeTarget, val result: Result<AcpClientConfig>? = null)
    private val probe = MutableStateFlow<Probe?>(null)

    private val onlineClients = combine(clients, environments) { configs, envs ->
        configs?.withWorkspaceOnlineStatus(envs)
    }.stateIn(local, SharingStarted.Eagerly, clients.value?.withWorkspaceOnlineStatus(environments.value))
    private val menuClients = combine(onlineClients, settings, probe) { configs, currentSettings, currentProbe ->
        val target = onlineProbeTarget(currentSettings, configs) ?: return@combine configs
        val result = currentProbe
            ?.takeIf { it.target == target }
            ?.result
            ?.getOrNull()
            ?.takeIf(target::matchesLaunchIdentity)
            ?: return@combine configs
        configs?.map { client ->
            if (target.matchesLaunchIdentity(client)) {
                client.copy(cachedConfigOptions = result.cachedConfigOptions, defaults = result.defaults)
            } else client
        }
    }.stateIn(local, SharingStarted.Eagerly, onlineClients.value)

    override val submissionBlock = combine(
        settings,
        clients,
        environments,
        providerCatalog,
        draft.hasMatchingPendingFirstSubmit,
    ) { currentSettings, currentClients, currentEnvironments, currentCatalog, hasMatchingPending ->
        if (hasMatchingPending) null
        else submissionBlock(currentSettings, currentClients, currentEnvironments, currentCatalog)
    }.stateIn(
        local,
        SharingStarted.Eagerly,
        if (draft.hasMatchingPendingFirstSubmit.value) null
        else submissionBlock(settings.value, clients.value, environments.value, providerCatalog.value),
    )

    private val runner = combine(settings, menuClients, probe, providerCatalog, ::projectRunner)
        .stateIn(local, SharingStarted.Eagerly, projectRunner(settings.value, menuClients.value, null, providerCatalog.value))

    override val runtimeConfiguration = createRuntimeConfigurationViewModel(
        object : RuntimeConfigurationDependencies {
            override val runner = this@DefaultNewSessionViewModel.runner
            override val providerCatalog = this@DefaultNewSessionViewModel.providerCatalog
            override val effectiveEnvironmentId = environmentId
            override val acpClients = menuClients.map { it.orEmpty() }
                .stateIn(local, SharingStarted.Eagerly, menuClients.value.orEmpty())

            private fun rejectResume(resume: Boolean) {
                if (resume) {
                    throw UnsupportedOperationException("Continuing is not available for this configuration owner.")
                }
            }

            override suspend fun updateModelConfiguration(
                providerId: String?,
                model: OpenAiModelId,
                effort: ReasoningEffort,
                tier: ServiceTier,
                resume: Boolean,
            ): RuntimeConfigurationResult {
                rejectResume(resume)
                this@DefaultNewSessionViewModel.updateModelConfiguration(providerId, model, effort, tier)
                return RuntimeConfigurationResult.Applied
            }

            override suspend fun selectAcpConfiguration(
                clientConfigId: String,
                configOverrides: Map<String, String>,
                resume: Boolean,
            ): RuntimeConfigurationResult {
                rejectResume(resume)
                val cwd = settings.value.cwd
                val config = AgentProviderConfig.Acp(clientConfigId, configOverrides)
                check(cwd != null && canUseAcp(cwd, config)) { "Select an online ACP provider for this workspace." }
                draft.selectProvider(cwd, config)
                return RuntimeConfigurationResult.Applied
            }

            override suspend fun selectGeminiConfiguration(
                providerId: String,
                model: OpenAiModelId,
                reasoningEffort: ReasoningEffort?,
                resume: Boolean,
            ): RuntimeConfigurationResult {
                rejectResume(resume)
                val cwd = checkNotNull(settings.value.cwd) { "Select a workspace first." }
                val config = checkNotNull(providerCatalog.value.llmProviderFor(providerId)?.chooseGemini(model, reasoningEffort)) {
                    "This Gemini provider, model or reasoning effort is unavailable. Refresh the catalog or change the selection."
                }
                draft.selectProvider(cwd, config)
                return RuntimeConfigurationResult.Applied
            }

            override suspend fun applyAcpConfigOption(
                configId: String,
                value: String,
                resume: Boolean,
            ): RuntimeConfigurationResult {
                rejectResume(resume)
                val provider = settings.value.providerConfig as? AgentProviderConfig.Acp
                    ?: error("Select an ACP provider first.")
                return selectAcpConfiguration(
                    provider.clientConfigId,
                    provider.configOverrides + (configId to value),
                    resume = false,
                )
            }

            override fun retryAcpProbe() {
                val target = onlineProbeTarget(settings.value, clients.value, environments.value)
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
                        currentCoroutineContext().ensureActive()
                        fallbackClients?.value = current
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // A failed refresh must not leave stale clients eligible to send.
                        currentCoroutineContext().ensureActive()
                        fallbackClients?.value = emptyList()
                        acpPort.reportFailure(IllegalStateException("Could not load ACP clients: $failure", failure))
                    }
                }
            }
            local.launch {
                val probeCandidates: Flow<ProbeRequest?> = combine(
                    settings,
                    clients,
                    environments,
                    refresh,
                ) { currentSettings, currentClients, currentEnvironments, revision ->
                    probeCandidate(currentSettings, currentClients, currentEnvironments, revision, probe.value)
                }
                probeCandidates.distinctUntilChanged().collectLatest { request ->
                    if (request == null) {
                        probe.value = null
                        return@collectLatest
                    }
                    probe.update { it?.takeIf { existing -> existing.target == request.target } }
                    while (
                        probeCandidate(
                            settings.value,
                            clients.value,
                            environments.value,
                            refresh.value,
                            probe.value,
                        ) != request
                    ) {
                        probeCandidates.first { it == request }
                    }
                    val target = request.target
                    val active = Probe(target)
                    probe.value = active
                    val result = try {
                        val probed = acpPort.probeClientConfigOptions(target.clientId, target.cwd.path)
                        currentCoroutineContext().ensureActive()
                        if (target.matchesLaunchIdentity(probed)) {
                            Result.success(probed)
                        } else {
                            Result.failure(
                                IllegalStateException(
                                    "Probed ACP client ${probed.id} no longer matches the selected launch configuration.",
                                ),
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        probe.compareAndSet(active, null)
                        throw cancelled
                    } catch (failure: Exception) {
                        if (!currentCoroutineContext().isActive) {
                            probe.compareAndSet(active, null)
                            currentCoroutineContext().ensureActive()
                        }
                        Result.failure(failure)
                    }
                    probe.compareAndSet(active, Probe(target, result))
                }
            }
        }
    }

    private fun canUseAcp(cwd: AgentCwd, config: AgentProviderConfig.Acp): Boolean =
        clients.value.orEmpty().hasOnlineAcpClient(
            environments.value,
            cwd.environmentId,
            config.clientConfigId,
        )

    private fun canSubmit(snapshot: NewSessionDraftSettings): Boolean =
        submissionBlock(snapshot, clients.value, environments.value, providerCatalog.value) == null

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
        return draft.submit(expectedRevision, ::canSubmit, open)
    }

    override fun close() { runtimeConfiguration.close(); draft.close(); owner.cancel() }

    private fun onlineAcpClientFor(
        settings: NewSessionDraftSettings,
        configs: List<AcpClientConfig>?,
        envs: List<EnvironmentDescriptor>,
    ): Pair<AgentCwd, AcpClientConfig>? {
        val provider = settings.providerConfig as? AgentProviderConfig.Acp ?: return null
        val cwd = settings.cwd ?: return null
        val client = configs?.firstOrNull {
            it.id == provider.clientConfigId &&
                it.environmentId == cwd.environmentId &&
                it.isWorkspaceOnline(envs)
        } ?: return null
        return cwd to client
    }

    private fun onlineProbeTarget(
        settings: NewSessionDraftSettings,
        configs: List<AcpClientConfig>?,
        envs: List<EnvironmentDescriptor>,
    ): ProbeTarget? {
        val (cwd, client) = onlineAcpClientFor(settings, configs, envs) ?: return null
        return ProbeTarget(cwd, client.id, client.command, client.args)
    }

    private fun onlineProbeTarget(
        settings: NewSessionDraftSettings,
        onlineConfigs: List<AcpClientConfig>?,
    ): ProbeTarget? {
        val provider = settings.providerConfig as? AgentProviderConfig.Acp ?: return null
        val cwd = settings.cwd ?: return null
        val client = onlineConfigs?.findOnlineAcpClient(cwd.environmentId, provider.clientConfigId) ?: return null
        return ProbeTarget(cwd, client.id, client.command, client.args)
    }

    private fun probeCandidate(
        settings: NewSessionDraftSettings,
        configs: List<AcpClientConfig>?,
        envs: List<EnvironmentDescriptor>,
        refreshRevision: Long,
        currentProbe: Probe?,
    ): ProbeRequest? {
        val (cwd, client) = onlineAcpClientFor(settings, configs, envs) ?: return null
        val target = ProbeTarget(cwd, client.id, client.command, client.args)
        val shouldProbe = client.cachedConfigOptions.isEmpty() ||
            currentProbe?.takeIf { it.target == target }?.result?.isFailure == true
        return if (shouldProbe) ProbeRequest(target, refreshRevision) else null
    }

    private fun projectRunner(
        settings: NewSessionDraftSettings, configs: List<AcpClientConfig>?, probe: Probe?,
        catalog: List<ProviderCatalogEntry>,
    ): RuntimeRunnerConfiguration = when (val provider = settings.providerConfig) {
        null -> RuntimeRunnerConfiguration.Unselected(settings.cwd?.environmentId.orEmpty())
        is AgentProviderSelection.Responses -> {
            val entry = catalog.responsesProviderFor(provider.providerId)
            val valid = entry?.chooseResponses(
                model = provider.model,
                reasoningEffort = provider.reasoningEffort,
                serviceTier = provider.serviceTier,
            ) != null
            RuntimeRunnerConfiguration.Responses(
                provider.providerId, provider.model, provider.reasoningEffort, provider.serviceTier,
                unavailableReason = if (valid) null else ExecutionUnavailableReason.ProviderUnavailable(
                    provider.providerId ?: entry?.provider?.id ?: "automatic",
                ),
            )
        }
        is AgentProviderConfig.Gemini -> RuntimeRunnerConfiguration.Gemini(
            provider.providerId, provider.model, reasoningEffort = provider.reasoningEffort,
            unavailableReason = if (catalog.llmProviderFor(provider.providerId)?.chooseGemini(provider.model, provider.reasoningEffort) == null)
                ExecutionUnavailableReason.ProviderUnavailable(provider.providerId) else null,
        )
        is AgentProviderConfig.Acp -> {
            val client = configs?.firstOrNull { it.id == provider.clientConfigId && it.environmentId == settings.cwd?.environmentId }
            val activeTarget = onlineProbeTarget(settings, configs)
            val currentProbe = probe?.takeIf { activeTarget != null && it.target == activeTarget }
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

private fun List<EnvironmentDescriptor>.isOnline(id: String) =
    any { it.environmentId.value == id && it.status == EnvironmentStatus.Online }

private fun submissionBlock(
    settings: NewSessionDraftSettings, clients: List<AcpClientConfig>?, environments: List<EnvironmentDescriptor>,
    catalog: List<ProviderCatalogEntry>,
): String? {
    val provider = settings.providerConfig ?: return SelectProviderToSend
    val cwd = settings.cwd
    if (cwd == null) return "Select an online workspace to send."
    if (provider is AgentProviderSelection.Responses) {
        val entry = catalog.responsesProviderFor(provider.providerId)
        if (entry == null) {
            return "No matching Responses provider is available. $SelectProviderToSend"
        }
        if (entry.chooseResponses(
                model = provider.model,
                reasoningEffort = provider.reasoningEffort,
                serviceTier = provider.serviceTier,
            ) == null
        ) {
            return "The selected Responses model, reasoning effort or service tier is unavailable. Refresh the catalog or change the selection. $SelectProviderToSend"
        }
    }
    if (provider is AgentProviderConfig.Gemini && catalog.llmProviderFor(provider.providerId)?.chooseGemini(provider.model, provider.reasoningEffort) == null) {
        return "The selected Gemini provider, model or reasoning effort is unavailable. Refresh the catalog or change the selection. $SelectProviderToSend"
    }
    if (provider is AgentProviderConfig.Acp &&
        !clients.orEmpty().hasOnlineAcpClient(environments, cwd.environmentId, provider.clientConfigId)
    ) return "The selected ACP provider is offline or unavailable. $SelectProviderToSend"
    if (!environments.isOnline(cwd.environmentId)) return "Select an online workspace to send."
    return null
}
