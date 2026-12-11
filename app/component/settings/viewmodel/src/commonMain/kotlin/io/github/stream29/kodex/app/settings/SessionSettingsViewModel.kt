package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.runtimeconfiguration.acpOptionMetadata
import io.github.stream29.kodex.app.runtimeconfiguration.configurationMessage
import io.github.stream29.kodex.app.runtimeconfiguration.configurationPendingLabel
import io.github.stream29.kodex.app.runtimeconfiguration.resolveAcpOptionValue
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.selects.select
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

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
    private var configurationResult: RuntimeConfigurationResult? = null
    private class WorkspaceDraft(var revision: Long, val cwd: AgentCwd)
    private var workspaceDraft: WorkspaceDraft? = null
    private class ConfigurationAttempt(
        val id: String,
        val draft: WorkspaceDraft?,
    ) {
        val admitted = MutableStateFlow(false)
        val rejection = CompletableDeferred<TurnError>()
        var observer: Job? = null
    }
    private val configurations = mutableMapOf<String, ConfigurationAttempt>()
    private var feedbackCommandId: String? = null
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
                source.controlsSnapshot,
            ) { _, _, _, _, _ -> Unit }.collect {
                if (active) refresh()
            }
        }
        // The live error subscription has no replay. Start it before admitting any command.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.turnErrors.collect { error -> configurations[error.commandId]?.rejection?.complete(error) }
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
        if (snapshot == null) {
            resetConfigurationTracking()
            workspaceDraft = null
        } else {
            workspaceDraft?.let { draft ->
                if (configurations.values.any { it.draft === draft }) {
                    // Unrelated settings/options may advance the revision while a command is in flight.
                    draft.revision = snapshot.revision
                } else if (draft.revision != snapshot.revision || !snapshot.editable) {
                    workspaceDraft = null
                }
            }
        }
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
            val queued = source.controlsSnapshot.value?.commands?.any { it is TurnControl.ReconfigureExecution } == true
            val snapshot = data.snapshot.copy(executionConfigurationQueued = queued)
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
                reconfigureError = configurationResult?.takeUnless { it == RuntimeConfigurationResult.Applied }?.configurationMessage(),
                pendingCwd = pendingCwd,
                pendingConfigurationLabel = configurationPendingLabel(queued, configurations.isNotEmpty()),
                acpClientName = client?.name,
                reconfigureConfirmed = configurationResult == RuntimeConfigurationResult.Applied,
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
        if (runner.model == model || draftFor(snapshot) != null) return
        enqueueConfiguration(snapshot, ExecutionConfigurationIntent.Patch.Model(model)) {
            (settings.runner.providerConfig as? AgentProviderConfig.Responses)?.model == model
        }
    }

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner as? AgentRunnerSettings.Responses ?: return
        if (runner.providerConfig.reasoningEffort == reasoningEffort || draftFor(snapshot) != null) return
        enqueueConfiguration(snapshot, ExecutionConfigurationIntent.Patch.ReasoningOptions(runner.reasoning.copy(effort = reasoningEffort))) {
            (settings.runner.providerConfig as? AgentProviderConfig.Responses)?.reasoningEffort == reasoningEffort
        }
    }

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) {
        val snapshot = currentWritable(expectedRevision) ?: return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return
        if (runner.serviceTier == serviceTier || draftFor(snapshot) != null) return
        enqueueConfiguration(snapshot, ExecutionConfigurationIntent.Patch.Tier(serviceTier)) {
            (settings.runner.providerConfig as? AgentProviderConfig.Responses)?.serviceTier == serviceTier
        }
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
        if (draft != null && configurations.values.any { it.draft === draft }) return
        if (draft == null && provider == snapshot.settings.runner.providerConfig) return
        enqueueReconfigure(snapshot, draft?.cwd ?: snapshot.settings.cwd, provider, draft)
    }

    override fun updateAcpConfigOption(expectedRevision: Long, optionId: String, value: String) {
        val trimmedOption = optionId.trim()
        if (trimmedOption.isEmpty()) return
        val snapshot = currentWritable(expectedRevision) ?: return
        if (draftFor(snapshot) != null) return
        val runner = snapshot.settings.runner.providerConfig as? AgentProviderConfig.Acp ?: return
        fun SessionSettingsSnapshot.matchesOption(): Boolean {
            val current = settings.runner.providerConfig as? AgentProviderConfig.Acp ?: return false
            if (current.clientConfigId != runner.clientConfigId || settings.cwd.environmentId != snapshot.settings.cwd.environmentId) return false
            return current.configOverrides[trimmedOption] == value ||
                liveAcpConfigOptions.any { it.id == trimmedOption && it.currentValue == value }
        }
        if (snapshot.matchesOption()) return
        enqueueConfiguration(snapshot, ExecutionConfigurationIntent.Patch.AcpOption(trimmedOption, value)) { matchesOption() }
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
        if (targetCwd == snapshot.settings.cwd && targetProvider == snapshot.settings.runner.providerConfig) return
        val runnerTarget = when (targetProvider) {
            is AgentProviderConfig.Responses -> {
                val current = (snapshot.settings.runner as? AgentRunnerSettings.Responses)
                    ?.copy(providerConfig = targetProvider) ?: AgentRunnerSettings.Responses(targetProvider)
                ExecutionRunnerTarget.Responses(
                    targetProvider.model, targetProvider.providerId, current.reasoning, targetProvider.serviceTier,
                    current.toolChoice, current.parallelToolCalls, current.include, current.text, current.promptCacheKey,
                )
            }
            is AgentProviderConfig.Acp -> ExecutionRunnerTarget.Acp(targetProvider.clientConfigId, targetProvider.configOverrides)
        }
        enqueueConfiguration(snapshot, ExecutionConfigurationIntent.Target(targetCwd, runnerTarget), draft) {
            settings.cwd == targetCwd && settings.runner.providerConfig == targetProvider
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private fun enqueueConfiguration(
        snapshot: SessionSettingsSnapshot,
        intent: ExecutionConfigurationIntent,
        draft: WorkspaceDraft? = null,
        matches: SessionSettingsSnapshot.() -> Boolean,
    ) {
        val attempt = ConfigurationAttempt(Uuid.generateV7().toString(), draft)
        configurations[attempt.id] = attempt
        feedbackCommandId = attempt.id
        configurationResult = null
        val sent = commands.trySend(Command(snapshot.settings.cwd.path) {
            if (configurations[attempt.id] !== attempt) return@Command
            if (currentWritable(snapshot.revision) == null) {
                finishConfiguration(attempt, baselineMismatch())
                return@Command
            }
            attempt.observer = scope.launch(start = CoroutineStart.UNDISPATCHED) { observeConfiguration(attempt, matches) }
            try {
                val receipt = source.submitExecutionConfiguration(snapshot.revision, attempt.id, intent)
                if (receipt == null) {
                    finishConfiguration(attempt, baselineMismatch())
                } else {
                    check(receipt.commandId == attempt.id) { "Configuration admission ID did not match the request." }
                    attempt.admitted.value = true
                }
            } catch (failure: Throwable) {
                finishConfiguration(attempt, null)
                throw failure
            }
        })
        if (sent.isFailure) finishConfiguration(attempt, null)
        if (active) refresh()
    }

    private fun baselineMismatch(): RuntimeConfigurationResult.Rejected {
        val reason = ReconfigureAgentExecutionRejection.BaselineMismatch
        return RuntimeConfigurationResult.Rejected(ReconfigureAgentExecutionResult.Rejected(reason), reason.configurationMessage())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observeConfiguration(
        attempt: ConfigurationAttempt,
        matches: SessionSettingsSnapshot.() -> Boolean,
    ) {
        val result = coroutineScope {
            val baselineVersion = source.controlsSnapshot.value?.version
            var observedInQueue = false
            var resubscribed = baselineVersion == null
            val observed = async(start = CoroutineStart.UNDISPATCHED) {
                combine(source.state, source.controlsSnapshot, attempt.admitted) { state, controls, admitted ->
                    val snapshot = (state as? SessionSettingsDataState.Available)?.snapshot
                    val queued = controls?.commands?.any { it.commandId == attempt.id } == true
                    observedInQueue = observedInQueue || queued
                    resubscribed = resubscribed || controls == null
                    when {
                        snapshot == null -> Evidence.Unavailable
                        !admitted || controls == null -> Evidence.Waiting
                        snapshot.matches() -> Evidence.Applied
                        queued -> Evidence.Waiting
                        observedInQueue || resubscribed -> Evidence.Dequeued
                        // Enqueue and claim each advance the version; StateFlow may conflate the intermediate queue.
                        baselineVersion != null && (controls.version < baselineVersion || controls.version - baselineVersion >= 2) -> Evidence.Dequeued
                        else -> Evidence.Waiting
                    }
                }.distinctUntilChanged().transformLatest {
                    when (it) {
                        Evidence.Waiting -> Unit
                        Evidence.Unavailable -> emit(RuntimeConfigurationResult.Closed)
                        Evidence.Applied -> emit(RuntimeConfigurationResult.Applied)
                        Evidence.Dequeued -> {
                            // Claim precedes execution, and Settings and TurnErrors reach the client independently.
                            delay(2.seconds)
                            emit(RuntimeConfigurationResult.OutcomeUnknown(attempt.id))
                        }
                    }
                }.first()
            }
            try {
                select {
                    attempt.rejection.onAwait { RuntimeConfigurationResult.TurnRejected(it) }
                    observed.onAwait { it }
                }
            } finally {
                observed.cancel()
            }
        }
        attempt.observer = null
        finishConfiguration(attempt, result.takeUnless { it == RuntimeConfigurationResult.Closed })
    }

    private fun finishConfiguration(attempt: ConfigurationAttempt, result: RuntimeConfigurationResult?) {
        if (configurations.remove(attempt.id) !== attempt) return
        attempt.observer?.cancel()
        if (workspaceDraft != null && workspaceDraft === attempt.draft) {
            if (result == RuntimeConfigurationResult.Applied) workspaceDraft = null
            else (source.state.value as? SessionSettingsDataState.Available)?.snapshot?.let {
                workspaceDraft?.revision = it.revision
            }
        }
        if (feedbackCommandId == attempt.id) configurationResult = result
        if (active) refresh()
    }

    private fun resetConfigurationTracking() {
        configurations.values.forEach { it.observer?.cancel() }
        configurations.clear()
        feedbackCommandId = null
        configurationResult = null
    }

    private enum class Evidence { Waiting, Unavailable, Applied, Dequeued }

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
            configurationResult = null
            feedbackCommandId = null
            refresh()
        } else {
            workspaceDraft = null
            configurationResult = null
            feedbackCommandId = null
            refresh()
            if (target != snapshot.settings.cwd) {
                if (target.environmentId == snapshot.settings.cwd.environmentId) {
                    enqueueConfiguration(snapshot, ExecutionConfigurationIntent.Patch.WorkingDirectory(target.path)) {
                        settings.cwd == target
                    }
                } else {
                    enqueueReconfigure(snapshot, target, provider)
                }
            }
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
        if (active && configurationResult != RuntimeConfigurationResult.Applied) {
            configurationResult = null
            refresh()
        }
    }

    private fun dismissChildren() {
        mutableDirectoryPicker.value?.let(::dismissWorkingDirectoryPicker)
        mutableRename.value?.let(::dismissRename)
    }

    override fun hidePage() {
        dismissChildren()
        workspaceDraft = null
        feedbackCommandId = null
        configurationResult = null
        if (active) refresh()
    }

    override fun close() {
        if (closed) return
        closed = true
        hidePage()
        resetConfigurationTracking()
        commands.cancel()
        owner.cancel()
        source.close()
        mutableState.value = SessionSettingsState.Unavailable
    }
}

private val logger by lazy { KotlinLogging.logger {} }
