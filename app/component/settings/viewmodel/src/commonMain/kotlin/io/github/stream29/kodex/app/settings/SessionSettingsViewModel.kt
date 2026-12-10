package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.app.workingdirectory.createWorkingDirectoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

public actual fun createSessionSettingsViewModel(
    dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
): SessionSettingsViewModel = SessionSettingsViewModelImpl(dependencies, ownerScope)

private class SessionSettingsViewModelImpl(
    private val dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
) : SessionSettingsViewModel {
    private val source = dependencies.source
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val active get() = !closed && owner.isActive
    private class Command(val cwd: String, val execute: suspend () -> Unit)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val reconfigureError = MutableStateFlow<String?>(null)
    private val mutableState = MutableStateFlow(project())
    private val mutableDirectoryPicker = MutableStateFlow<SessionWorkingDirectoryPicker?>(null)
    private val mutableRename = MutableStateFlow<SessionSettingsRename?>(null)

    override val state = mutableState.asStateFlow()
    override val directoryPicker = mutableDirectoryPicker.asStateFlow()
    override val rename = mutableRename.asStateFlow()

    init {
        val acpClientsFlow: Flow<List<AcpClientConfig>> =
            dependencies.acpClients ?: flowOf(emptyList())
        val environmentsFlow: Flow<List<EnvironmentDescriptor>> =
            dependencies.environments ?: flowOf(emptyList())
        scope.launch {
            combine(
                source.state,
                dependencies.providerCatalogs,
                acpClientsFlow,
                environmentsFlow,
                reconfigureError,
            ) { _, _, _, _, _ -> Unit }.collect {
                if (active) mutableState.value = project()
            }
        }
        scope.launch {
            try {
                for (command in commands) {
                    try {
                        command.execute()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        ensureActive()
                        if (active) {
                            dependencies.reportUnhandledError?.invoke(failure, command.cwd)
                                ?: logger.error(failure) { "Failed to persist a Settings update." }
                        }
                    }
                }
            } finally {
                // A cancelled retry must not leave a dead queue admitting later commands.
                close()
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(): SessionSettingsState = when (val data = source.state.value) {
        SessionSettingsDataState.Unavailable -> SessionSettingsState.Unavailable
        is SessionSettingsDataState.Available -> {
            val snapshot = data.snapshot
            val catalogs = dependencies.providerCatalogs.value
            val llmCatalogs = catalogs.filter { ProviderCapability.Llm in it.provider.capabilities }
            val acpClients = dependencies.acpClients?.value.orEmpty()
            val environments = dependencies.environments?.value.orEmpty()
            when (val runner = snapshot.settings.runner.providerConfig) {
                is AgentProviderConfig.Responses -> {
                    val selectedEntry = llmCatalogs.firstOrNull { it.provider.id == runner.providerId }
                    val modelOptions = (selectedEntry?.models.orEmpty().map { it.slug } + runner.model).distinct()
                    SessionSettingsState.Available(
                        snapshot = snapshot,
                        providerOptions = llmCatalogs.map { it.provider },
                        modelOptions = modelOptions,
                        acpClientOptions = acpClients,
                        acpConfigOptions = emptyList(),
                        environmentOptions = environments,
                        reconfigureError = reconfigureError.value,
                    )
                }
                is AgentProviderConfig.Acp -> {
                    val client = acpClients.firstOrNull { it.id == runner.clientConfigId }
                    val configOptions = snapshot.liveAcpConfigOptions.ifEmpty {
                        client?.cachedConfigOptions.orEmpty()
                    }
                    SessionSettingsState.Available(
                        snapshot = snapshot,
                        providerOptions = llmCatalogs.map { it.provider },
                        modelOptions = emptyList(),
                        acpClientOptions = acpClients,
                        acpConfigOptions = configOptions,
                        environmentOptions = environments,
                        reconfigureError = reconfigureError.value,
                    )
                }
            }
        }
    }

    private fun currentExpected(revision: Long): SessionSettingsSnapshot? {
        if (!active) return null
        val snapshot = (source.state.value as? SessionSettingsDataState.Available)?.snapshot ?: return null
        return snapshot.takeIf { it.revision == revision }
    }

    private fun currentWritable(revision: Long): SessionSettingsSnapshot? =
        currentExpected(revision)?.takeIf { it.editable }

    override fun updateProvider(expectedRevision: Long, providerId: String?) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty) ?: return
        val targetModels = dependencies.providerCatalogs.value
            .firstOrNull { it.provider.id == normalized && ProviderCapability.Llm in it.provider.capabilities }
            ?.models.orEmpty()
        val nextModel = if (targetModels.isNotEmpty() && targetModels.none { it.slug == runner.model }) {
            targetModels.first().slug
        } else {
            runner.model
        }
        val nextRunner = runner.copy(
            providerId = normalized,
            model = nextModel,
        )
        enqueueReconfigure(snapshot, snapshot.settings.cwd.environmentId, snapshot.settings.cwd.path, nextRunner)
    }

    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        enqueueReconfigure(snapshot, snapshot.settings.cwd.environmentId, snapshot.settings.cwd.path, runner.copy(model = model))
    }

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        enqueueReconfigure(
            snapshot,
            snapshot.settings.cwd.environmentId,
            snapshot.settings.cwd.path,
            runner.copy(reasoningEffort = reasoningEffort),
        )
    }

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        enqueueReconfigure(
            snapshot,
            snapshot.settings.cwd.environmentId,
            snapshot.settings.cwd.path,
            runner.copy(serviceTier = serviceTier),
        )
    }

    override fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?) {
        if (limit != null && limit <= 0L) return
        updateSettings(expectedRevision) { copy(autoCompactionTokenLimit = limit) }
    }

    override fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode) {
        updateSettings(expectedRevision) { copy(requestUserInputMode = mode) }
    }

    override fun selectAcpClient(expectedRevision: Long, clientConfigId: String) {
        val trimmedId = clientConfigId.trim()
        if (trimmedId.isEmpty()) return
        val snapshot = currentWritable(expectedRevision) ?: return
        val client = dependencies.acpClients?.value?.firstOrNull { it.id == trimmedId }
        val targetEnvId = client?.environmentId?.takeIf(String::isNotBlank) ?: snapshot.settings.cwd.environmentId
        val currentAcp = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Acp
        val overrides = if (currentAcp != null && currentAcp.clientConfigId == trimmedId) {
            currentAcp.configOverrides
        } else {
            client?.defaults.orEmpty()
        }
        val nextRunner = AgentProviderConfig.Acp(
            clientConfigId = trimmedId,
            configOverrides = overrides,
        )
        enqueueReconfigure(snapshot, targetEnvId, snapshot.settings.cwd.path.takeIf { targetEnvId == snapshot.settings.cwd.environmentId } ?: "~", nextRunner)
    }

    override fun updateAcpConfigOption(expectedRevision: Long, optionId: String, value: String) {
        val trimmedOption = optionId.trim()
        if (trimmedOption.isEmpty()) return
        val snapshot = currentWritable(expectedRevision) ?: return
        val currentAcp = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Acp ?: return
        val nextRunner = currentAcp.copy(configOverrides = currentAcp.configOverrides + (trimmedOption to value))
        enqueueReconfigure(snapshot, snapshot.settings.cwd.environmentId, snapshot.settings.cwd.path, nextRunner)
    }

    override fun switchRunnerToResponses(
        expectedRevision: Long,
        environmentId: String,
        providerId: String?,
        model: OpenAiModelId?,
    ) {
        val trimmedEnv = environmentId.trim()
        if (trimmedEnv.isEmpty()) return
        val snapshot = currentWritable(expectedRevision) ?: return
        val current = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses
        val nextRunner = if (providerId == null && current != null) {
            current.copy(model = model ?: current.model)
        } else {
            buildDefaultResponsesRunner(providerId, model) ?: return
        }
        enqueueReconfigure(snapshot, trimmedEnv, snapshot.settings.cwd.path.takeIf { trimmedEnv == snapshot.settings.cwd.environmentId } ?: "~", nextRunner)
    }

    override fun switchRunnerToAcp(expectedRevision: Long, clientConfigId: String) {
        selectAcpClient(expectedRevision, clientConfigId)
    }

    override fun reconfigureExecution(
        expectedRevision: Long,
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ) {
        val snapshot = currentWritable(expectedRevision) ?: return
        enqueueReconfigure(snapshot, targetCwd.environmentId, targetCwd.path, targetProviderConfig)
    }

    private fun updateSettings(
        revision: Long,
        transform: KodexAgentSettings.() -> KodexAgentSettings,
    ) {
        val snapshot = currentWritable(revision) ?: return
        val updated = snapshot.settings.transform()
        commands.trySend(Command(snapshot.settings.cwd.path) {
            source.tryUpdateSettings(revision, updated)
        })
    }

    private fun enqueueReconfigure(
        snapshot: SessionSettingsSnapshot,
        targetEnvironmentId: String,
        targetCwd: String,
        targetRunner: AgentProviderConfig,
    ) {
        reconfigureError.value = null
        val request = ReconfigureAgentExecutionRequest(
            targetCwd = AgentCwd(targetEnvironmentId, targetCwd),
            targetProviderConfig = targetRunner,
        )
        commands.trySend(Command(snapshot.settings.cwd.path) {
            when (val result = source.tryReconfigureExecution(snapshot.revision, request)) {
                is ReconfigureAgentExecutionResult.Updated -> {
                    if (active) reconfigureError.value = null
                }
                is ReconfigureAgentExecutionResult.Rejected -> {
                    if (active && result.reason != ReconfigureAgentExecutionRejection.BaselineMismatch) {
                        reconfigureError.value = result.formatMessage()
                    }
                }
            }
        })
    }

    private fun buildDefaultResponsesRunner(
        requestedProviderId: String?,
        requestedModel: OpenAiModelId?,
    ): AgentProviderConfig.Responses? {
        val defaults = dependencies.defaultNewSessionSettings?.value?.providerConfig as? AgentProviderSelection.Responses
        val llmCatalogs = dependencies.providerCatalogs.value
            .filter { ProviderCapability.Llm in it.provider.capabilities }
        val resolvedProviderId = requestedProviderId?.trim()?.takeIf(String::isNotEmpty)
            ?: defaults?.providerId
            ?: llmCatalogs.firstOrNull()?.provider?.id
        if (resolvedProviderId == null) {
            reconfigureError.value = "No Responses provider is configured."
            return null
        }
        val providerModels = llmCatalogs.firstOrNull { it.provider.id == resolvedProviderId }?.models.orEmpty()
        val resolvedModel = requestedModel
            ?: defaults?.model?.takeIf { providerModels.isEmpty() || providerModels.any { m -> m.slug == it } }
            ?: providerModels.firstOrNull()?.slug
            ?: defaults?.model
            ?: (KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses).model
        return AgentProviderConfig.Responses(
            providerId = resolvedProviderId,
            model = resolvedModel,
            reasoningEffort = defaults?.reasoningEffort ?: ReasoningEffort.Medium,
            serviceTier = defaults?.serviceTier ?: ServiceTier.Default,
        )
    }

    override fun requestWorkingDirectory(expectedRevision: Long) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val settings = snapshot.settings
        val targetFactory = dependencies.createTargetDirectoryPicker
        if (targetFactory != null) {
            val initialTarget = when (val runner = settings.runner.providerConfig) {
                is AgentProviderConfig.Responses -> WorkspaceTarget.BuiltIn(settings.cwd.environmentId)
                is AgentProviderConfig.Acp -> WorkspaceTarget.AcpClient(runner.clientConfigId, settings.cwd.environmentId)
            }
            lateinit var handle: SessionWorkingDirectoryPicker
            val targetVm = targetFactory(initialTarget, settings.cwd.path) { target, directory ->
                selectTargetDirectory(handle, target, directory)
            } ?: return
            handle = SessionWorkingDirectoryPicker(expectedRevision, targetVm)
            hidePage()
            mutableDirectoryPicker.value = handle
            return
        }
        val browser = dependencies.createDirectoryPicker(settings.cwd.environmentId, settings.cwd.path) ?: return
        lateinit var handle: SessionWorkingDirectoryPicker
        handle = SessionWorkingDirectoryPicker(
            expectedRevision,
            createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies { path ->
                selectWorkingDirectory(handle, path)
            }),
        )
        hidePage()
        mutableDirectoryPicker.value = handle
    }

    private fun selectTargetDirectory(
        expected: SessionWorkingDirectoryPicker,
        target: WorkspaceTarget,
        workingDirectory: String,
    ) {
        if (!dismissWorkingDirectoryPicker(expected)) return
        val snapshot = currentWritable(expected.expectedRevision) ?: return
        val nextRunner = when (target) {
            is WorkspaceTarget.BuiltIn -> when (val current = snapshot.settings.runner.providerConfig) {
                is AgentProviderConfig.Responses -> current
                is AgentProviderConfig.Acp -> buildDefaultResponsesRunner(null, null) ?: return
            }
            is WorkspaceTarget.AcpClient -> when (val current = snapshot.settings.runner.providerConfig) {
                is AgentProviderConfig.Acp -> if (current.clientConfigId == target.clientConfigId) {
                    current
                } else {
                    val client = dependencies.acpClients?.value?.firstOrNull { it.id == target.clientConfigId }
                    AgentProviderConfig.Acp(
                        clientConfigId = target.clientConfigId,
                        configOverrides = client?.defaults.orEmpty(),
                    )
                }
                is AgentProviderConfig.Responses -> {
                    val client = dependencies.acpClients?.value?.firstOrNull { it.id == target.clientConfigId }
                    AgentProviderConfig.Acp(
                        clientConfigId = target.clientConfigId,
                        configOverrides = client?.defaults.orEmpty(),
                    )
                }
            }
        }
        enqueueReconfigure(snapshot, target.environmentId, workingDirectory, nextRunner)
    }

    private fun selectWorkingDirectory(expected: SessionWorkingDirectoryPicker, workingDirectory: String): Boolean {
        if (!dismissWorkingDirectoryPicker(expected)) return false
        val snapshot = currentWritable(expected.expectedRevision) ?: return true
        val nextRunner = when (val runner = snapshot.settings.runner.providerConfig) {
            is AgentProviderConfig.Acp -> runner
            is AgentProviderConfig.Responses -> runner
        }
        enqueueReconfigure(snapshot, snapshot.settings.cwd.environmentId, workingDirectory, nextRunner)
        return true
    }

    override fun dismissWorkingDirectoryPicker(expected: SessionWorkingDirectoryPicker): Boolean {
        if (!mutableDirectoryPicker.compareAndSet(expected, null)) return false
        expected.selection.close()
        return true
    }

    override fun requestRename(expectedRevision: Long) {
        val snapshot = currentExpected(expectedRevision) ?: return
        if (!snapshot.canRenameSession) return
        lateinit var handle: SessionSettingsRename
        handle = SessionSettingsRename(
            expectedRevision,
            createSessionRenameViewModel(snapshot.sessionName, SessionRenameDependencies { name ->
                // A delayed invocation from a disposed/replaced child cannot gain target authority.
                if (mutableRename.value === handle) renameSession(expectedRevision, name)
            }),
        )
        hidePage()
        mutableRename.value = handle
    }

    override fun dismissRename(expected: SessionSettingsRename): Boolean {
        if (!mutableRename.compareAndSet(expected, null)) return false
        expected.viewModel.close()
        return true
    }

    private fun renameSession(expectedRevision: Long, sessionName: String) {
        val normalized = sessionName.trim()
        val snapshot = currentExpected(expectedRevision) ?: return
        if (normalized.isEmpty() || !snapshot.canRenameSession) return
        commands.trySend(Command(snapshot.settings.cwd.path) {
            source.tryRenameSession(expectedRevision, normalized)
        })
    }

    override fun dismissReconfigureError() {
        if (active) reconfigureError.value = null
    }

    override fun hidePage() {
        mutableDirectoryPicker.value?.let(::dismissWorkingDirectoryPicker)
        mutableRename.value?.let(::dismissRename)
        reconfigureError.value = null
    }

    override fun close() {
        if (closed) return
        closed = true
        hidePage()
        commands.cancel()
        owner.cancel()
        source.close()
        mutableState.value = SessionSettingsState.Unavailable
    }
}

