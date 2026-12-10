@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.agent.contract.defaultAgentCoreSyncState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.client.rpcCachedAgentStorage
import io.github.stream29.kodex.rpc.client.rpcStateIn
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal interface SessionBindingActions {
    suspend fun submit(content: List<ContentItem>)
    suspend fun submitResume(command: TurnControl.Resume): ControlAdmission
    suspend fun stop()
    suspend fun forcedCompact(): Int
    suspend fun clearPending(): Int
    suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse)
    suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice
    suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
    suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long)
    suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId
    suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult
    suspend fun applyExecutionControl(command: TurnControl.ReconfigureExecution): ControlResult
    suspend fun renameSession(name: String)
    suspend fun getAcpConfigOptions(): List<AcpConfigOption>
    fun getAcpConfigOptionsFlow(): Flow<List<AcpConfigOption>>
    suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption>
    val supportsWorkspaceApi: Boolean get() = false
    suspend fun getWorkspace(): AgentCwd = error("Workspace read is unavailable.")
    suspend fun compareAndSetWorkspace(
        expect: AgentCwd,
        update: AgentCwd,
    ): AgentWorkspaceUpdateResult = error("Workspace update is unavailable.")
}

public actual class RpcSessionBinding private constructor(
    public actual val agentId: AgentId,
    public actual val storage: ObservableKodexAgentStorage,
    public actual val latestIndex: StateFlow<Int>,
    public actual val state: StateFlow<AgentStateValue>,
    public actual val displayState: StateFlow<KodexAgentStateValue>,
    public actual val running: StateFlow<Boolean>,
    public actual val environmentTerminals: StateFlow<Map<Int, EnvironmentTerminalSummary>>,
    internal val environmentTerminalsLoadState: StateFlow<AgentShellSessionsLoadState>,
    public actual val settings: SuspendMutableStateFlow<KodexAgentSettings>,
    public actual val pendingSteer: StateFlow<List<AgentCommit.Steerable>>,
    internal val controls: StateFlow<ControlQueueSnapshot>,
    internal val pendingAskUser: StateFlow<AskUserEntry?>,
    public actual val tokenCount: StateFlow<LlmRequestMeta?>,
    public actual val latestResponseTpsSample: StateFlow<ResponseTpsSample?>,
    internal val initialWorkspace: AgentCwd?,
    bindingScope: CoroutineScope,
    private val owner: Job,
    private val actions: SessionBindingActions,
    private val invalidate: (Throwable) -> Unit,
    private val core: BuiltInSessionCore? = null,
) {
    public actual val llmRequestMeta: StateFlow<LlmRequestMeta?> = tokenCount
    private val mutableAcpConfigOptions = MutableStateFlow<List<AcpConfigOption>>(emptyList())
    public actual val acpConfigOptions: StateFlow<List<AcpConfigOption>> = mutableAcpConfigOptions.asStateFlow()

    init {
        bindingScope.launch {
            settings.map { settings ->
                (settings.runner as? AgentRunnerSettings.Acp)?.let {
                    settings.cwd.environmentId to it.providerConfig.clientConfigId
                }
            }.distinctUntilChanged().collectLatest { client ->
                mutableAcpConfigOptions.value = emptyList()
                if (client == null) return@collectLatest
                try {
                    mutableAcpConfigOptions.value = actions.getAcpConfigOptions()
                    actions.getAcpConfigOptionsFlow().collect { options ->
                        mutableAcpConfigOptions.value = options
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    currentCoroutineContext().ensureActive()
                    mutableAcpConfigOptions.value = emptyList()
                }
            }
        }
    }

    public actual fun ensureActive(): Unit = owner.ensureActive()
    internal val coreSync = core?.sync ?: defaultAgentCoreSyncState()
    internal val historyReadEpoch = core?.readEpoch
    internal fun commandEpoch(): Any? = core?.commandEpoch()
    internal fun ensureCommandEpoch(epoch: Any?) {
        check(epoch === commandEpoch()) { "The Agent was resynchronized. Repeat the action using the current view." }
    }
    /** Reports against this exact binding generation, not whichever tab binding comes later. */
    internal fun failRecovery(failure: Throwable) { if (owner.isActive) invalidate(failure) }

    private suspend fun <R> command(requiresCore: Boolean = true, action: suspend () -> R): R =
        runSessionCommand(owner, invalidate, if (requiresCore) core else null, action)

    public actual suspend fun submit(content: List<ContentItem>): Unit =
        command { actions.submit(content) }
    @OptIn(ExperimentalUuidApi::class)
    public actual suspend fun resume(): Unit = command {
        val resume = TurnControl.Resume(
            commandId = Uuid.generateV7().toString(),
            targetEpoch = storage.cacheNonce.value,
            reason = ResumeReason.UserRequested,
        )
        when (val admission = actions.submitResume(resume)) {
            ControlAdmission.Accepted -> Unit
            is ControlAdmission.AlreadySettled -> when (val result = admission.result) {
                is ControlResult.Rejected -> error(result.detail ?: result.reason.name)
                is ControlResult.OutcomeUnknown -> error(result.detail ?: "Resume outcome is unknown.")
                is ControlResult.Applied, ControlResult.Cancelled -> Unit
            }
            ControlAdmission.PayloadConflict -> error("Resume command identity conflict.")
        }
    }
    public actual suspend fun stop(): Unit = command { actions.stop() }
    public actual suspend fun forcedCompact(): Int = command { actions.forcedCompact() }
    public actual suspend fun clearPending(): Int = command { actions.clearPending() }
    public actual suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse): Unit =
        command {
            if (core != null) check(pendingAskUser.value?.askId == askId) { "The input request is no longer current." }
            actions.submitAskUserAnswer(askId, response)
        }
    public actual suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
        command(requiresCore = false) { actions.readEnvironmentTerminalOutput(ref, offset, limit) }
    public actual suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef): Unit =
        command(requiresCore = false) { actions.killEnvironmentTerminal(ref) }
    public actual suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
        command { actions.reconfigureExecution(request) }
    @OptIn(ExperimentalUuidApi::class)
    internal suspend fun applyExecutionPatch(
        patch: ExecutionConfigurationIntent.Patch,
        expectedEpoch: Long = storage.cacheNonce.value,
        checkOwner: () -> Unit = {},
    ): ReconfigureAgentExecutionResult = command {
        coroutineScope {
            val request = requireNotNull(coroutineContext[Job])
            val link = owner.invokeOnCompletion { request.cancel() }
            try {
                checkOwner()
                val result = actions.applyExecutionControl(
                    TurnControl.ReconfigureExecution(Uuid.generateV7().toString(), expectedEpoch, patch),
                )
                owner.ensureActive()
                result.toExecutionResult(storage::getSettingsAt)
            } finally {
                link.dispose()
            }
        }
    }

    internal val executionConfigurationQueued = controls.projectState { snapshot ->
        snapshot.commands.any { it is TurnControl.ReconfigureExecution }
    }
    public actual suspend fun renameSession(name: String): Unit =
        command { actions.renameSession(name) }
    public actual suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption> =
        command {
            actions.setAcpConfigOption(configId, value).also {
                mutableAcpConfigOptions.value = it
            }
        }
    public actual suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long): Unit =
        command { actions.revertHistory(untilExclusive, selectedCacheNonce) }
    public actual suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId =
        command { actions.forkHistory(untilExclusive, selectedCacheNonce) }
    internal val hasWorkspaceApi: Boolean get() = actions.supportsWorkspaceApi
    internal suspend fun getWorkspace(): AgentCwd = command(requiresCore = false) { actions.getWorkspace() }
    internal suspend fun compareAndSetWorkspace(
        expect: AgentCwd,
        update: AgentCwd,
    ): AgentWorkspaceUpdateResult = command(requiresCore = false) { actions.compareAndSetWorkspace(expect, update) }
    public actual suspend fun readCreatedAt(): Instant? =
        storage.getCommitAtOrBefore(0)?.createdAt?.takeIf { it != Instant.DISTANT_PAST }
    public actual suspend fun readUpdatedAt(): Instant? =
        latestIndex.value.takeIf { it >= 0 }?.let {
            storage.getCommitAtOrBefore(it)?.createdAt?.takeIf { ts -> ts != Instant.DISTANT_PAST }
        }

    internal companion object {
        suspend fun createFromHttp(
            global: GlobalBusiness,
            runtime: AgentBusiness,
            scope: CoroutineScope,
            agentId: AgentId,
            afterActivation: suspend () -> Unit,
            invalidate: (Throwable) -> Unit,
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val bootstrap = scope.bindHttpSessionBootstrap(
                agentId = agentId,
                global = global,
                runtime = runtime,
                afterActivation = afterActivation,
                onOwnerInvalid = invalidate,
                reconnectNotifications = reconnectNotifications,
            )
            val httpBinding = bootstrap.binding
            val preview = requireNotNull(httpBinding.previewState) {
                "bindHttpSessionBootstrap must supply previewState."
            }
            val storage = httpBinding.storage
            val latest = storage.latestIndexFlow
            val actions = object : SessionBindingActions {
                override suspend fun submit(content: List<ContentItem>) = httpBinding.submit(content)
                override suspend fun submitResume(command: TurnControl.Resume) = runtime.submitControl(agentId, command)
                override suspend fun stop() = httpBinding.stop()
                override suspend fun forcedCompact() = httpBinding.forcedCompact()
                override suspend fun clearPending() = httpBinding.clearPending()
                override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) =
                    httpBinding.submitAskUserAnswer(askId, response)
                override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
                    global.readEnvironmentTerminalOutput(ref, offset, limit)
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    global.killEnvironmentTerminal(ref)
                override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    httpBinding.revertHistory(untilExclusive, selectedCacheNonce)
                override suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest) =
                    httpBinding.reconfigureExecution(request)
                override suspend fun applyExecutionControl(command: TurnControl.ReconfigureExecution) =
                    awaitExecutionControl(command, { runtime.submitControl(agentId, it) }, { runtime.getControlResult(agentId, it) })
                override suspend fun renameSession(name: String) = httpBinding.renameSession(name)
                override suspend fun getAcpConfigOptions() = httpBinding.getAcpConfigOptions()
                override fun getAcpConfigOptionsFlow() = httpBinding.getAcpConfigOptionsFlow()
                override suspend fun setAcpConfigOption(configId: String, value: String) =
                    httpBinding.setAcpConfigOption(configId, value)
                override val supportsWorkspaceApi: Boolean get() = true
                override suspend fun getWorkspace(): AgentCwd = runtime.getWorkspace(agentId)
                override suspend fun compareAndSetWorkspace(
                    expect: AgentCwd,
                    update: AgentCwd,
                ): AgentWorkspaceUpdateResult = runtime.compareAndSetWorkspace(agentId, expect, update)
            }
            return RpcSessionBinding(
                agentId = agentId,
                storage = storage,
                latestIndex = latest,
                state = bootstrap.core.state,
                displayState = preview.displayState,
                running = httpBinding.running,
                environmentTerminals = bootstrap.terminals,
                environmentTerminalsLoadState = bootstrap.terminalsLoadState,
                settings = bootstrap.settings.asSuspendMutableStateFlow { expect, update ->
                    runSessionCommand(owner, invalidate, bootstrap.core) { httpBinding.compareAndSetSettings(expect, update) }
                },
                pendingSteer = httpBinding.pendingSteer,
                controls = httpBinding.controls,
                pendingAskUser = bootstrap.pendingAskUser,
                tokenCount = bootstrap.tokenCount,
                latestResponseTpsSample = bootstrap.latestResponseTpsSample,
                initialWorkspace = bootstrap.workspace,
                bindingScope = scope,
                owner = owner,
                actions = actions,
                invalidate = invalidate,
                core = bootstrap.core,
            )
        }

        suspend fun create(
            services: RpcServices,
            scope: CoroutineScope,
            agentId: AgentId,
            invalidate: (Throwable) -> Unit,
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val runtime = services.runtime
            val terminals = MutableStateFlow<Map<Int, EnvironmentTerminalSummary>>(emptyMap()).asStateFlow()
            val terminalsLoadState = MutableStateFlow<AgentShellSessionsLoadState>(AgentShellSessionsLoadState.Ready).asStateFlow()
            val (storage, state, running, pending, pendingAskUser, settings, tokenCount) = coroutineScope {
                val stateDeferred = async {
                    scope.rpcStateIn(
                        { runtime.getState(agentId) }, { runtime.getStateFlow(agentId).requiredState() },
                    )
                }
                val runningDeferred = async {
                    scope.rpcStateIn(
                        { runtime.getRunningTurn(agentId) }, { runtime.getRunningTurnFlow(agentId).requiredState() },
                    )
                }
                val pendingDeferred = async {
                    scope.rpcStateIn(
                        { runtime.getPendingSteer(agentId) }, { runtime.getPendingSteerFlow(agentId).requiredState() },
                    )
                }
                val storageBundleDeferred = async {
                    val storage = scope.rpcCachedAgentStorage(
                        agentId = agentId,
                        rpc = runtime,
                    )
                    val tokenCount = scope.auxiliaryVisibleValue(storage) { position ->
                        if (position >= 0) storage.getLlmRequestMetaAtOrNull(position) else null
                    }
                    coroutineScope {
                        val askDeferred = async {
                            scope.visibleValue(storage) { position ->
                                if (position >= 0) {
                                    storage.getAskUsersAt(position)
                                        .filter { it.answer == null }
                                        .minByOrNull { it.askId }
                                } else {
                                    null
                                }
                            }
                        }
                        val settingsDeferred = async {
                            scope.visibleValue(storage) { position -> storage.getSettingsAt(position) }
                        }
                        LegacyStorageBundle(storage, askDeferred.await(), settingsDeferred.await(), tokenCount)
                    }
                }
                val bundle = storageBundleDeferred.await()
                LegacyBootstrapBundle(
                    storage = bundle.storage,
                    state = stateDeferred.await(),
                    running = runningDeferred.await(),
                    pending = pendingDeferred.await(),
                    pendingAskUser = bundle.pendingAskUser,
                    settings = bundle.settings,
                    tokenCount = bundle.tokenCount,
                )
            }
            val latest = storage.latestIndexFlow
            val actions = object : SessionBindingActions {
                override suspend fun submit(content: List<ContentItem>) = services.runtime.submit(agentId, content)
                override suspend fun submitResume(command: TurnControl.Resume) = runtime.submitControl(agentId, command)
                override suspend fun stop() = services.runtime.cancelRunningTurn(agentId)
                override suspend fun forcedCompact() = services.runtime.forcedCompact(agentId)
                override suspend fun clearPending() = services.runtime.clearPending(agentId)
                override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) =
                    services.runtime.submitAskUserAnswer(agentId, askId, response)
                override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
                    throw ShellSessionNotRegistered()
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    throw ShellSessionNotRegistered()
                override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    services.runtime.revertHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    services.global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest) =
                    services.runtime.reconfigureAgentExecution(agentId, request)
                override suspend fun applyExecutionControl(command: TurnControl.ReconfigureExecution) =
                    awaitExecutionControl(command, { runtime.submitControl(agentId, it) }, { runtime.getControlResult(agentId, it) })
                override suspend fun renameSession(name: String) =
                    services.runtime.renameSession(agentId, name)
                override suspend fun getAcpConfigOptions() =
                    services.runtime.getAcpConfigOptions(agentId)
                override fun getAcpConfigOptionsFlow() =
                    services.runtime.getAcpConfigOptionsFlow(agentId)
                override suspend fun setAcpConfigOption(configId: String, value: String) =
                    services.runtime.setAcpConfigOption(agentId, configId, value)
            }
            return RpcSessionBinding(
                agentId = agentId,
                storage = storage,
                latestIndex = latest,
                state = state,
                displayState = scope.projectOutput(agentId, runtime, state),
                running = running,
                environmentTerminals = terminals,
                environmentTerminalsLoadState = terminalsLoadState,
                settings = settings.asSuspendMutableStateFlow { expect, update ->
                    runSessionCommand(owner, invalidate) { runtime.compareAndSetSettings(agentId, expect, update) }
                },
                pendingSteer = pending,
                controls = resilientRpcFlow("Execution controls", { runtime.observeControls(agentId) }, RpcReconnectNotifications())
                    .stateIn(scope, SharingStarted.Eagerly, ControlQueueSnapshot(emptyList())),
                pendingAskUser = pendingAskUser,
                tokenCount = tokenCount,
                latestResponseTpsSample = scope.observeLatestResponseTpsSample(storage),
                initialWorkspace = null,
                bindingScope = scope,
                owner = owner,
                actions = actions,
                invalidate = invalidate,
            )
        }
    }
}

