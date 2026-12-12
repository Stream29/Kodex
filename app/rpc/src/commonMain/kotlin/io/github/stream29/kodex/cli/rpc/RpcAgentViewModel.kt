package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDependencies
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.configurationMessage
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.app.session.contract.SelectProviderToSend
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.cli.agent.createHistoryIndexViewModel
import io.github.stream29.kodex.cli.agent.createRequestUserInputViewModel
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.HistoryStreamingSource
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val unloadedAcpClients: StateFlow<List<AcpClientConfig>?> = MutableStateFlow<List<AcpClientConfig>?>(null).asStateFlow()

internal fun createRpcAgentViewModel(
    binding: RpcSessionBinding,
    scope: CoroutineScope,
    reportUnhandledError: (Throwable) -> Unit,
    environmentId: StateFlow<String> = defaultAgentEnvironmentIdState(),
    environments: StateFlow<List<EnvironmentDescriptor>> = defaultSessionCatalogEnvironmentsState(),
    providerCatalog: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    acpClients: StateFlow<List<AcpClientConfig>?> = unloadedAcpClients,
): RpcAgentViewModel = RpcAgentViewModel(
    binding = binding,
    scope = scope,
    reportUnhandledError = reportUnhandledError,
    environmentId = environmentId,
    environments = environments,
    providerCatalog = providerCatalog,
    acpClients = acpClients,
)

