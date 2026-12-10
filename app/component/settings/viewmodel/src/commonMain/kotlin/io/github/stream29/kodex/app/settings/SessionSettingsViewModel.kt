package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.runtimeconfiguration.acpOptionMetadata
import io.github.stream29.kodex.app.runtimeconfiguration.configurationMessage
import io.github.stream29.kodex.app.runtimeconfiguration.configurationPendingLabel
import io.github.stream29.kodex.app.runtimeconfiguration.resolveAcpOptionValue
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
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
    private class WorkspaceDraft(val revision: Long, val cwd: AgentCwd)
    private var workspaceDraft: WorkspaceDraft? = null
    private var submittingDraft: WorkspaceDraft? = null
    private var applyingConfiguration = 0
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
                if (active) refresh()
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

    private fun refresh() {
        val snapshot = (source.state.value as? SessionSettingsDataState.Available)?.snapshot
        if (workspaceDraft?.revision != snapshot?.revision || snapshot?.editable != true) workspaceDraft = null
        mutableState.value = project()
    }

    private fun draftFor(snapshot: SessionSettingsSnapshot): WorkspaceDraft? =
        workspaceDraft?.takeIf { it.revision == snapshot.revision && snapshot.editable }

    private fun acpProvidersFor(environmentId: String) = acpProvidersForEnvironment(
        environmentId, dependencies.acpClients?.value.orEmpty(), dependencies.environments?.value.orEmpty(),
    )

    private fun project(): SessionSettingsState = when (val data = source.state.value) {
        SessionSettingsDataState.Unavailable -> SessionSettingsState.Unavailable
        is SessionSettingsDataState.Available -> {
            val snapshot = data.snapshot
            val pendingCwd = draftFor(snapshot)?.cwd
            val runner = snapshot.settings.runner.providerConfig.takeIf { pendingCwd == null }
            val llmCatalogs = dependencies.providerCatalogs.value.llmCatalogs()
            val acpClients = acpProvidersFor((pendingCwd ?: snapshot.settings.cwd).environmentId)
            val modelOptions = (runner as? AgentProviderConfig.Responses)?.let { responses ->
                val selected = llmCatalogs.firstOrNull { it.provider.id == responses.providerId }
                (selected?.models.orEmpty().map { it.slug } + responses.model).distinct()
            }.orEmpty()
            val acpRunner = (snapshot.settings.runner as? AgentRunnerSettings.Acp)?.takeIf { runner != null }
            val client = acpClients.firstOrNull { it.id == acpRunner?.providerConfig?.clientConfigId }
            val configOptions = acpRunner?.let { acp ->
                val live = snapshot.liveAcpConfigOptions
                acpOptionMetadata(client?.cachedConfigOptions.orEmpty(), acp.lastKnownConfigOptions, live)
                    .filter { it.type == "select" && it.options.isNotEmpty() }
                    .map { option ->
                        option.copy(currentValue = resolveAcpOptionValue(
                            option, acp.providerConfig.configOverrides, client?.defaults.orEmpty(), acp.lastKnownConfigOptions, live,
                        ))
                    }
            }.orEmpty()
            SessionSettingsState.Available(
                snapshot = snapshot,
                providerOptions = llmCatalogs.map { it.provider },
                modelOptions = modelOptions,
                acpClientOptions = acpClients,
                acpConfigOptions = configOptions,
                environmentOptions = dependencies.environments?.value.orEmpty(),
                reconfigureError = reconfigureError.value,
                pendingCwd = pendingCwd,
                pendingConfigurationLabel = configurationPendingLabel(snapshot.executionConfigurationQueued, applyingConfiguration > 0),
                acpClientName = client?.name,
            )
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
        val id = providerId?.trim()?.takeIf(String::isNotEmpty) ?: return
        val target = dependencies.providerCatalogs.value.llmCatalogs().firstOrNull { it.provider.id == id } ?: return
        val current = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses
        val next = current?.copy(providerId = id, model = target.compatibleModel(current.model)) ?: run {
            val defaults = dependencies.defaultNewSessionSettings?.value?.providerConfig as? AgentProviderSelection.Responses
                ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
            defaults.copy(model = target.compatibleModel(defaults.model)).bind(id)
        }
        selectProvider(snapshot, next)
    }

    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        enqueueReconfigure(snapshot, snapshot.settings.cwd, runner.copy(model = model))
    }

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        enqueueReconfigure(
            snapshot,
            snapshot.settings.cwd,
            runner.copy(reasoningEffort = reasoningEffort),
        )
    }

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        enqueueReconfigure(
            snapshot,
            snapshot.settings.cwd,
            runner.copy(serviceTier = serviceTier),
        )
    }

    override fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?) {
        if (limit != null && limit <= 0L) return
        if (currentWritable(expectedRevision)?.settings?.runner is AgentRunnerSettings.Acp) return
        updateSettings(expectedRevision) { copy(autoCompactionTokenLimit = limit) }
    }

    override fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode) {
        updateSettings(expectedRevision) { copy(requestUserInputMode = mode) }
    }

    override fun selectAcpClient(expectedRevision: Long, clientConfigId: String) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val cwd = draftFor(snapshot)?.cwd ?: snapshot.settings.cwd
        val client = acpProvidersFor(cwd.environmentId).firstOrNull { it.id == clientConfigId && it.online } ?: return
        val current = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Acp
        selectProvider(snapshot, current?.takeIf { it.clientConfigId == client.id }
            ?: AgentProviderConfig.Acp(client.id, client.defaults))
    }

    private fun selectProvider(snapshot: SessionSettingsSnapshot, provider: AgentProviderConfig) {
        val draft = draftFor(snapshot)
        if (draft != null && submittingDraft === draft) return
        if (draft == null && provider == snapshot.settings.runner.providerConfig) return
        enqueueReconfigure(snapshot, draft?.cwd ?: snapshot.settings.cwd, provider, draft)
    }

    override fun updateAcpConfigOption(expectedRevision: Long, optionId: String, value: String) {
        val trimmedOption = optionId.trim()
        if (trimmedOption.isEmpty()) return
        val snapshot = currentWritable(expectedRevision) ?: return
        if (draftFor(snapshot) != null) return
        if (snapshot.settings.runner !is AgentRunnerSettings.Acp) return
        enqueueConfiguration(snapshot) { source.tryUpdateAcpConfigOption(snapshot.revision, trimmedOption, value) }
    }

    override fun reconfigureExecution(
        expectedRevision: Long,
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ) {
        val snapshot = currentWritable(expectedRevision) ?: return
        enqueueReconfigure(snapshot, targetCwd, targetProviderConfig)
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
        targetCwd: AgentCwd,
        targetProvider: AgentProviderConfig,
        draft: WorkspaceDraft? = null,
    ) {
        val request = ReconfigureAgentExecutionRequest(
            targetCwd = targetCwd,
            targetProviderConfig = targetProvider,
        )
        if (draft != null) submittingDraft = draft
        val queued = enqueueConfiguration(snapshot, draft) { source.tryReconfigureExecution(snapshot.revision, request) }
        if (!queued && draft != null && submittingDraft === draft) submittingDraft = null
    }

    private fun enqueueConfiguration(
        snapshot: SessionSettingsSnapshot,
        draft: WorkspaceDraft? = null,
        apply: suspend () -> ReconfigureAgentExecutionResult,
    ): Boolean {
        reconfigureError.value = null
        applyingConfiguration++
        refresh()
        val queued = commands.trySend(Command(snapshot.settings.cwd.path) {
            try {
                when (val result = apply()) {
                    is ReconfigureAgentExecutionResult.Updated -> {
                        if (draft != null && workspaceDraft === draft) workspaceDraft = null
                        if (active) {
                            reconfigureError.value = null
                            refresh()
                        }
                    }
                    is ReconfigureAgentExecutionResult.Rejected -> {
                        if (active && result.reason != ReconfigureAgentExecutionRejection.BaselineMismatch) {
                            reconfigureError.value = result.reason.configurationMessage()
                        }
                    }
                }
            } finally {
                if (draft != null && submittingDraft === draft) submittingDraft = null
                applyingConfiguration--
                if (active) refresh()
            }
        })
        if (queued.isFailure) {
            applyingConfiguration--
            if (active) refresh()
        }
        return queued.isSuccess
    }

    override fun requestWorkingDirectory(expectedRevision: Long) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val cwd = draftFor(snapshot)?.cwd ?: snapshot.settings.cwd
        val browser = dependencies.createDirectoryPicker(cwd.environmentId, cwd.path) ?: return
        val environments = dependencies.environments
        var opening = true
        lateinit var handle: SessionWorkingDirectoryPicker
        handle = SessionWorkingDirectoryPicker(
            expectedRevision,
            createWorkspaceDirectoryViewModel(
                initialEnvironmentId = cwd.environmentId,
                initialDirectory = cwd.path,
                environments = environments ?: MutableStateFlow(emptyList()),
                canChangeEnvironment = environments != null,
                createPicker = { path, environmentId ->
                    if (opening) {
                        opening = false
                        browser
                    } else {
                        checkNotNull(dependencies.createDirectoryPicker(environmentId, path)) {
                            "Directory browsing is unavailable for this environment."
                        }
                    }
                },
            ) { environmentId, path -> selectWorkingDirectory(handle, environmentId, path) },
        )
        dismissChildren()
        mutableDirectoryPicker.value = handle
    }

    private fun selectWorkingDirectory(
        expected: SessionWorkingDirectoryPicker,
        environmentId: String,
        workingDirectory: String,
    ) {
        if (!dismissWorkingDirectoryPicker(expected)) return
        val snapshot = currentWritable(expected.expectedRevision) ?: return
        val provider = snapshot.settings.runner.providerConfig
        val target = AgentCwd(environmentId, workingDirectory)
        if (provider is AgentProviderConfig.Acp && environmentId != snapshot.settings.cwd.environmentId) {
            if (draftFor(snapshot)?.cwd != target) workspaceDraft = WorkspaceDraft(snapshot.revision, target)
            reconfigureError.value = null
            refresh()
        } else {
            workspaceDraft = null
            reconfigureError.value = null
            refresh()
            if (target != snapshot.settings.cwd) enqueueReconfigure(snapshot, target, provider)
        }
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
        dismissChildren()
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

    private fun dismissChildren() {
        mutableDirectoryPicker.value?.let(::dismissWorkingDirectoryPicker)
        mutableRename.value?.let(::dismissRename)
    }

    override fun hidePage() {
        dismissChildren()
        workspaceDraft = null
        reconfigureError.value = null
        if (active) refresh()
    }

    override fun close() {
        if (closed) return
        closed = true
        hidePage()
        submittingDraft = null
        commands.cancel()
        owner.cancel()
        source.close()
        mutableState.value = SessionSettingsState.Unavailable
    }
}

private val logger by lazy { KotlinLogging.logger {} }