internal fun List<EnvironmentTerminalSummary>.toAgentTerminalMap(): Map<Int, EnvironmentTerminalSummary> =
    filter { it.status != EnvironmentTerminalStatus.Disconnected }
        .associateBy { it.agentSessionId ?: it.sessionId }

private class LegacyStorageBundle(
    val storage: ObservableKodexAgentStorage,
    val pendingAskUser: StateFlow<AskUserEntry?>,
    val settings: StateFlow<KodexAgentSettings>,
    val tokenCount: StateFlow<LlmRequestMeta?>,
)

private data class LegacyBootstrapBundle(
    val storage: ObservableKodexAgentStorage,
    val state: StateFlow<AgentStateValue>,
    val running: StateFlow<Boolean>,
    val pending: StateFlow<List<AgentCommit.Steerable>>,
    val pendingAskUser: StateFlow<AskUserEntry?>,
    val settings: StateFlow<KodexAgentSettings>,
    val tokenCount: StateFlow<LlmRequestMeta?>,
)

private suspend fun <R> runSessionCommand(
    owner: Job,
    invalidate: (Throwable) -> Unit,
    core: BuiltInSessionCore? = null,
    action: suspend () -> R,
): R {
    owner.ensureActive()
    val epoch = core?.commandEpoch()
    return try {
        action()
    } catch (error: Throwable) {
        val reason = error.toKnownSessionRejectionOrNull() ?: error
        if (reason is AgentNotActive || reason is AgentNotFound || reason is SessionNotActive || reason is SessionNotFound) {
            if (core != null && epoch != null) {
                core.rejectCommand(epoch, error)
            } else {
                invalidate(reason)
            }
        }
        throw reason
    }
}

