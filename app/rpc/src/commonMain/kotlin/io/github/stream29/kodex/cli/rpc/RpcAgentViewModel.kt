package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDependencies
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.agent.contract.defaultAgentWorkspaceState
import io.github.stream29.kodex.app.agent.contract.defaultAgentWorkspaceSyncState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.cli.agent.createHistoryIndexViewModel
import io.github.stream29.kodex.cli.agent.createRequestUserInputViewModel
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.shellTypeOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path

internal fun createRpcAgentViewModel(
    binding: RpcSessionBinding,
    scope: CoroutineScope,
    models: StateFlow<List<ModelInfo>>,
    reportUnhandledError: (Throwable) -> Unit,
    environmentId: StateFlow<String> = defaultAgentEnvironmentIdState(),
    environments: StateFlow<List<EnvironmentDescriptor>> = defaultSessionCatalogEnvironmentsState(),
    initialWorkspace: AgentWorkspaceSnapshot? = null,
    onWorkspaceUpdated: (AgentWorkspaceSnapshot) -> Unit = {},
    workspaceSyncState: StateFlow<AgentWorkspaceSyncState> = defaultAgentWorkspaceSyncState(),
    onRetryWorkspaceSync: () -> Unit = {},
    onWorkspaceReadSuccess: suspend () -> Unit = {},
    onWorkspaceReadFailure: suspend (Throwable, Long) -> Unit = { _, _ -> },
): RpcAgentViewModel = RpcAgentViewModel(
    binding = binding,
    scope = scope,
    models = models,
    reportUnhandledError = reportUnhandledError,
    environmentId = environmentId,
    environments = environments,
    initialWorkspace = initialWorkspace,
    onWorkspaceUpdated = onWorkspaceUpdated,
    workspaceSyncState = workspaceSyncState,
    onRetryWorkspaceSync = onRetryWorkspaceSync,
    onWorkspaceReadSuccess = onWorkspaceReadSuccess,
    onWorkspaceReadFailure = onWorkspaceReadFailure,
)

