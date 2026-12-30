package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.frontend.component.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminal
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminalRegistry
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminalsLoadState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlOutcomeUnknown
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalSessionsRetry
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerFailureReporter
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexDependencies
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.canEditHistory
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputDependencies
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.configurationMessage
import io.github.stream29.kodex.app.runtimeconfiguration.switchLocalAppliedMessage
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.runtimeconfiguration.hasOnlineAcpClient
import io.github.stream29.kodex.app.runtimeconfiguration.withWorkspaceOnlineStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SelectProviderToSend
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.LlmBlockReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent.createHistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.agent.createRequestUserInputViewModel
import io.github.stream29.kodex.frontend.component.history.viewmodel.AgentHistorySource
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryStreamingSource
import io.github.stream29.kodex.frontend.component.history.viewmodel.createAgentHistoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.CompactResultStatus
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.runningFold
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
    toastHost: FrontendToastHost? = null,
): RpcAgentViewModel = RpcAgentViewModel(
    binding = binding,
    scope = scope,
    reportUnhandledError = reportUnhandledError,
    environmentId = environmentId,
    environments = environments,
    providerCatalog = providerCatalog,
    acpClients = acpClients,
    toastHost = toastHost,
)

/** Original Agent behavior and children share one disposable, binding-scoped owner. */
internal class RpcAgentViewModel(
    internal val binding: RpcSessionBinding,
    scope: CoroutineScope,
    private val reportUnhandledError: (Throwable) -> Unit,
    override val environmentId: StateFlow<String> = defaultAgentEnvironmentIdState(),
    internal val environments: StateFlow<List<EnvironmentDescriptor>> = defaultSessionCatalogEnvironmentsState(),
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    internal val acpClients: StateFlow<List<AcpClientConfig>?> = unloadedAcpClients,
    private val toastHost: FrontendToastHost? = null,
) : AgentViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val local = CoroutineScope(scope.coroutineContext + owner)
    private data class PendingWorkspace(
        val target: AgentCwd,
        val baselineSettingsCwd: AgentCwd,
        val baselineProvider: RecordedLlmConfig,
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
        combine(acpClients, environments) { clients, envs ->
            clients.orEmpty().withWorkspaceOnlineStatus(envs)
        }.stateIn(local, SharingStarted.Eagerly, acpClients.value.orEmpty().withWorkspaceOnlineStatus(environments.value))

    private fun validPending(): PendingWorkspace? {
        val staged = pending.value ?: return null
        val current = settings.value
        if (current.cwd == staged.baselineSettingsCwd &&
            current.runner.providerConfig == staged.baselineProvider) return staged
        pending.compareAndSet(staged, null)
        return null
    }
    override val state = binding.state
    override val pendingSnapshotIndex = binding.pendingSnapshotIndex
    override val turnState = binding.turnState
    override val head = binding.head
    override val timelineCommandInProgress = binding.timelineControls.inProgress
    override val pendingSteer = binding.pendingSteer
    override val coreSync = binding.coreSync
    private val coreReady = coreSync.projectState { it == AgentCoreSyncState.Ready }
    override val llmRequestMeta: StateFlow<LlmRequestMeta?> = binding.llmRequestMeta
    override val acpConfigOptions: StateFlow<List<AcpConfigOption>> = binding.acpConfigOptions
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
    private data class TerminalRegistryState(
        val entries: Map<ScriptRunRef, TerminalView> = emptyMap(),
        val status: AgentTerminalsLoadState = AgentTerminalsLoadState.Loading,
    )

    private val terminalRegistry = combine(binding.terminalSnapshot, environments, ::Pair)
        .runningFold(TerminalRegistryState()) { previous, (snapshot, directory) ->
            TerminalRegistryState(projectTerminals(previous.entries, snapshot.sessions, directory), snapshot.status)
        }
        .stateIn(local, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), TerminalRegistryState())

    @OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)
    override val terminals: AgentTerminalRegistry = object : AgentTerminalRegistry {
        override val terminals: StateFlow<Map<ScriptRunRef, AgentTerminal>> = terminalRegistry.projectState { it.entries }
        override val loadState: StateFlow<AgentTerminalsLoadState> = object : TerminalSessionsRetry,
            StateFlow<AgentTerminalsLoadState> by terminalRegistry.projectState({ it.status }) {
            override fun retry(failure: AgentTerminalsLoadState.Failed) = binding.retryTerminals(failure)
        }
    }
    override val history: AgentHistoryViewModel = createAgentHistoryViewModel(
        AgentHistorySource(
            projection = binding.projection,
            recoverySignal = binding.recoveryEpoch,
            coreReady = coreReady,
            isRetryableFailure = Throwable::isRetryableRpcRead,
            streaming = HistoryStreamingSource(
                turnState,
                reportFailure = {
                    if (owner.isActive && !it.isRetryableRpcRead()) report(it)
                },
                isRetiredStreamFailure = {
                    it.businessErrorCode == BusinessErrorCode.STREAM_NOT_CURRENT
                },
                isStreamNotRetained = { it.businessErrorCode == BusinessErrorCode.STREAM_NOT_RETAINED },
                observe = binding::observeStreamingContent,
            ),
        ),
        CoroutineScope(local.coroutineContext + Job(owner)),
        binding.running,
        canRevertAndFork = canRevertAndFork,
    )
    override val historyIndex: HistoryIndexViewModel = createHistoryIndexViewModel(
        dependencies = object : HistoryIndexDependencies {
            override val projection = binding.projection
            override val recoverySignal = binding.recoveryEpoch
            override val coreReady = this@RpcAgentViewModel.coreReady
            override val isRetryableFailure = Throwable::isRetryableRpcRead
            override val canRevertAndFork: StateFlow<Boolean> = this@RpcAgentViewModel.canRevertAndFork
            override fun requestScrollToStorageIndex(index: Long) {
                binding.ensureActive()
                history.requestScrollToStorageIndex(index)
            }
            override fun requestScrollToStorageRow(index: Long, partIndex: Int) {
                binding.ensureActive()
                history.requestScrollToRow(HistoryRowKey(index, partIndex))
            }
        },
        ownerScope = local,
    )
    override val requestUserInput: RequestUserInputViewModel = createRequestUserInputViewModel(
        dependencies = object : RequestUserInputDependencies {
            override val askUserUpdates = binding.askUserTrackUpdates
            override suspend fun submitAnswer(askId: AskId, expectedRevertClock: RevertClock, response: RequestUserInputResponse) =
                binding.submitAskUserAnswer(askId, BusinessRequests.SubmitAnswer(expectedRevertClock, response))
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
        local.launch {
            settings.collect { validPending() }
        }
    }

    private fun projectTerminals(
        previous: Map<ScriptRunRef, TerminalView>,
        snapshot: Map<ScriptRunRef, EnvironmentTerminalSummary>,
        directory: List<EnvironmentDescriptor>,
    ): Map<ScriptRunRef, TerminalView> {
        val names = directory.associate { it.environmentId.value to it.displayName }
        return snapshot.mapValues { (id, summary) ->
            val displayName = names[summary.environmentId]?.takeIf(String::isNotBlank)
                ?: summary.environmentName.ifBlank { summary.environmentId }
            val handle = previous[id]?.takeIf { it.environmentId == summary.environmentId }
                ?: TerminalView(summary, displayName)
            handle.observedEnvironmentName.value = displayName
            handle.observedLifecycle.value = summary.lifecycle
            handle
        }
    }

    override fun resume() {
        if (turnState.value != TurnState.NotActive || binding.controls.value.commands.any { it is TurnControl.Resume }) return
        operate { binding.resume() }
    }
    override fun cancel() {
        if (!owner.isActive) return
        binding.ensureActive()
        val epoch = try {
            binding.commandEpoch()
        } catch (failure: IllegalStateException) {
            report(failure)
            return
        }
        val target = binding.captureStopTarget()
        if (target == null) {
            report(IllegalStateException("Nothing active or waiting to stop."))
            return
        }
        local.launch {
            try {
                binding.ensureCommandEpoch(epoch)
                when (binding.stop(target)) {
                    StopResult.Requested,
                    StopResult.AlreadyRequested,
                    StopResult.SettledParked,
                    -> Unit

                    StopResult.LeaseChanged ->
                        report(IllegalStateException("The running turn changed before Stop was applied."))

                    StopResult.TargetChanged ->
                        report(IllegalStateException("The waiting state changed before Stop was applied."))

                    StopResult.NoActiveLease ->
                        report(IllegalStateException("The running turn had already ended before Stop was applied."))

                    StopResult.NoActiveWork ->
                        report(IllegalStateException("Nothing active or waiting to stop."))
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                report(error)
            }
        }
    }
    override fun forceCompact(resume: Boolean?) {
        if (timelineCommandInProgress.value) return
        command(start = CoroutineStart.UNDISPATCHED) {
            val result = binding.timelineControls.compact(resume) ?: return@command
            when (result.status) {
                CompactResultStatus.Compacted -> Unit
                CompactResultStatus.Unchanged -> {
                    val reason = result.reason?.trim().takeUnless { it.isNullOrEmpty() } ?: "Nothing to compact."
                    toastHost?.show(
                        message = "Compaction unchanged: $reason",
                        severity = FrontendToastSeverity.Info,
                        key = "compact-unchanged:${result.commandId}",
                    )
                }
                CompactResultStatus.Superseded -> {
                    toastHost?.show(
                        message = "Compaction was superseded by a newer history generation (command ${result.commandId}).",
                        severity = FrontendToastSeverity.Warning,
                        key = "compact-superseded:${result.commandId}",
                    )
                }
                CompactResultStatus.Rejected -> {
                    val detail = result.reason?.trim().takeUnless { it.isNullOrEmpty() } ?: "No reason provided."
                    report(IllegalStateException("Compaction rejected: $detail (command ${result.commandId})"))
                }
                CompactResultStatus.Queued,
                CompactResultStatus.Unknown,
                -> report(AgentTimelineControlOutcomeUnknown(result.commandId))
            }
        }
    }

    override fun requestHistoryRevert(untilExclusive: Long, expectedGeneration: Long): Long {
        validateHistory(untilExclusive, expectedGeneration)
        check(nextHistoryRequest < Long.MAX_VALUE)
        val request = nextHistoryRequest++
        mutableHistoryAction.value = AgentHistoryActionState.ConfirmRevert(request, untilExclusive, expectedGeneration)
        return request
    }

    override suspend fun forkHistory(untilExclusive: Long, expectedGeneration: Long): AgentId {
        validateHistory(untilExclusive, expectedGeneration)
        return binding.forkHistory(untilExclusive, expectedGeneration)
    }

    override fun dismissHistoryRevert(requestId: Long) {
        val current = mutableHistoryAction.value as? AgentHistoryActionState.ConfirmRevert ?: return
        if (current.requestId == requestId) mutableHistoryAction.compareAndSet(current, AgentHistoryActionState.None)
    }

    override fun confirmHistoryRevert(requestId: Long, resume: Boolean): Unit = command {
        confirmCapturedHistoryRevert(requestId, resume)
    }

    private suspend fun confirmCapturedHistoryRevert(requestId: Long, resume: Boolean) {
        val captured = mutableHistoryAction.value as? AgentHistoryActionState.ConfirmRevert
            ?: error("No history confirmation is pending.")
        require(captured.requestId == requestId) { "History confirmation is stale." }
        validateHistory(captured.untilExclusive, captured.expectedGeneration)
        check(mutableHistoryAction.compareAndSet(captured, AgentHistoryActionState.None))
        revertHistory(captured.untilExclusive, captured.expectedGeneration, resume)
    }

    private fun validateHistory(untilExclusive: Long, generation: Long) {
        owner.ensureActive()
        binding.ensureActive()
        binding.commandEpoch()
        check(turnState.value == TurnState.NotActive) { "The Agent is running." }
        check(canEditHistory(coreSync.value, turnState.value, state.value.value)) {
            "The Agent is waiting for an event."
        }
        val current = head.value
        val expected = RevertClock(generation)
        if (current.revertClock != expected) throw RevertClockMismatchException(expected, current.revertClock)
        require(untilExclusive > 1L && untilExclusive - 1 <= current.headIndex)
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

    internal suspend fun selectExecution(
        config: LlmConfig,
        resume: Boolean,
    ): RuntimeConfigurationResult = executionMutex.withLock {
        owner.ensureActive()
        binding.commandEpoch()
        val current = settings.value
        val staged = validPending()
        val targetCwd = staged?.target ?: current.cwd
        when (config) {
            is LlmConfig.Gemini -> {
                val previous = (current.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value
                if (!resume && staged == null && previous == config) {
                    return@withLock RuntimeConfigurationResult.Unchanged
                }
                val admission = providerCatalog.value.admit(config)
                check(admission is LlmAdmission.Ready) { admission.selectionFailureMessage() }
            }
            is LlmConfig.Responses -> {
                val previous = ((current.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
                if (!resume && staged == null && previous == config) {
                    return@withLock RuntimeConfigurationResult.Unchanged
                }
                val admission = providerCatalog.value.admit(config)
                check(admission is LlmAdmission.Ready) { admission.selectionFailureMessage() }
            }
            is LlmConfig.Acp -> {
                check(
                    acpClients.value.orEmpty().hasOnlineAcpClient(
                        environments.value,
                        targetCwd.environmentId,
                        config.clientConfigId,
                    ),
                ) { "Select an online ACP provider for this workspace." }
                val previous = (current.runner as? AgentRunnerSettings.Acp)?.providerConfig?.value
                if (!resume && staged == null && targetCwd == current.cwd && previous == config) {
                    return@withLock RuntimeConfigurationResult.Unchanged
                }
            }
        }
        // The settings collector clears staging when the committed binding is published.
        applyExecutionIntent(executionTarget(staged?.target, config), targetCwd, resume)
    }

    private suspend fun applyExecutionIntent(
        intent: ExecutionConfigurationIntent,
        cwd: AgentCwd,
        resume: Boolean,
    ): RuntimeConfigurationResult = when (val result = binding.applyExecutionIntent(intent, resume, checkOwner = owner::ensureActive)) {
        is ReconfigureAgentExecutionResult.Updated -> {
            owner.ensureActive()
            if (result.blocked) reportBlockedSwitch(result.commitIndex, unchanged = false)
            RuntimeConfigurationResult.LocalApplied(
                settingsCommitIndex = result.commitIndex,
                unchanged = false,
                blocked = result.blocked,
                notice = switchLocalAppliedMessage(unchanged = false, blocked = result.blocked),
            )
        }
        is ReconfigureAgentExecutionResult.Unchanged -> {
            owner.ensureActive()
            if (result.blocked) reportBlockedSwitch(result.commitIndex, unchanged = true)
            RuntimeConfigurationResult.LocalApplied(
                settingsCommitIndex = result.commitIndex,
                unchanged = true,
                blocked = result.blocked,
                notice = switchLocalAppliedMessage(unchanged = true, blocked = result.blocked),
            )
        }
        is ReconfigureAgentExecutionResult.Rejected ->
            RuntimeConfigurationResult.Rejected(result, rejectionMessage(result, cwd.environmentId, cwd.path))
    }

    private fun reportBlockedSwitch(commitIndex: Long?, unchanged: Boolean) {
        val message = switchLocalAppliedMessage(unchanged = unchanged, blocked = true)
        toastHost?.show(
            message = message,
            severity = FrontendToastSeverity.Warning,
            key = "switch-blocked:${binding.agentId.value}:${commitIndex ?: "unchanged"}",
        )
    }

    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit = executionMutex.withLock {
        owner.ensureActive()
        binding.commandEpoch()
        val current = settings.value.cwd
        if (workingDirectory == current.path) return@withLock
        updateWorkspaceThroughControl(
            ExecutionConfigurationIntent.Workspace(ExecutionWorkspace(workingDirectory)),
            current.copy(path = workingDirectory),
        )
    }

    override suspend fun reconfigureExecution(
        targetCwd: AgentCwd,
        targetProviderConfig: LlmConfig,
        resume: Boolean?,
    ): KodexAgentSettings {
        owner.ensureActive()
        binding.commandEpoch()
        val current = settings.value
        val previousGemini = (current.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value
        if (resume == false && targetProviderConfig is LlmConfig.Gemini && validPending() == null &&
            current.cwd == targetCwd && previousGemini == targetProviderConfig
        ) return current
        return when (val result = reconfigureExecutionResult(targetCwd, targetProviderConfig, resume)) {
            is ReconfigureAgentExecutionResult.Updated -> {
                if (result.blocked) reportBlockedSwitch(result.commitIndex, unchanged = false)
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
            is ReconfigureAgentExecutionResult.Unchanged -> {
                if (result.blocked) reportBlockedSwitch(result.commitIndex, unchanged = true)
                val observed = binding.settings.value
                val workspace = result.workspace
                val runner = result.runner
                if (workspace != null && runner != null && (observed.cwd != workspace || observed.runner != runner)) {
                    observed.copy(cwd = workspace, runner = runner)
                } else {
                    observed
                }
            }
            is ReconfigureAgentExecutionResult.Rejected -> error(rejectionMessage(result, targetCwd.environmentId, targetCwd.path))
        }
    }

    private suspend fun reconfigureExecutionResult(
        targetCwd: AgentCwd,
        targetProviderConfig: LlmConfig,
        resume: Boolean?,
    ): ReconfigureAgentExecutionResult {
        owner.ensureActive()
        binding.ensureActive()
        val request = ReconfigureAgentExecutionRequest(
            expectedRevertClock = head.value.revertClock.value.toString(),
            targetCwd = targetCwd,
            targetProviderConfig = targetProviderConfig,
            resume = resume,
        )
        return checkedExecutionResult(binding.reconfigureExecution(request))
    }

    private suspend fun checkedExecutionResult(
        result: ReconfigureAgentExecutionResult,
    ): ReconfigureAgentExecutionResult {
        currentCoroutineContext().ensureActive()
        owner.ensureActive()
        binding.ensureActive()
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
        val targetLabel = formatEnvironmentDirectory(displayName ?: UnknownEnvironmentLabel, targetCwd)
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
        if (current.runner is AgentRunnerSettings.Acp && target.environmentId != observed.environmentId) {
            pending.value = PendingWorkspace(target, observed, current.runner.providerConfig)
            return@withLock target
        }
        if (staged != null) pending.compareAndSet(staged, null)
        if (target == observed) return@withLock observed
        updateWorkspaceThroughControl(ExecutionConfigurationIntent.Workspace(target), target)
    }

    private suspend fun updateWorkspaceThroughControl(
        intent: ExecutionConfigurationIntent.Workspace,
        target: AgentCwd,
    ): AgentCwd = when (val result = checkedExecutionResult(
        binding.applyExecutionIntent(intent, resume = false, checkOwner = owner::ensureActive),
    )) {
        is ReconfigureAgentExecutionResult.Updated -> {
            if (result.blocked) reportBlockedSwitch(result.commitIndex, unchanged = false)
            result.workspace
        }
        is ReconfigureAgentExecutionResult.Unchanged -> {
            if (result.blocked) reportBlockedSwitch(result.commitIndex, unchanged = true)
            result.workspace ?: binding.settings.value.cwd
        }
        is ReconfigureAgentExecutionResult.Rejected -> error(rejectionMessage(result, target.environmentId, target.path))
    }

    override suspend fun revertHistory(untilExclusive: Long, expectedGeneration: Long, resume: Boolean) {
        validateHistory(untilExclusive, expectedGeneration)
        binding.timelineControls.revert(untilExclusive, RevertClock(expectedGeneration), resume)
    }

    override fun close() {
        pending.value = null
        runtimeConfiguration.close()
        owner.cancel()
    }

    private inner class TerminalView(
        summary: EnvironmentTerminalSummary,
        initialEnvironmentName: String,
    ) : AgentTerminal {
        override val id = summary.ref
        override val environmentId = summary.environmentId
        val observedEnvironmentName: MutableStateFlow<String> = MutableStateFlow(initialEnvironmentName)
        override val environmentName: StateFlow<String> = observedEnvironmentName.asStateFlow()
        override val name = summary.name
        override val command = summary.command
        override val cwd = summary.cwd
        override val shell = summary.shell
        override val createdAt = summary.createdAt
        override val hardDeadlineAt = summary.hardDeadlineAt
        val observedLifecycle: MutableStateFlow<TerminalLifecycle> = MutableStateFlow(summary.lifecycle)
        override val lifecycle: StateFlow<TerminalLifecycle> = observedLifecycle.asStateFlow()

        private fun current(): EnvironmentTerminalSummary? =
            binding.environmentTerminals.value[id]?.takeIf {
                it.environmentId == environmentId && terminalRegistry.value.entries[id] === this
            }

        override fun followOutput(offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
            owner.ensureActive()
            if (current() == null) throw ShellSessionNotRegistered()
            emitAll(binding.followEnvironmentTerminalOutput(id, offset))
        }

        override fun kill() {
            if (current()?.lifecycle != TerminalLifecycle.Running) return
            operate(requiresCore = false) {
                if (current()?.lifecycle == TerminalLifecycle.Running) {
                    try {
                        binding.killEnvironmentTerminal(id)
                    } catch (_: ShellSessionNotRegistered) {
                        // The terminal disappeared between the snapshot and the command.
                    } catch (failure: BusinessCallException) {
                        if (failure.reportedError?.code != BusinessErrorCode.SHELL_NOT_REGISTERED) throw failure
                    }
                }
            }
        }
    }
}

private fun LlmAdmission<*>.selectionFailureMessage(): String = when (this) {
    is LlmAdmission.Ready -> error("Expected non-ready admission result.")
    LlmAdmission.Pending -> "Model catalog is loading. Retry after it finishes or choose another configuration."
    LlmAdmission.Unknown -> "Model catalog status is unknown. Retry later or choose another configuration."
    is LlmAdmission.Blocked -> when (reason) {
        LlmBlockReason.ProviderUnavailable -> "The selected provider is unavailable."
        LlmBlockReason.LlmDisabled -> "LLM capability is disabled for the selected provider."
        LlmBlockReason.CatalogDisconnected -> "The model catalog for the selected provider is unavailable."
        LlmBlockReason.ProtocolMismatch -> "The selected provider protocol does not match this configuration."
        LlmBlockReason.LegacyFieldUnset -> "The legacy provider setting is incomplete; select a configuration explicitly."
        LlmBlockReason.ModelMissing -> "The selected model is not present in the current catalog."
        LlmBlockReason.RowIneligible -> "The selected model is not eligible for this provider protocol."
        LlmBlockReason.ParameterUnsupported -> "The selected model parameters are unsupported."
    }
}