/** Original Agent behavior and children share one disposable, binding-scoped owner. */
internal class RpcAgentViewModel(
    internal val binding: RpcSessionBinding,
    scope: CoroutineScope,
    private val reportUnhandledError: (Throwable) -> Unit,
    override val environmentId: StateFlow<String> = defaultAgentEnvironmentIdState(),
    private val environments: StateFlow<List<EnvironmentDescriptor>> = defaultSessionCatalogEnvironmentsState(),
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    internal val acpClients: StateFlow<List<AcpClientConfig>?> = unloadedAcpClients,
) : AgentViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val local = CoroutineScope(scope.coroutineContext + owner)
    private data class PendingWorkspace(
        val target: AgentCwd,
        val baselineSettingsCwd: AgentCwd,
        val baselineProvider: AgentProviderConfig,
    )
    private val pending = MutableStateFlow<PendingWorkspace?>(null)
    override val pendingWorkspace = pending.projectState { it?.target }
    override val settings = binding.settings
    override val environment: StateFlow<EnvironmentDescriptor?> =
        combine(pendingWorkspace, settings, environments) { staged, current, list ->
            val id = (staged ?: current.cwd).environmentId
            list.firstOrNull { it.environmentId.value == id }
        }.stateIn(
            local,
            SharingStarted.Eagerly,
            environments.value.firstOrNull { it.environmentId.value == settings.value.cwd.environmentId },
        )

    override fun cancelPendingWorkspace() {
        pending.value = null
    }

    private val executionMutex = Mutex()
    internal val onlineAcpClients: StateFlow<List<AcpClientConfig>> =
        combine(acpClients, environments, ::projectAcpClients)
            .stateIn(local, SharingStarted.Eagerly, projectAcpClients(acpClients.value, environments.value))

    private fun validPending(): PendingWorkspace? {
        val staged = pending.value ?: return null
        val current = settings.value
        if (current.cwd == staged.baselineSettingsCwd &&
            current.runner.providerConfig == staged.baselineProvider) return staged
        pending.compareAndSet(staged, null)
        return null
    }
    override val models: StateFlow<List<ModelInfo>> = combine(settings, providerCatalog, ::boundModels)
        .stateIn(local, SharingStarted.Eagerly, boundModels(settings.value, providerCatalog.value))
    override val state = binding.state
    override val turnState = binding.turnState
    override val head = binding.head
    override val timelineCommandInProgress = binding.timelineControls.inProgress
    override val pendingSteer = binding.pendingSteer
    override val coreSync = binding.coreSync
    private val coreReady = coreSync.projectState { it == AgentCoreSyncState.Ready }
    override val llmRequestMeta: StateFlow<LlmRequestMeta?> = binding.llmRequestMeta
    override val acpConfigOptions: StateFlow<List<AcpConfigOption>> = binding.acpConfigOptions
    override val executionUnavailable: StateFlow<ExecutionUnavailableReason?> =
        combine(settings, providerCatalog, acpClients) { current, catalogs, clients ->
            computeExecutionUnavailable(current.runner.providerConfig, catalogs, clients)
        }.stateIn(
            local,
            SharingStarted.Eagerly,
            computeExecutionUnavailable(settings.value.runner.providerConfig, providerCatalog.value, acpClients.value),
        )
    override val runtimeConfiguration = createBoundRuntimeConfigurationViewModel(this, local, ::report)
    override val tokenCount: StateFlow<Long?> = binding.tokenCount.projectState { it?.totalTokens }
    override val latestResponseTpsSample = binding.latestResponseTpsSample
    private val canRevertAndFork: StateFlow<Boolean> = MutableStateFlow(true)
    private val mutableLifecycle = MutableStateFlow<AgentLifecycleState>(AgentLifecycleState.Open)
    override val lifecycle = mutableLifecycle.asStateFlow()
    override val composer: ComposerViewModel = createRpcComposerViewModel(
        binding = binding,
        ownerScope = local,
        sendBlocked = pending.projectState { it != null },
        submitContent = { request ->
            owner.ensureActive()
            check(validPending() == null) { SelectProviderToSend }
            binding.admitSubmit(request)
        },
        failureReporter = ComposerFailureReporter { _, failure ->
            // Retain the failed draft, but report through the Application's local Hook outlet.
            if (owner.isActive) report(failure.cause ?: IllegalStateException(failure.message))
        },
    )
    private val mutableHistoryAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
    override val historyAction: StateFlow<AgentHistoryActionState> = mutableHistoryAction.asStateFlow()
    private var nextHistoryRequest = 1L
    private val mutableShells = MutableStateFlow<Map<Int, AgentShellSession>>(emptyMap())
    override val shellSessions: AgentShellSessionRegistry = object : AgentShellSessionRegistry {
        override val activeSessions: StateFlow<Map<Int, AgentShellSession>> = mutableShells.asStateFlow()
        override val loadState: StateFlow<AgentShellSessionsLoadState> = binding.environmentTerminalsLoadState
    }
    override val history: AgentHistoryViewModel = createAgentHistoryViewModel(
        AgentHistorySource(
            storage = binding.storage,
            latestIndex = binding.latestIndex,
            head = head,
            recoverySignal = binding.recoveryEpoch,
            coreReady = coreReady,
            isRetryableFailure = Throwable::isRetryableRpcRead,
            streaming = HistoryStreamingSource(
                turnState,
                reportFailure = {
                    if (owner.isActive && !(it.isRetryableRpcRead() && !coreReady.value)) report(it)
                },
                isRetiredStreamFailure = {
                    it.businessErrorCode == io.github.stream29.kodex.backend.http.BusinessErrorCode.STREAM_NOT_CURRENT
                },
                observe = binding::observeStreamingContent,
            ),
        ),
        CoroutineScope(local.coroutineContext + Job(owner)),
        binding.running,
        canRevertAndFork = canRevertAndFork,
    )
    override val historyIndex: HistoryIndexViewModel = createHistoryIndexViewModel(
        dependencies = object : HistoryIndexDependencies {
            override val storage = binding.storage
            override val latestIndex = binding.latestIndex
            override val head = this@RpcAgentViewModel.head
            override val recoverySignal = binding.recoveryEpoch
            override val coreReady = this@RpcAgentViewModel.coreReady
            override val isRetryableFailure = Throwable::isRetryableRpcRead
            override val cacheNonce = null
            override val externalWrite: StateFlow<Boolean> = notExternallyWriting
            override val canRevertAndFork: StateFlow<Boolean> = this@RpcAgentViewModel.canRevertAndFork
            override fun requestScrollToStorageIndex(index: Int) {
                binding.ensureActive()
                history.requestScrollToStorageIndex(index)
            }
            override fun requestScrollToStorageRow(index: Int, ordinal: Int) {
                binding.ensureActive()
                history.requestScrollToRow(HistoryRowKey(index, ordinal))
            }
        },
        ownerScope = local,
    )
    override val requestUserInput: RequestUserInputViewModel = createRequestUserInputViewModel(
        dependencies = object : RequestUserInputDependencies {
            override val askUserUpdates = binding.askUserUpdates
            override val turnErrors = binding.turnErrors
            override suspend fun submitAnswer(askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer) =
                binding.admitAskUserAnswer(askId, request)
        },
        ownerScope = local,
    )

    init {
        owner.invokeOnCompletion {
            pending.value = null
            mutableLifecycle.value = AgentLifecycleState.Closed
            runtimeConfiguration.close()
            composer.close()
            history.close()
            historyIndex.close(); requestUserInput.close()
        }
        updateShells(binding.environmentTerminals.value)
        local.launch {
            binding.environmentTerminals.collect(::updateShells)
        }
        local.launch {
            settings.collect { validPending() }
        }
    }

    private fun updateShells(snapshot: Map<Int, EnvironmentTerminalSummary>) {
        val previous = mutableShells.value
        mutableShells.value = snapshot.mapValues { (id, summary) ->
            val exitCodeValue = if (summary.status == EnvironmentTerminalStatus.Exited) (summary.exitCode ?: 0) else null
            val completedValue = summary.status != EnvironmentTerminalStatus.Running
            val handle = (previous[id] as? ShellView)
                ?.takeIf { it.ref == summary.ref }
                ?: ShellView(id, summary.toSpawnTerminalArguments(), summary.ref, exitCodeValue, completedValue)
            handle.observedExit.value = exitCodeValue
            handle.observedCompleted.value = completedValue
            handle
        }
    }

    override fun resume() {
        if (turnState.value != TurnState.NotActive || binding.controls.value.commands.any { it is TurnControl.Resume }) return
        operate { binding.resume() }
    }
    override fun cancel(): Unit = operate { binding.stop() }
    override fun forceCompact() {
        if (state.value == AgentStateSnapshot.Compacted || timelineCommandInProgress.value) return
        command(start = CoroutineStart.UNDISPATCHED) { binding.timelineControls.compact() }
    }

    override fun clearPending() {
        if (timelineCommandInProgress.value) return
        command(start = CoroutineStart.UNDISPATCHED) { binding.timelineControls.clearPending() }
    }

    override fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long): Long {
        validateHistory(untilExclusive, expectedGeneration)
        check(nextHistoryRequest < Long.MAX_VALUE)
        val request = nextHistoryRequest++
        mutableHistoryAction.value = AgentHistoryActionState.ConfirmRevert(request, untilExclusive, expectedGeneration)
        return request
    }

    override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long): AgentId {
        validateHistory(untilExclusive, expectedGeneration)
        return binding.forkHistory(untilExclusive, expectedGeneration)
    }

    override fun dismissHistoryRevert(requestId: Long) {
        val current = mutableHistoryAction.value as? AgentHistoryActionState.ConfirmRevert ?: return
        if (current.requestId == requestId) mutableHistoryAction.compareAndSet(current, AgentHistoryActionState.None)
    }

    override fun confirmHistoryRevert(requestId: Long): Unit = command { confirmCapturedHistoryRevert(requestId) }

    private suspend fun confirmCapturedHistoryRevert(requestId: Long) {
        val captured = mutableHistoryAction.value as? AgentHistoryActionState.ConfirmRevert
            ?: error("No history confirmation is pending.")
        require(captured.requestId == requestId) { "History confirmation is stale." }
        validateHistory(captured.untilExclusive, captured.expectedGeneration)
        check(mutableHistoryAction.compareAndSet(captured, AgentHistoryActionState.None))
        revertHistory(captured.untilExclusive, captured.expectedGeneration)
    }

    private fun validateHistory(untilExclusive: Int, generation: Long) {
        owner.ensureActive()
        binding.ensureActive()
        binding.commandEpoch()
        check(turnState.value == TurnState.NotActive) { "The Agent is running." }
        val current = head.value
        val expected = RevertClock(generation)
        if (current.revertClock != expected) throw RevertClockMismatchException(expected, current.revertClock)
        require(untilExclusive > 0 && untilExclusive.toLong() <= current.headIndex.toLong() + 1)
    }

    private fun operate(requiresCore: Boolean = true, action: suspend () -> Unit) {
        if (!owner.isActive) return
        binding.ensureActive()
        command(requiresCore, action = action)
    }

    private fun report(error: Throwable) {
        if (!owner.isActive || error is CancellationException || error is AgentRunFailureReported) return
        reportUnhandledError(error)
    }

    private fun command(
        requiresCore: Boolean = true,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        action: suspend () -> Unit,
    ) {
        if (!owner.isActive) return
        val epoch = try {
            if (requiresCore) binding.commandEpoch() else null
        } catch (failure: IllegalStateException) {
            report(failure)
            return
        }
        local.launch(start = start) {
            try {
                if (requiresCore) binding.ensureCommandEpoch(epoch)
                action()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                report(error)
            }
        }
    }

    private suspend fun <F> edit(
        select: (KodexAgentSettings) -> F,
        replace: (KodexAgentSettings) -> KodexAgentSettings,
    ) {
        owner.ensureActive()
        binding.ensureActive()
        val epoch = binding.commandEpoch()
        check(settings.editField(select(settings.value), select, replace) {
            owner.ensureActive(); binding.ensureActive(); binding.ensureCommandEpoch(epoch)
        }) { "The edited field changed. Review the latest value." }
    }

    private suspend fun reconfigureResponses(
        transform: (AgentProviderConfig.Responses) -> AgentProviderConfig.Responses,
    ) {
        val result = tryReconfigureResponses(transform)
        if (result is RuntimeConfigurationResult.Rejected) error(result.message)
    }

    private suspend fun tryReconfigureResponses(
        transform: (AgentProviderConfig.Responses) -> AgentProviderConfig.Responses,
    ): RuntimeConfigurationResult {
        return selectExecution(allowModelPatch = true) { current ->
            val currentResponses = current as? AgentProviderConfig.Responses
                ?: error("Select a Responses provider first.")
            transform(currentResponses)
        }
    }

    private suspend fun selectExecution(
        allowModelPatch: Boolean = false,
        target: (AgentProviderConfig) -> AgentProviderConfig,
    ): RuntimeConfigurationResult = executionMutex.withLock {
        owner.ensureActive()
        binding.commandEpoch()
        val current = settings.value
        val staged = validPending()
        val targetCwd = staged?.target ?: current.cwd
        val configuration = target(current.runner.providerConfig)
        if (staged == null && configuration is AgentProviderConfig.Responses &&
            configuration == current.runner.providerConfig
        ) return@withLock RuntimeConfigurationResult.Applied
        if (configuration is AgentProviderConfig.Acp) {
            check(projectAcpClients(acpClients.value, environments.value).any {
                it.id == configuration.clientConfigId && it.environmentId == targetCwd.environmentId && it.online
            }) { "Select an online ACP provider for this workspace." }
            val previous = current.runner.providerConfig as? AgentProviderConfig.Acp
            if (staged == null && targetCwd == current.cwd && previous?.clientConfigId == configuration.clientConfigId) {
                val changed = (previous.configOverrides.keys + configuration.configOverrides.keys).filter {
                    previous.configOverrides[it] != configuration.configOverrides[it]
                }.associateWith { configuration.configOverrides[it] }
                if (changed.isEmpty()) return@withLock RuntimeConfigurationResult.Applied
                val single = changed.entries.singleOrNull()
                val patch = if (single?.value != null) {
                    ExecutionConfigurationIntent.Patch.AcpOption(single.key, single.value)
                } else ExecutionConfigurationIntent.Patch.AcpOptions(changed)
                return@withLock applyExecutionPatch(patch, targetCwd)
            }
        }
        if (staged == null) {
            current.singleResponsesPatch(targetCwd, configuration, allowModelPatch)?.let {
                return@withLock applyExecutionPatch(it, targetCwd)
            }
        }
        when (val result = reconfigureExecutionResult(
            targetCwd = targetCwd,
            targetProviderConfig = configuration,
        )) {
            // The settings collector clears staging when the committed binding is published.
            is ReconfigureAgentExecutionResult.Updated -> RuntimeConfigurationResult.Applied
            is ReconfigureAgentExecutionResult.Rejected ->
                RuntimeConfigurationResult.Rejected(result, rejectionMessage(result, targetCwd.environmentId, targetCwd.path))
        }
    }

    internal suspend fun selectAcpConfiguration(clientId: String, overrides: Map<String, String>): RuntimeConfigurationResult =
        selectExecution { AgentProviderConfig.Acp(clientId, overrides) }

    internal suspend fun applyAcpConfigOption(configId: String, value: String): RuntimeConfigurationResult =
        executionMutex.withLock {
            owner.ensureActive()
            binding.ensureActive()
            val current = settings.value
            if (validPending() != null || current.runner !is AgentRunnerSettings.Acp) {
                val reason = ReconfigureAgentExecutionRejection.BaselineMismatch
                return@withLock RuntimeConfigurationResult.Rejected(
                    ReconfigureAgentExecutionResult.Rejected(reason), reason.configurationMessage(),
                )
            }
            applyExecutionPatch(ExecutionConfigurationIntent.Patch.AcpOption(configId, value), current.cwd)
        }

    private suspend fun applyExecutionPatch(
        patch: ExecutionConfigurationIntent.Patch,
        cwd: AgentCwd,
    ): RuntimeConfigurationResult = when (val result = binding.applyExecutionPatch(patch, checkOwner = owner::ensureActive)) {
        is ReconfigureAgentExecutionResult.Updated -> {
            owner.ensureActive()
            if (binding.latestIndex.value < result.commitIndex) {
                binding.latestIndex.first { it >= result.commitIndex }
            }
            RuntimeConfigurationResult.Applied
        }
        is ReconfigureAgentExecutionResult.Rejected ->
            RuntimeConfigurationResult.Rejected(result, rejectionMessage(result, cwd.environmentId, cwd.path))
    }

    override suspend fun updateModel(model: OpenAiModelId): Unit =
        reconfigureResponses { it.copy(model = model) }

    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit = executionMutex.withLock {
        owner.ensureActive()
        binding.commandEpoch()
        val current = settings.value.cwd
        if (workingDirectory == current.path) return@withLock
        updateWorkspaceThroughControl(
            ExecutionConfigurationIntent.Patch.WorkingDirectory(workingDirectory),
            current.copy(path = workingDirectory),
        )
    }

    override suspend fun reconfigureExecution(
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ): KodexAgentSettings = when (val result = reconfigureExecutionResult(targetCwd, targetProviderConfig)) {
        is ReconfigureAgentExecutionResult.Updated -> {
            val observed = binding.settings.value
            if (observed.cwd == result.workspace &&
                observed.runner == result.runner
            ) {
                observed
            } else {
                observed.copy(
                    cwd = result.workspace,
                    runner = result.runner,
                )
            }
        }
        is ReconfigureAgentExecutionResult.Rejected -> error(rejectionMessage(result, targetCwd.environmentId, targetCwd.path))
    }

    private suspend fun reconfigureExecutionResult(
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ): ReconfigureAgentExecutionResult {
        owner.ensureActive()
        binding.ensureActive()
        val request = ReconfigureAgentExecutionRequest(
            expectNonce = head.value.revertClock.value.toString(),
            targetCwd = targetCwd,
            targetProviderConfig = targetProviderConfig,
        )
        return awaitExecutionCommit(binding.reconfigureExecution(request))
    }

    private suspend fun awaitExecutionCommit(
        result: ReconfigureAgentExecutionResult,
    ): ReconfigureAgentExecutionResult {
        currentCoroutineContext().ensureActive()
        owner.ensureActive()
        binding.ensureActive()
        if (result is ReconfigureAgentExecutionResult.Updated && binding.latestIndex.value < result.commitIndex) {
            binding.latestIndex.first { it >= result.commitIndex }
        }
        return result
    }

    private fun rejectionMessage(
        result: ReconfigureAgentExecutionResult.Rejected,
        targetEnvironmentId: String,
        targetCwd: String,
    ): String {
        val displayName = environments.value
            .firstOrNull { it.environmentId.value == targetEnvironmentId }
            ?.displayName
            ?.takeIf(String::isNotBlank)
        val targetLabel = formatWorkspaceDirectory(displayName ?: UnknownEnvironmentLabel, targetCwd)
        result.message?.takeIf(String::isNotBlank)?.let { return it }
        val headline = result.reason.configurationMessage()
        return when (result.reason) {
            ReconfigureAgentExecutionRejection.InvalidPath,
            ReconfigureAgentExecutionRejection.NotDirectory,
            ReconfigureAgentExecutionRejection.DirectoryUnavailable -> "$headline $targetLabel"
            else -> headline
        }
    }

    override suspend fun updateWorkspace(
        expectedEnvironmentId: String,
        expectedWorkingDirectory: String,
        targetEnvironmentId: String,
        targetWorkingDirectory: String,
    ): AgentCwd = executionMutex.withLock {
        owner.ensureActive()
        binding.commandEpoch()
        val current = settings.value
        val observed = current.cwd
        val staged = validPending()
        val displayed = staged?.target ?: observed
        if (displayed.environmentId != expectedEnvironmentId || displayed.path != expectedWorkingDirectory) {
            error("The working directory changed. Open the picker again.")
        }
        val target = AgentCwd(targetEnvironmentId, targetWorkingDirectory)
        if (current.runner.providerConfig is AgentProviderConfig.Acp && target.environmentId != observed.environmentId) {
            pending.value = PendingWorkspace(target, observed, current.runner.providerConfig)
            return@withLock target
        }
        if (staged != null) pending.compareAndSet(staged, null)
        if (target == observed) return@withLock observed
        updateWorkspaceThroughControl(ExecutionConfigurationIntent.Patch.Workspace(target), target)
    }

    private suspend fun updateWorkspaceThroughControl(
        patch: ExecutionConfigurationIntent.Patch,
        target: AgentCwd,
    ): AgentCwd = when (val result = awaitExecutionCommit(
        binding.applyExecutionPatch(patch, checkOwner = owner::ensureActive),
    )) {
        is ReconfigureAgentExecutionResult.Updated -> result.workspace
        is ReconfigureAgentExecutionResult.Rejected -> error(rejectionMessage(result, target.environmentId, target.path))
    }

    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        reconfigureResponses { it.copy(reasoningEffort = reasoningEffort) }

    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        reconfigureResponses { it.copy(serviceTier = serviceTier) }

    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit =
        edit({ it.requestUserInputMode }, { it.copy(requestUserInputMode = mode) })

    override suspend fun updateModelConfiguration(
        model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier,
    ): Unit = reconfigureResponses {
        it.copy(model = model, reasoningEffort = reasoningEffort, serviceTier = serviceTier)
    }

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ) {
        val result = tryUpdateRuntimeModelConfiguration(providerId, model, reasoningEffort, serviceTier)
        if (result is RuntimeConfigurationResult.Rejected) error(result.message)
    }

    internal suspend fun tryUpdateRuntimeModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): RuntimeConfigurationResult = selectExecution { previous ->
        val id = providerId ?: (previous as? AgentProviderConfig.Responses)?.providerId
            ?: error("Select a Responses provider first.")
        AgentProviderConfig.Responses(id, model, reasoningEffort, serviceTier)
    }

    override suspend fun rename(name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotBlank()) { "Session name must not be blank." }
        owner.ensureActive()
        binding.ensureActive()
        binding.renameSession(trimmed)
    }

    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) {
        validateHistory(untilExclusive, expectedGeneration)
        binding.timelineControls.revert(untilExclusive, RevertClock(expectedGeneration))
    }

    override fun close() {
        pending.value = null
        runtimeConfiguration.close()
        owner.cancel()
    }

    private inner class ShellView(
        override val sessionId: Int,
        override val arguments: SpawnTerminalArguments,
        val ref: EnvironmentTerminalRef,
        initialExitCode: Int?,
        initialCompleted: Boolean,
    ) : AgentShellSession {
        val observedExit = MutableStateFlow(initialExitCode)
        val observedCompleted = MutableStateFlow(initialCompleted)
        override val exitCode: StateFlow<Int?> = observedExit.asStateFlow()
        override val completed: StateFlow<Boolean> = observedCompleted.asStateFlow()

        private fun isRegistered(): Boolean = mutableShells.value[sessionId] === this &&
            binding.environmentTerminals.value[sessionId]?.ref == ref

        private suspend fun requireRegistered() {
            currentCoroutineContext().ensureActive()
            owner.ensureActive()
            binding.ensureActive()
            if (!isRegistered()) throw ShellSessionNotRegistered()
        }

        override suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice {
            requireRegistered()
            val slice = try {
                binding.readEnvironmentTerminalOutput(ref, offset, limit)
            } catch (failure: BusinessCallException) {
                val code = (failure.failure as? BusinessCallFailure.Reported)?.error?.code
                if (code == io.github.stream29.kodex.backend.http.BusinessErrorCode.SHELL_NOT_REGISTERED) {
                    throw ShellSessionNotRegistered().also { it.addSuppressed(failure) }
                } else {
                    throw failure
                }
            }
            requireRegistered()
            return slice
        }

        override fun close() {
            if (!isRegistered() || completed.value) return
            operate(requiresCore = false) {
                if (isRegistered() && binding.environmentTerminals.value[sessionId]?.status == EnvironmentTerminalStatus.Running) {
                    try {
                        binding.killEnvironmentTerminal(ref)
                    } catch (_: ShellSessionNotRegistered) {
                        // A menu action raced with removal; never terminate the replacement.
                    } catch (failure: BusinessCallException) {
                        val code = (failure.failure as? BusinessCallFailure.Reported)?.error?.code
                        if (code != io.github.stream29.kodex.backend.http.BusinessErrorCode.SHELL_NOT_REGISTERED) throw failure
                    }
                }
            }
        }
    }
}