private fun ReconfigureAgentExecutionResult.Rejected.formatMessage(): String =
    message?.takeIf(String::isNotBlank) ?: when (reason) {
        ReconfigureAgentExecutionRejection.BaselineMismatch -> "Session changed concurrently. Please retry."
        ReconfigureAgentExecutionRejection.AgentBusy -> "Cannot reconfigure while a turn is running."
        ReconfigureAgentExecutionRejection.PendingAskUnanswered -> "Answer pending questions before reconfiguring."
        ReconfigureAgentExecutionRejection.InvalidPath -> "Invalid working directory path."
        ReconfigureAgentExecutionRejection.NotDirectory -> "Selected path is not a directory."
        ReconfigureAgentExecutionRejection.DirectoryUnavailable -> "Selected directory is unavailable."
        ReconfigureAgentExecutionRejection.UnknownEnvironment -> "Selected execution environment was not found."
        ReconfigureAgentExecutionRejection.EnvironmentOffline -> "Selected execution environment is offline."
        ReconfigureAgentExecutionRejection.EnvironmentRevoked -> "Selected execution environment has been revoked."
        ReconfigureAgentExecutionRejection.ProviderUnavailable -> "Selected provider is unavailable."
        ReconfigureAgentExecutionRejection.AcpClientUnavailable -> "Selected ACP client is unavailable."
        ReconfigureAgentExecutionRejection.AcpEnvironmentMismatch -> "ACP client does not match the selected environment."
        ReconfigureAgentExecutionRejection.CompactionFailed -> "Could not compact context for runner handoff."
        ReconfigureAgentExecutionRejection.Unsupported -> "Execution reconfiguration is unsupported."
    }

private val logger by lazy { KotlinLogging.logger {} }