internal fun Throwable.toKnownSessionRejectionOrNull(): Throwable? {
    val reported = (this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported ?: return null
    val rejection = reported.error
    if (rejection.effect != BusinessEffect.NotApplied) return null
    return when (rejection.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.AGENT_NOT_ACTIVE -> AgentNotActive()
        BusinessErrorCode.CACHE_NONCE_MISMATCH -> CacheNonceMismatch()
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound()
        else -> null
    }
}

private fun <T> Flow<T>.requiredState(): Flow<T> = onCompletion { cause ->
    if (cause == null) error("A required Session state subscription ended.")
}

internal fun Throwable.businessDetailOr(fallback: String): String = message?.takeIf(String::isNotBlank) ?: fallback

/**
 * A changed nonce retries a still-required read, never a command. Initial Get is not polled.
 * Keep null (absent token usage) distinct from an actual stored zero snapshot.
 */
internal suspend fun <T> CoroutineScope.visibleValue(
    storage: ObservableKodexAgentStorage,
    read: suspend (Int) -> T,
): StateFlow<T> {
    suspend fun load(): Pair<Pair<Long, Int>, T> {
        while (true) {
            val nonce = storage.cacheNonce.value
            val tail = storage.latestIndexFlow.value
            try {
                val loaded = read(tail)
                if (storage.cacheNonce.value == nonce && storage.latestIndexFlow.value == tail) {
                    return (nonce to tail) to loaded
                }
            } catch (_: CacheNonceMismatch) {
                storage.cacheNonce.first { it != nonce }
            }
        }
    }
    val (initialKey, initialValue) = load()
    val value = MutableStateFlow(initialValue)
    launch {
        var lastKey = initialKey
        combine(storage.cacheNonce, storage.latestIndexFlow) { nonce, tail ->
            nonce to tail
        }.collect { pair ->
            if (pair == lastKey) return@collect
            val (loadedKey, loadedValue) = load()
            lastKey = loadedKey
            value.value = loadedValue
        }
    }
    return value.asStateFlow()
}

/**
 * Loads the latest completed response or prompt turn with a speed sample.
 */
internal fun CoroutineScope.observeLatestResponseTpsSample(
    storage: ObservableKodexAgentStorage,
    sync: StateFlow<AgentCoreSyncState> = defaultAgentCoreSyncState(),
): StateFlow<ResponseTpsSample?> = auxiliaryVisibleValue(storage, sync) { index ->
    if (index < 0) null
    else (storage.getCommitAtOrBefore(index, setOf(AgentCommitType.LlmRequestMetaResponse))?.commit as? LlmRequestMeta.Response)
        ?.let { ResponseTpsSample(it.outputTokens, it.elapsedNanoseconds, it.timingScope) }
}

/**
 * Non-blocking, failure-isolated visible value for auxiliary projections (e.g. token count).
 * Starts as null while loading and never cancels the binding or fails the tab on auxiliary errors.
 */
internal fun <T> CoroutineScope.auxiliaryVisibleValue(
    storage: ObservableKodexAgentStorage,
    sync: StateFlow<AgentCoreSyncState> = defaultAgentCoreSyncState(),
    read: suspend (Int) -> T?,
): StateFlow<T?> {
    val value = MutableStateFlow<T?>(null)
    launch {
        var lastLoadedKey: Pair<Long, Int>? = null
        var lastLoadedNonce: Long? = null
        combine(storage.cacheNonce, storage.latestIndexFlow, sync) { nonce, tail, status ->
            (nonce to tail) to status
        }.collectLatest { (pair, status) ->
            if (status != AgentCoreSyncState.Ready || pair == lastLoadedKey) return@collectLatest
            if (lastLoadedNonce != null && pair.first != lastLoadedNonce) {
                value.value = null
            }
            while (true) {
                val nonce = storage.cacheNonce.value
                val tail = storage.latestIndexFlow.value
                try {
                    val loaded = read(tail)
                    if (storage.cacheNonce.value == nonce && storage.latestIndexFlow.value == tail) {
                        value.value = loaded
                        lastLoadedKey = nonce to tail
                        lastLoadedNonce = nonce
                        break
                    }
                } catch (_: CacheNonceMismatch) {
                    return@collectLatest
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (lastLoadedNonce != nonce) value.value = null
                    break
                }
            }
        }
    }
    return value.asStateFlow()
}