/** Original Agent behavior and children share one disposable, binding-scoped owner. */
internal class RpcAgentViewModel(
    internal val binding: RpcSessionBinding,
    scope: CoroutineScope,
    override val models: StateFlow<List<ModelInfo>>,
    private val reportUnhandledError: (Throwable) -> Unit,
    override val environmentId: StateFlow<String> = defaultAgentEnvironmentIdState(),
    private val environments: StateFlow<List<EnvironmentDescriptor>> = defaultSessionCatalogEnvironmentsState(),
    initialWorkspace: AgentWorkspaceSnapshot? = null,
    private val onWorkspaceUpdated: (AgentWorkspaceSnapshot) -> Unit = {},
    override val workspaceSyncState: StateFlow<AgentWorkspaceSyncState> = defaultAgentWorkspaceSyncState(),
    private val onRetryWorkspaceSync: () -> Unit = {},
    private val onWorkspaceReadSuccess: suspend () -> Unit = {},
    private val onWorkspaceReadFailure: suspend (Throwable, Long) -> Unit = { _, _ -> },
) : AgentViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val local = CoroutineScope(scope.coroutineContext + owner)
    private val workspaceMutex = Mutex()
    private var workspaceGeneration: Long = 0L
    private val mutableWorkspace = MutableStateFlow(initialWorkspace)
    override val workspace: StateFlow<AgentWorkspaceSnapshot?> =
        if (initialWorkspace != null) mutableWorkspace.asStateFlow() else defaultAgentWorkspaceState()
    override val environment: StateFlow<EnvironmentDescriptor?> =
        combine(workspace, environmentId, environments) { ws, id, list ->
            val normalized = (ws?.environmentId ?: id).trim()
            list.firstOrNull { it.environmentId.value == normalized }
        }.stateIn(
            local,
            SharingStarted.Eagerly,
            run {
                val initialId = (initialWorkspace?.environmentId ?: environmentId.value).trim()
                environments.value.firstOrNull { it.environmentId.value == initialId }
            },
        )

    override fun retryWorkspaceSync() {
        if (owner.isActive) onRetryWorkspaceSync()
    }

    internal suspend fun currentWorkspaceGeneration(): Long = workspaceMutex.withLock { workspaceGeneration }

    internal suspend fun applyConfirmedWorkspaceUpdate(snapshot: AgentWorkspaceSnapshot) {
        workspaceMutex.withLock {
            if (!owner.isActive) return
            workspaceGeneration += 1L
            applyWorkspaceSnapshotUnlocked(snapshot)
        }
    }

    internal suspend fun applyWorkspaceReadIfCurrent(
        snapshot: AgentWorkspaceSnapshot,
        startedGeneration: Long,
    ): Boolean = workspaceMutex.withLock {
        if (!owner.isActive || workspaceGeneration != startedGeneration) return false
        workspaceGeneration += 1L
        applyWorkspaceSnapshotUnlocked(snapshot)
        true
    }

    private fun applyWorkspaceSnapshotUnlocked(snapshot: AgentWorkspaceSnapshot) {
        if (mutableWorkspace.value != null || binding.hasWorkspaceApi) {
            mutableWorkspace.value = snapshot
        }
        onWorkspaceUpdated(snapshot)
    }
    override val settings = binding.settings
    override val state = binding.state
    override val running = binding.running
    override val latestIndex = binding.latestIndex
    override val pendingSteer = binding.pendingSteer
    override val coreSync = binding.coreSync
    override val runtimeConfiguration = createBoundRuntimeConfigurationViewModel(this, local)
    override val tokenCount: StateFlow<Long?> = binding.tokenCount.projectState { it?.totalTokens }
    override val latestResponseTpsSample = binding.latestResponseTpsSample
    private val mutableLifecycle = MutableStateFlow<AgentLifecycleState>(AgentLifecycleState.Open)
    override val lifecycle = mutableLifecycle.asStateFlow()
    override val composer: ComposerViewModel = createRpcComposerViewModel(
        binding = binding,
        ownerScope = local,
        failureReporter = ComposerFailureReporter { _, failure ->
            // Retain the failed draft, but report through the Application's local Hook outlet.
            if (owner.isActive) report(IllegalStateException(failure.message))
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
    private val environmentNames: StateFlow<Map<String, String>> = environments.projectState { list ->
        list.associate { it.environmentId.value to it.displayName }
    }
    override val history: AgentHistoryViewModel = createAgentHistoryViewModel(
        AgentHistorySource(binding.storage, binding.latestIndex, binding.displayState, binding.storage.cacheNonce, binding.historyReadEpoch),
        CoroutineScope(local.coroutineContext + Job(owner)),
        binding.running,
        environmentNames,
    )
    override val historyIndex: HistoryIndexViewModel = createHistoryIndexViewModel(
        dependencies = object : HistoryIndexDependencies {
            override val storage = binding.storage
            override val latestIndex = binding.latestIndex
            override val cacheNonce = binding.storage.cacheNonce
            override val externalWrite = binding.displayState.projectState {
                it == io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue.ExternalWrite
            }
            override fun requestScrollToStorageIndex(index: Int) {
                binding.ensureActive()
                history.requestScrollToStorageIndex(index)
            }
        },
        ownerScope = local,
    )
    override val requestUserInput: RequestUserInputViewModel = createRequestUserInputViewModel(
        dependencies = object : RequestUserInputDependencies {
            override val pending = binding.pendingAskUser
            override suspend fun submitAnswer(askId: AskId, response: RequestUserInputResponse) {
                binding.submitAskUserAnswer(askId, response)
            }
        },
        ownerScope = local,
    )

    init {
        owner.invokeOnCompletion {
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
    }

    private fun updateShells(snapshot: Map<Int, EnvironmentTerminalSummary>) {
        val previous = mutableShells.value
        mutableShells.value = snapshot.mapValues { (id, summary) ->
            val exitCodeValue = if (summary.status == EnvironmentTerminalStatus.Exited) (summary.exitCode ?: 0) else null
            val handle = (previous[id] as? ShellView)
                ?.takeIf { it.registrationNonce == summary.registrationNonce && it.ref == summary.ref }
                ?: ShellView(id, summary.toExecCommandArguments(), summary.ref, summary.registrationNonce, exitCodeValue)
            handle.observedExit.value = exitCodeValue
            handle
        }
    }

    /** Return values do not write any observed backend state or overwrite a later draft revision. */
    override suspend fun submit(content: List<ContentItem>) {
        owner.ensureActive()
        binding.submit(content)
    }

    override fun resume(): Unit = operate { binding.resume() }
    override fun cancel(): Unit = operate { binding.stop() }
    override fun forceCompact(): Unit = operate { binding.forcedCompact() }
    override fun clearPending(): Unit = operate { binding.clearPending() }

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
        binding.revertHistory(captured.untilExclusive, captured.expectedGeneration)
    }

    private fun validateHistory(untilExclusive: Int, nonce: Long) {
        owner.ensureActive()
        binding.ensureActive()
        binding.commandEpoch()
        check(!binding.running.value) { "The Agent is running." }
        check(binding.state.value !is AgentStateValue.RequestResponse &&
            binding.state.value != AgentStateValue.Compacting &&
            binding.state.value != AgentStateValue.ExternalWrite) { "History is not currently editable." }
        if (binding.storage.cacheNonce.value != nonce) throw CacheNonceMismatch()
        require(untilExclusive > 0 && untilExclusive.toLong() <= binding.latestIndex.value.toLong() + 1)
    }

    private fun operate(requiresCore: Boolean = true, action: suspend () -> Unit) {
        if (!owner.isActive) return
        binding.ensureActive()
        command(requiresCore, action)
    }

    private fun report(error: Throwable) {
        if (!owner.isActive || error is CancellationException || error is AgentRunFailureReported) return
        reportUnhandledError(error)
    }

    private fun command(requiresCore: Boolean = true, action: suspend () -> Unit) {
        if (!owner.isActive) return
        val epoch = try {
            if (requiresCore) binding.commandEpoch() else null
        } catch (failure: IllegalStateException) {
            report(failure)
            return
        }
        local.launch {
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

    override suspend fun updateModel(model: OpenAiModelId): Unit =
        edit({ it.model }, { it.copy(model = model) })
    override suspend fun updateWorkingDirectory(workingDirectory: String) {
        check(workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
            "Workspace is unsynced. Retry workspace sync before changing the working directory."
        }
        edit({ it.cwd }, { it.copy(cwd = workingDirectory) })
    }

    override suspend fun updateWorkspace(
        expectedEnvironmentId: String,
        expectedWorkingDirectory: String,
        targetEnvironmentId: String,
        targetWorkingDirectory: String,
    ): AgentWorkspaceSnapshot {
        check(workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
            "Workspace is unsynced. Retry workspace sync before changing the working directory."
        }
        if (!binding.hasWorkspaceApi) {
            return super.updateWorkspace(
                expectedEnvironmentId,
                expectedWorkingDirectory,
                targetEnvironmentId,
                targetWorkingDirectory,
            )
        }
        owner.ensureActive()
        binding.ensureActive()
        val result = try {
            binding.compareAndSetWorkspace(
                expect = AgentWorkspaceSnapshot(expectedEnvironmentId, expectedWorkingDirectory),
                update = AgentWorkspaceSnapshot(targetEnvironmentId, targetWorkingDirectory),
            )
        } catch (failure: BusinessCallException) {
            if (failure.failure is BusinessCallFailure.Unconfirmed) {
                refreshWorkspaceAfterAmbiguousWrite()
                error("Could not confirm the working directory change; refreshed the current workspace.")
            }
            throw failure
        }
        return when (result) {
            is AgentWorkspaceUpdateResult.Updated -> {
                applyConfirmedWorkspaceUpdate(result.workspace)
                result.workspace
            }
            is AgentWorkspaceUpdateResult.Rejected -> {
                if (result.reason == AgentWorkspaceRejection.BaselineMismatch) {
                    refreshWorkspaceAfterAmbiguousWrite()
                }
                val displayName = environments.value
                    .firstOrNull { it.environmentId.value == targetEnvironmentId }
                    ?.displayName
                    ?.takeIf(String::isNotBlank)
                val targetLabel = displayName?.let { "$it:$targetWorkingDirectory" } ?: targetWorkingDirectory
                error(result.reason.toUserMessage(targetLabel))
            }
        }
    }

    private suspend fun refreshWorkspaceAfterAmbiguousWrite() {
        val startedGeneration = currentWorkspaceGeneration()
        try {
            val refreshed = binding.getWorkspace()
            applyWorkspaceReadIfCurrent(refreshed, startedGeneration)
            onWorkspaceReadSuccess()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refreshFailure: Throwable) {
            currentCoroutineContext().ensureActive()
            onWorkspaceReadFailure(refreshFailure, startedGeneration)
        }
    }
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        edit({ it.reasoning.effort }, { it.copy(reasoning = it.reasoning.copy(effort = reasoningEffort)) })
    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        edit({ it.serviceTier }, { it.copy(serviceTier = serviceTier) })
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit =
        edit({ it.requestUserInputMode }, { it.copy(requestUserInputMode = mode) })
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier,
    ): Unit = edit({ Triple(it.model, it.reasoning.effort, it.serviceTier) }, {
        it.copy(model = model, reasoning = it.reasoning.copy(effort = reasoningEffort), serviceTier = serviceTier)
    })
    override suspend fun rename(name: String) {
        require(name.isNotBlank())
        edit({ it.name }, { it.copy(name = name) })
    }
    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) {
        owner.ensureActive()
        binding.revertHistory(untilExclusive, expectedGeneration)
    }

    override fun close() {
        runtimeConfiguration.close()
        owner.cancel()
    }

    private inner class ShellView(
        override val sessionId: Int,
        override val arguments: ExecCommandArguments,
        val ref: EnvironmentTerminalRef,
        val registrationNonce: String,
        initialExitCode: Int?,
    ) : AgentShellSession {
        val observedExit = MutableStateFlow(initialExitCode)
        override val exitCode: StateFlow<Int?> = observedExit.asStateFlow()
        override val completed: StateFlow<Boolean> = exitCode.projectState { it != null }

        private fun isRegistered(): Boolean = mutableShells.value[sessionId] === this &&
            binding.environmentTerminals.value[sessionId]?.let {
                it.registrationNonce == registrationNonce && it.ref == ref
            } == true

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
                    throw ShellSessionNotRegistered()
                } else {
                    throw failure
                }
            }
            requireRegistered()
            return slice
        }

        override fun close() {
            if (!isRegistered() || exitCode.value != null) return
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

private fun EnvironmentTerminalSummary.toExecCommandArguments(): ExecCommandArguments {
    val cleanName = buildString {
        for (ch in name.ifBlank { command }) {
            if (ch in '\u0000'..'\u001f' || ch in '\u007f'..'\u009f' || ch == '\u2028' || ch == '\u2029') append(' ')
            else append(ch)
        }
    }.trim().ifBlank { "Terminal" }
    val parsedShell = shell?.let { raw -> raw.shellTypeOrNull()?.let { Shell(it, Path(raw)) } }
    return ExecCommandArguments(
        command = command,
        name = cleanName,
        workdir = cwd,
        shell = parsedShell,
        yieldTimeMillis = 0L,
    )
}

private fun AgentWorkspaceRejection.toUserMessage(targetLabel: String): String = when (this) {
    AgentWorkspaceRejection.NotDirectory -> "Not a directory: $targetLabel"
    AgentWorkspaceRejection.InvalidPath -> "Invalid directory: $targetLabel"
    AgentWorkspaceRejection.InvalidCrossEnvironmentPath ->
        "Cross-environment switches require an absolute path or ~ on the target daemon."
    AgentWorkspaceRejection.InvalidRelativeBase ->
        "The current working directory cannot be used to resolve a relative path."
    AgentWorkspaceRejection.DirectoryUnavailable -> "Could not validate directory: $targetLabel"
    AgentWorkspaceRejection.UnknownEnvironment -> "The selected environment is unknown."
    AgentWorkspaceRejection.EnvironmentOffline -> "The selected environment is offline."
    AgentWorkspaceRejection.EnvironmentRevoked -> "The selected environment has been revoked."
    AgentWorkspaceRejection.ConnectionChanged ->
        "The selected environment reconnected during validation. Try again."
    AgentWorkspaceRejection.BaselineMismatch -> "The working directory changed. Open the picker again."
    AgentWorkspaceRejection.ChildEnvironmentChangeForbidden -> "Subagents cannot switch environments."
    AgentWorkspaceRejection.Unsupported -> "Workspace changes are not supported for this Agent."
}
