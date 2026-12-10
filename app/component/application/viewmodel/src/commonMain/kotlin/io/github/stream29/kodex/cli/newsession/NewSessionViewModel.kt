@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.newsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTargetOption
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex

public actual class DefaultNewSessionViewModelFactory actual constructor(
    private val createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
    private val models: StateFlow<List<ModelInfo>>,
    private val sessions: PersistedSessionViewModelRegistry,
    private val createRuntimeConfiguration: (NewSessionViewModel, CoroutineScope) -> RuntimeConfigurationViewModel,
    private val scope: CoroutineScope,
    private val acpClients: NewSessionAcpClientsPort?,
) : NewSessionViewModelFactory {
    actual override fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel =
        DefaultNewSessionViewModel(arguments, createDraft, models, sessions, createRuntimeConfiguration, scope, acpClients)
}

private class DefaultNewSessionViewModel(
    arguments: NewSessionViewModelArguments,
    createDraft: (NewSessionViewModelArguments, CoroutineScope) -> NewSessionDraftPort,
    override val models: StateFlow<List<ModelInfo>>,
    private val sessions: PersistedSessionViewModelRegistry,
    createRuntimeConfiguration: (NewSessionViewModel, CoroutineScope) -> RuntimeConfigurationViewModel,
    scope: CoroutineScope,
    private val acpClients: NewSessionAcpClientsPort?,
) : NewSessionViewModel {
    private val owner = Job(requireNotNull(scope.coroutineContext[Job]) {
        "New Session requires an explicit frontend owner."
    })
    private val local = CoroutineScope(scope.coroutineContext + owner)
    private val draft: NewSessionDraftPort = createDraft(arguments, local)
    override val settings: StateFlow<NewSessionDraftSettings> = draft.settings
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = draft.providerCatalog
    override val environmentId: StateFlow<String> = draft.environmentId
    override val workspace: StateFlow<NewSessionWorkspace>? = draft.workspace
    override val environments: StateFlow<List<EnvironmentDescriptor>> = draft.environments
    override val daemonRegistrationCommand: String = daemonRegistrationCommand(arguments.backendUrl)
    override val runtimeConfiguration: RuntimeConfigurationViewModel =
        createRuntimeConfiguration(this, local)
    override val composer: ComposerViewModel = draft.composer
    private val clients = MutableStateFlow<List<AcpClientConfig>>(emptyList())
    private val requests = MutableStateFlow(0L)
    private val configuration = MutableStateFlow<AcpNewSessionConfiguration?>(null)
    private val submission = Mutex()
    override val acpConfiguration = configuration.asStateFlow()
    override val supportsAcp: Boolean get() = acpClients != null
    override val workspaceTargets = combine(environments, clients, ::targets)
        .stateIn(local, SharingStarted.Eagerly, targets(environments.value, clients.value))

    init {
        owner.invokeOnCompletion { close() }
        if (acpClients != null) {
            local.launch {
                requests.collectLatest {
                    try {
                        val current = acpClients.listClientConfigs()
                        ensureActive()
                        clients.value = current
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A failed refresh must not keep stale ACP choices eligible for creation.
                        clients.value = emptyList()
                    }
                }
            }
            workspace?.let { selected ->
                local.launch {
                    combine(selected, clients, environments) { location, configs, inventory ->
                        val target = location.selectedTarget as? WorkspaceTarget.AcpClient
                        val client = target?.let { choice ->
                            configs.firstOrNull { it.id == choice.clientConfigId && it.environmentId == choice.environmentId }
                        }
                        location to client?.copy(online = client.online && inventory.isOnline(location.environmentId))
                    }.distinctUntilChanged().collectLatest { (location, client) ->
                        val target = location.selectedTarget as? WorkspaceTarget.AcpClient
                        if (target == null) {
                            configuration.value = null
                            return@collectLatest
                        }
                        val probe = client?.online == true && client.cachedConfigOptions.isEmpty() && location.directory.isNotBlank()
                        configuration.update { previous ->
                            AcpNewSessionConfiguration(
                                target, client?.cachedConfigOptions.orEmpty(),
                                previous?.takeIf { it.target == target }?.configOverrides
                                    ?: defaultAcpOverrides(target),
                                client?.defaults.orEmpty(), probe, online = client?.online == true,
                            )
                        }
                        if (probe) {
                            try {
                                val options = acpClients.probeClientConfigOptions(client.id, location.directory).cachedConfigOptions
                                ensureActive()
                                configuration.update { it?.copy(configOptions = options, probingOptions = false) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                configuration.update {
                                    it?.copy(probingOptions = false, probeError = failure.message ?: "Could not load ACP options.")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun refreshWorkspaceTargets() = requests.update { it + 1 }

    override fun setAcpConfigOverride(target: WorkspaceTarget.AcpClient, configId: String, value: String?) {
        if (workspace?.value?.selectedTarget != target || configId.isBlank()) return
        configuration.update { current ->
            if (current?.target != target) current
            else current.copy(configOverrides = if (value == null) current.configOverrides - configId
                else current.configOverrides + (configId to value))
        }
    }

    override suspend fun selectWorkspace(target: WorkspaceTarget, directory: String?) {
        owner.ensureActive()
        if (target is WorkspaceTarget.AcpClient) {
            check(isOnline(target)) { "The selected ACP client is not online." }
        }
        draft.selectWorkspace(target, directory)
    }

    private fun isOnline(target: WorkspaceTarget.AcpClient) =
        environments.value.isOnline(target.environmentId) && clients.value.any {
            it.id == target.clientConfigId && it.environmentId == target.environmentId && it.online
        }

    private fun defaultAcpOverrides(target: WorkspaceTarget.AcpClient): Map<String, String> =
        (settings.value.providerConfig as? AgentProviderConfig.Acp)
            ?.takeIf { it.clientConfigId == target.clientConfigId && settings.value.cwd.environmentId == target.environmentId }
            ?.configOverrides.orEmpty()

    override suspend fun updateModel(model: OpenAiModelId): Unit =
        draft.editResponses({ it.model }, { it.copy(model = model) })
    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit =
        draft.updateWorkingDirectory(workingDirectory)
    override suspend fun updateEnvironmentAndDirectory(environmentId: String, workingDirectory: String): Unit =
        draft.updateEnvironmentAndDirectory(environmentId, workingDirectory)
    override suspend fun selectEnvironment(environmentId: String): Unit =
        draft.selectEnvironment(environmentId)
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        draft.editResponses({ it.reasoningEffort }, { it.copy(reasoningEffort = reasoningEffort) })
    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        draft.editResponses({ it.serviceTier }, { it.copy(serviceTier = serviceTier) })
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit =
        draft.editDefaults({ it.requestUserInputMode }, { it.copy(requestUserInputMode = mode) })
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier): Unit =
        draft.editResponses(
            { Triple(it.model, it.reasoningEffort, it.serviceTier) },
            { it.copy(model = model, reasoningEffort = reasoningEffort, serviceTier = serviceTier) },
        )
    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit = draft.editResponses(
        { it },
        { it.copy(providerId = providerId, model = model, reasoningEffort = reasoningEffort, serviceTier = serviceTier) },
    )
    override suspend fun submit(expectedRevision: Long): PersistedSessionViewModel? {
        owner.ensureActive()
        if (!submission.tryLock()) return null
        try {
            val location = workspace?.value
            val target = location?.selectedTarget
            if (target !is WorkspaceTarget.AcpClient) {
                return draft.submit(expectedRevision, sessions::open)
            }
            if (acpClients == null) return null
            val input = composer.state.value
            if (input.lifecycle != ComposerLifecycle.Open || input.revision != expectedRevision ||
                input.text.isEmpty() || location.directory.isBlank() || !isOnline(target)) return null
            val config = configuration.value?.takeIf { it.target == target }
            val created = draft.submitAcp(
                expectedRevision = expectedRevision,
                clientConfigId = target.clientConfigId,
                configOverrides = config?.configOverrides ?: defaultAcpOverrides(target),
                open = sessions::open,
            ) ?: return null
            currentCoroutineContext().ensureActive()
            owner.ensureActive()
            configuration.compareAndSet(config, config?.copy(configOverrides = defaultAcpOverrides(target)))
            return created
        } finally {
            submission.unlock()
        }
    }
    override fun close() { runtimeConfiguration.close(); draft.close(); owner.cancel() }
}

private fun List<EnvironmentDescriptor>.isOnline(id: String) =
    any { it.environmentId.value == id && it.status == EnvironmentStatus.Online }

private fun targets(environments: List<EnvironmentDescriptor>, clients: List<AcpClientConfig>): List<WorkspaceTargetOption> =
    environments.map { environment ->
        WorkspaceTargetOption(WorkspaceTarget.BuiltIn(environment.environmentId.value),
            environment.displayName.ifBlank { environment.hostname.ifBlank { environment.environmentId.value } },
            environment.status == EnvironmentStatus.Online)
    }.let { builtIn ->
        val byEnvironment = builtIn.associateBy { it.target.environmentId }
        builtIn + clients.map { client ->
            val env = byEnvironment[client.environmentId]
            WorkspaceTargetOption(WorkspaceTarget.AcpClient(client.id, client.environmentId),
                "${env?.label ?: client.environmentId} (${client.name})", client.online && env?.online == true)
        }
    }