private val notExternallyWriting: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

private fun projectAcpClients(clients: List<AcpClientConfig>?, environments: List<EnvironmentDescriptor>): List<AcpClientConfig> =
    clients.orEmpty().map { client ->
        client.copy(online = client.online && environments.any {
            it.environmentId.value == client.environmentId && it.status == EnvironmentStatus.Online
        })
    }

private fun boundModels(settings: KodexAgentSettings, catalogs: List<ProviderCatalogEntry>): List<ModelInfo> {
    val provider = settings.runner.providerConfig as? AgentProviderConfig.Responses ?: return emptyList()
    return catalogs.firstOrNull {
        it.provider.id == provider.providerId && ProviderCapability.Llm in it.provider.capabilities
    }?.models.orEmpty()
}

private fun computeExecutionUnavailable(
    runner: AgentProviderConfig,
    catalogs: List<ProviderCatalogEntry>,
    acpClients: List<AcpClientConfig>?,
): ExecutionUnavailableReason? = when (runner) {
    is AgentProviderConfig.Responses -> {
        val providerId = runner.providerId
        val provider = catalogs.firstOrNull { it.provider.id == providerId }?.provider
        if (provider == null || ProviderCapability.Llm !in provider.capabilities) {
            ExecutionUnavailableReason.ProviderUnavailable(providerId)
        } else {
            null
        }
    }
    is AgentProviderConfig.Acp -> {
        if (acpClients != null && acpClients.none { it.id == runner.clientConfigId }) {
            ExecutionUnavailableReason.AcpClientUnavailable(runner.clientConfigId)
        } else {
            null
        }
    }
}

private fun EnvironmentTerminalSummary.toSpawnTerminalArguments(): SpawnTerminalArguments {
    val cleanName = buildString {
        for (ch in name.ifBlank { command }) {
            if (ch in '\u0000'..'\u001f' || ch in '\u007f'..'\u009f' || ch == '\u2028' || ch == '\u2029') append(' ')
            else append(ch)
        }
    }.trim().ifBlank { "Terminal" }
    return SpawnTerminalArguments(
        cmd = command.ifBlank { cleanName },
        name = cleanName,
        timeout = 0L,
        notifyOnExit = false,
        workdir = cwd,
        shell = this.shell,
    )
}
