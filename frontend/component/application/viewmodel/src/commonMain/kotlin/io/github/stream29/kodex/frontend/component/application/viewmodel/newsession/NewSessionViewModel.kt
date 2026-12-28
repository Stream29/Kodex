@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.application.viewmodel.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.session.contract.*
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.accepts
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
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
            !client.readOnly &&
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
            override val canApplyAndResume: Boolean get() = false
            override val acpClients = menuClients.map { it.orEmpty() }
                .stateIn(local, SharingStarted.Eagerly, menuClients.value.orEmpty())

            override suspend fun select(
                config: LlmConfig,
                resume: Boolean,
            ): RuntimeConfigurationResult {
                if (resume) {
                    throw UnsupportedOperationException("Continuing is not available for this configuration owner.")
                }
                val cwd = settings.value.cwd
                when (config) {
                    is LlmConfig.Structured -> {
                        val entry = providerCatalog.value.llmProviderFor(config.providerId)
                        check(entry?.accepts(config) == true) {
                            "The selected provider, model or parameters are unavailable. Refresh the catalog or change the selection."
                        }
                        draft.selectProvider(cwd, config)
                    }
                    is LlmConfig.Acp -> {
                        check(cwd != null && canUseAcp(cwd, config)) {
                            "Select an online ACP provider for this workspace."
                        }
                        draft.selectProvider(cwd, config)
                    }
                }
                return RuntimeConfigurationResult.Applied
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

    private fun canUseAcp(cwd: AgentCwd, config: LlmConfig.Acp): Boolean =
        clients.value.orEmpty().hasOnlineAcpClient(
            environments.value,
            cwd.environmentId,
            config.clientConfigId,
        )

    private fun canSubmit(snapshot: NewSessionDraftSettings): Boolean =
        submissionBlock(snapshot, clients.value, environments.value, providerCatalog.value) == null

    override fun refreshAcpClients() = refresh.update { it + 1 }

    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit =
        draft.updateWorkingDirectory(workingDirectory)
    override suspend fun updateEnvironmentAndDirectory(environmentId: String, workingDirectory: String): Unit =
        draft.updateEnvironmentAndDirectory(environmentId, workingDirectory)
    override suspend fun selectEnvironment(environmentId: String): Unit = draft.selectEnvironment(environmentId)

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
        val provider = settings.providerConfig as? LlmConfig.Acp ?: return null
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
        if (client.readOnly) return null
        return ProbeTarget(cwd, client.id, client.command, client.args)
    }

    private fun onlineProbeTarget(
        settings: NewSessionDraftSettings,
        onlineConfigs: List<AcpClientConfig>?,
    ): ProbeTarget? {
        val provider = settings.providerConfig as? LlmConfig.Acp ?: return null
        val cwd = settings.cwd ?: return null
        val client = onlineConfigs?.findOnlineAcpClient(cwd.environmentId, provider.clientConfigId) ?: return null
        if (client.readOnly) return null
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
        // Never auto-probe read-only ACP clients; they rely on candidateOptions without write permission.
        if (client.readOnly) return null
        val target = ProbeTarget(cwd, client.id, client.command, client.args)
        val shouldProbe = client.cachedConfigOptions.isEmpty() ||
            currentProbe?.takeIf { it.target == target }?.result?.isFailure == true
        return if (shouldProbe) ProbeRequest(target, refreshRevision) else null
    }

    private fun projectRunner(
        settings: NewSessionDraftSettings, configs: List<AcpClientConfig>?, probe: Probe?,
        catalog: List<ProviderCatalogEntry>,
    ): RuntimeRunnerConfiguration = when (val selection = settings.providerSelection) {
        DraftProviderSelection.Unselected, is DraftProviderSelection.Unavailable ->
            RuntimeRunnerConfiguration.Unselected(settings.cwd?.environmentId.orEmpty())
        is DraftProviderSelection.Following ->
            projectSelectedRunner(selection.configuration, settings, configs, probe, catalog)
        is DraftProviderSelection.Selected ->
            projectSelectedRunner(selection.configuration, settings, configs, probe, catalog)
    }

    private fun projectSelectedRunner(
        provider: LlmConfig, settings: NewSessionDraftSettings, configs: List<AcpClientConfig>?, probe: Probe?,
        catalog: List<ProviderCatalogEntry>,
    ): RuntimeRunnerConfiguration = when (provider) {
        is LlmConfig.Responses -> {
            val valid = catalog.responsesProviderFor(provider.providerId)?.accepts(provider) == true
            RuntimeRunnerConfiguration.Responses(
                config = provider,
                unavailableReason = if (valid) null else ExecutionUnavailableReason.ProviderUnavailable(provider.providerId),
            )
        }
        is LlmConfig.Gemini -> {
            val valid = catalog.llmProviderFor(provider.providerId)?.accepts(provider) == true
            RuntimeRunnerConfiguration.Gemini(
                config = provider,
                unavailableReason = if (valid) null else ExecutionUnavailableReason.ProviderUnavailable(provider.providerId),
            )
        }
        is LlmConfig.Acp -> {
            val matchingById = configs?.firstOrNull { it.id == provider.clientConfigId }
            val client = matchingById?.takeIf { it.environmentId == settings.cwd?.environmentId }
            val activeTarget = onlineProbeTarget(settings, configs)
            val currentProbe = probe?.takeIf { activeTarget != null && it.target == activeTarget }
            RuntimeRunnerConfiguration.Acp(
                config = provider,
                clientName = matchingById?.name,
                configOptions = if (client == null || client.readOnly) {
                    emptyList()
                } else {
                    client.cachedConfigOptions.map { option ->
                        client.defaults[option.id]?.let { option.copy(currentValue = it) } ?: option
                    }
                },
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

private fun formatEnvironmentDisplayName(
    environments: List<EnvironmentDescriptor>,
    environmentId: String,
): String = environments.firstOrNull { it.environmentId.value == environmentId }
    ?.displayName
    ?.takeIf(String::isNotBlank)
    ?: UnknownEnvironmentLabel

private fun formatAcpMismatchMessage(
    clientName: String?,
    clientConfigId: String,
    clientEnvironmentId: String,
    workspaceEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
): String {
    val providerLabel = clientName?.takeIf(String::isNotBlank) ?: clientConfigId
    val clientEnv = formatEnvironmentDisplayName(environments, clientEnvironmentId)
    val workspaceEnv = formatEnvironmentDisplayName(environments, workspaceEnvironmentId)
    return "The ACP provider \"$providerLabel\" belongs to environment \"$clientEnv\", " +
        "but the selected workspace is on \"$workspaceEnv\". Change the provider or workspace to send."
}

private fun submissionBlock(
    settings: NewSessionDraftSettings, clients: List<AcpClientConfig>?, environments: List<EnvironmentDescriptor>,
    catalog: List<ProviderCatalogEntry>,
): String? {
    val provider = when (val selection = settings.providerSelection) {
        DraftProviderSelection.Unselected -> return SelectProviderToSend
        is DraftProviderSelection.Unavailable -> return when (val conflict = selection.conflict) {
            is DraftProviderConflict.AcpEnvironmentMismatch -> {
                val clientName = clients?.firstOrNull { it.id == conflict.clientConfigId }?.name ?: conflict.clientName
                formatAcpMismatchMessage(
                    clientName = clientName,
                    clientConfigId = conflict.clientConfigId,
                    clientEnvironmentId = conflict.clientEnvironmentId,
                    workspaceEnvironmentId = conflict.workspaceEnvironmentId,
                    environments = environments,
                )
            }
            null -> when (val reason = selection.reason) {
                is ExecutionUnavailableReason.AcpClientUnavailable ->
                    "The selected ACP provider (${reason.clientConfigId}) is unavailable for this workspace. $SelectProviderToSend"
                is ExecutionUnavailableReason.ProviderUnavailable ->
                    "The saved provider (${reason.providerId}) is unavailable or could not be resolved. $SelectProviderToSend"
                null -> "The saved provider selection is unavailable or must be selected again. $SelectProviderToSend"
            }
        }
        is DraftProviderSelection.Following -> selection.configuration
        is DraftProviderSelection.Selected -> selection.configuration
    }
    val cwd = settings.cwd ?: return "Select an online workspace to send."
    when (provider) {
        is LlmConfig.Responses -> {
            val entry = catalog.responsesProviderFor(provider.providerId)
                ?: return "No matching Responses provider is available. $SelectProviderToSend"
            if (!entry.accepts(provider)) {
                return "The selected Responses model, reasoning effort or service tier is unavailable. Refresh the catalog or change the selection. $SelectProviderToSend"
            }
        }
        is LlmConfig.Gemini -> {
            if (catalog.llmProviderFor(provider.providerId)?.accepts(provider) != true) {
                return "The selected Gemini provider, model or reasoning effort is unavailable. Refresh the catalog or change the selection. $SelectProviderToSend"
            }
        }
        is LlmConfig.Acp -> {
            val catalogClients = clients ?: return "Loading ACP providers..."
            val matchingById = catalogClients.firstOrNull { it.id == provider.clientConfigId }
                ?: return "The selected ACP provider (${provider.clientConfigId}) is unavailable. $SelectProviderToSend"
            if (matchingById.environmentId != cwd.environmentId) {
                return formatAcpMismatchMessage(
                    clientName = matchingById.name,
                    clientConfigId = provider.clientConfigId,
                    clientEnvironmentId = matchingById.environmentId,
                    workspaceEnvironmentId = cwd.environmentId,
                    environments = environments,
                )
            }
            if (!environments.isOnline(cwd.environmentId)) {
                val envName = formatEnvironmentDisplayName(environments, cwd.environmentId)
                return "Workspace environment \"$envName\" is offline or unavailable. Select an online workspace to send."
            }
            if (!matchingById.isWorkspaceOnline(environments)) {
                val providerLabel = matchingById.name.ifBlank { provider.clientConfigId }
                return "The selected ACP provider \"$providerLabel\" is offline. $SelectProviderToSend"
            }
        }
    }
    if (!environments.isOnline(cwd.environmentId)) {
        val envName = formatEnvironmentDisplayName(environments, cwd.environmentId)
        return "Workspace environment \"$envName\" is offline or unavailable. Select an online workspace to send."
    }
    return null
}
