@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControls
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcome
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.agent.contract.defaultAgentCoreSyncState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Instant

internal interface SessionBindingActions {
    suspend fun submit(content: List<ContentItem>)
    suspend fun resume()
    suspend fun stop()
    suspend fun forcedCompact(): Int
    suspend fun clearPending(): Int
    suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse)
    suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice
    suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
    suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long)
    suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId
    suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult
    suspend fun applyExecutionPatch(patch: ExecutionConfigurationIntent.Patch, expectedEpoch: RevertClock): ReconfigureAgentExecutionResult
    suspend fun renameSession(name: String)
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
    private val agent: HttpBoundAgent,
    public actual val running: StateFlow<Boolean>,
    public actual val environmentTerminals: StateFlow<Map<Int, EnvironmentTerminalSummary>>,
    internal val environmentTerminalsLoadState: StateFlow<AgentShellSessionsLoadState>,
    public actual val settings: SuspendMutableStateFlow<KodexAgentSettings>,
    public actual val pendingSteer: StateFlow<List<AgentCommit.Steerable>>,
    internal val controls: StateFlow<ControlsSnapshot>,
    internal val pendingAskUser: StateFlow<AskUserEntry?>,
    public actual val tokenCount: StateFlow<LlmRequestMeta?>,
    public actual val latestResponseTpsSample: StateFlow<ResponseTpsSample?>,
    internal val initialWorkspace: AgentCwd?,
    private val owner: Job,
    private val actions: SessionBindingActions,
    private val invalidate: (Throwable) -> Unit,
) {
    private val core = agent.core
    public actual val head: StateFlow<TimelineHead> = agent.subscriptions.head
    public actual val turnState: StateFlow<TurnState> = agent.subscriptions.turnState
    public actual val state: StateFlow<AgentStateSnapshot> = agent.state
    internal val timelineControls: AgentTimelineControls = agent.timelineControls
    internal val askUserUpdates = core.askUserUpdates
    internal val turnErrors = agent.subscriptions.turnErrors
    internal fun observeStreamingContent(cursor: StreamingCursor) = agent.subscriptions.observeStreamingContent(cursor)
    internal suspend fun admitAskUserAnswer(askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer) =
        command { agent.admitAskUserAnswer(askId, request) }
    internal suspend fun admitSubmit(request: TurnControlRequests.Submit) = command { agent.admitSubmit(request) }
    internal suspend fun admitExecutionConfiguration(commandId: String, intent: ExecutionConfigurationIntent): TurnControlAccepted =
        command { core.admit { core.runtime.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, head.value.revertClock, intent)) } }
    public actual val llmRequestMeta: StateFlow<LlmRequestMeta?> = tokenCount
    public actual val acpConfigOptions: StateFlow<List<AcpConfigOption>> = core.acpConfigOptions

    public actual fun ensureActive(): Unit = owner.ensureActive()
    internal val coreSync = core.sync
    internal fun commandEpoch(): Any = core.commandEpoch()
    internal fun ensureCommandEpoch(epoch: Any?) {
        check(epoch === commandEpoch()) { "The Agent was resynchronized. Repeat the action using the current view." }
    }
    /** Reports against this exact binding generation, not whichever tab binding comes later. */
    internal fun failRecovery(failure: Throwable) { if (owner.isActive) invalidate(failure) }

    private suspend fun <R> command(requiresCore: Boolean = true, action: suspend () -> R): R =
        runSessionCommand(owner, invalidate, if (requiresCore) core else null, action)

    public actual suspend fun submit(content: List<ContentItem>): Unit =
        command { actions.submit(content) }
    public actual suspend fun resume(): Unit = command { actions.resume() }
    public actual suspend fun stop(): Unit = command { actions.stop() }
    public actual suspend fun forcedCompact(): Int = command { actions.forcedCompact() }
    public actual suspend fun clearPending(): Int = command { actions.clearPending() }
    public actual suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse): Unit =
        command {
            check(pendingAskUser.value?.askId == askId) { "The input request is no longer current." }
            actions.submitAskUserAnswer(askId, response)
        }
    public actual suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
        command(requiresCore = false) { actions.readEnvironmentTerminalOutput(ref, offset, limit) }
    public actual suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef): Unit =
        command(requiresCore = false) { actions.killEnvironmentTerminal(ref) }
    public actual suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
        command { actions.reconfigureExecution(request) }
    internal suspend fun applyExecutionPatch(
        patch: ExecutionConfigurationIntent.Patch,
        expectedEpoch: Long = head.value.revertClock.value,
        checkOwner: () -> Unit = {},
    ): ReconfigureAgentExecutionResult = command {
        coroutineScope {
            val request = requireNotNull(coroutineContext[Job])
            val link = owner.invokeOnCompletion { request.cancel() }
            try {
                checkOwner()
                actions.applyExecutionPatch(patch, RevertClock(expectedEpoch)).also { owner.ensureActive() }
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
        command { actions.setAcpConfigOption(configId, value) }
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
            client: BusinessHttpClient,
            turnErrors: TurnErrorSubscription,
            scope: CoroutineScope,
            agentId: AgentId,
            unarchiveIfNeeded: suspend () -> Unit,
            invalidate: (Throwable) -> Unit,
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val (httpBinding, workspace) = coroutineScope {
                val unarchive = async { unarchiveIfNeeded() }
                val workspace = async { runtime.getWorkspace(agentId) }
                val binding = async {
                    scope.bindHttpRuntime(agentId, client, turnErrors, invalidate, reconnectNotifications)
                }
                unarchive.await()
                workspace.await().let { binding.await() to it }
            }
            val core = httpBinding.core
            val storage = httpBinding.storage
            val latest = storage.latestIndexFlow
            val terminals = MutableStateFlow<Map<Int, EnvironmentTerminalSummary>>(emptyMap())
            val terminalsLoadState = MutableStateFlow<AgentShellSessionsLoadState>(AgentShellSessionsLoadState.Loading)
            scope.launch {
                try {
                    terminals.value = global.listEnvironmentTerminals(agentId = agentId).toAgentTerminalMap()
                    terminalsLoadState.value = AgentShellSessionsLoadState.Ready
                    global.listEnvironmentTerminalsFlow(agentId = agentId).collect {
                        terminals.value = it.toAgentTerminalMap()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    terminalsLoadState.value = AgentShellSessionsLoadState.Failed(
                        failure.businessDetailOr("Could not load terminal sessions."),
                    )
                }
            }
            val actions = object : SessionBindingActions {
                override suspend fun submit(content: List<ContentItem>) = httpBinding.submit(content)
                override suspend fun resume() = httpBinding.resume()
                override suspend fun stop() = httpBinding.stop()
                override suspend fun forcedCompact() = httpBinding.timelineControls.compact()
                    .requireApplied(httpBinding.timelineControls).headIndex
                override suspend fun clearPending() = httpBinding.timelineControls.clearPending()
                    .requireApplied(httpBinding.timelineControls).headIndex
                override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) =
                    httpBinding.submitAskUserAnswer(askId, response)
                override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
                    global.readEnvironmentTerminalOutput(ref, offset, limit)
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    global.killEnvironmentTerminal(ref)
                override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    httpBinding.timelineControls.revert(untilExclusive, RevertClock(selectedCacheNonce))
                override suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
                    core.switchExecution(
                        agentId, request.executionIntent(core.settings.value),
                        request.expectNonce?.toLong()?.let(::RevertClock) ?: core.subscriptions.head.value.revertClock,
                        core.acpConfigOptions,
                    )
                override suspend fun applyExecutionPatch(patch: ExecutionConfigurationIntent.Patch, expectedEpoch: RevertClock) =
                    core.switchExecution(agentId, patch, expectedEpoch, core.acpConfigOptions)
                override suspend fun renameSession(name: String) = runtime.renameSession(agentId, name)
                override suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption> {
                    val result = applyExecutionPatch(
                        ExecutionConfigurationIntent.Patch.AcpOption(configId, value),
                        core.subscriptions.head.value.revertClock,
                    )
                    if (result is ReconfigureAgentExecutionResult.Rejected) error(result.message ?: result.reason.name)
                    return core.acpConfigOptions.value
                }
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
                agent = httpBinding,
                running = core.subscriptions.turnState.projectState { it is TurnState.Active },
                environmentTerminals = terminals.asStateFlow(),
                environmentTerminalsLoadState = terminalsLoadState.asStateFlow(),
                settings = core.settings.asSuspendMutableStateFlow { expect, update ->
                    runSessionCommand(owner, invalidate, core) { runtime.compareAndSetSettings(agentId, expect, update) }
                },
                pendingSteer = httpBinding.pendingSteer,
                controls = core.subscriptions.controls,
                pendingAskUser = core.pendingAskUser,
                tokenCount = scope.auxiliaryVisibleValue(core.subscriptions.head, core.sync) { head ->
                    if (head.headIndex >= 0) storage.getLlmRequestMetaAtOrNull(head.headIndex) else null
                },
                latestResponseTpsSample = scope.observeLatestResponseTpsSample(storage, core.subscriptions.head, core.sync),
                initialWorkspace = workspace,
                owner = owner,
                actions = actions,
                invalidate = invalidate,
            )
        }

    }
}

private fun AgentTimelineControlOutcome.requireApplied(controls: AgentTimelineControls): TimelineHead = when (this) {
    is AgentTimelineControlOutcome.Applied -> head
    is AgentTimelineControlOutcome.Rejected -> throw io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected(error)
    AgentTimelineControlOutcome.Unknown -> throw io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcomeUnknown(
        checkNotNull(controls.feedback.value).commandId,
    )
}

internal fun List<EnvironmentTerminalSummary>.toAgentTerminalMap(): Map<Int, EnvironmentTerminalSummary> =
    filter { it.status != EnvironmentTerminalStatus.Disconnected }
        .associateBy { it.agentSessionId ?: it.sessionId }

private suspend fun <R> runSessionCommand(
    owner: Job,
    invalidate: (Throwable) -> Unit,
    core: BuiltInSessionCore? = null,
    action: suspend () -> R,
): R = coroutineScope {
    val caller = coroutineContext[Job]!!
    val detach = owner.invokeOnCompletion { caller.cancel() }
    try {
        owner.ensureActive()
        core?.commandEpoch()
        action()
    } catch (error: Throwable) {
        val reason = error.toKnownSessionRejectionOrNull() ?: error
        if (reason is AgentNotFound || reason is SessionNotFound) {
            invalidate(reason)
        }
        throw reason
    } finally {
        detach.dispose()
    }
}

internal fun Throwable.toKnownSessionRejectionOrNull(): Throwable? {
    val reported = (this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported ?: return null
    val rejection = reported.error
    if (rejection.effect != BusinessEffect.NotApplied) return null
    return when (rejection.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.CACHE_NONCE_MISMATCH -> CacheNonceMismatch()
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound()
        else -> null
    }?.also { it.addSuppressed(this) }
}

internal fun Throwable.businessDetailOr(fallback: String): String = "$fallback ${frontendDiagnostic()}"

/**
 * Loads the latest completed response or prompt turn with a speed sample.
 */
private fun CoroutineScope.observeLatestResponseTpsSample(
    storage: ObservableKodexAgentStorage,
    head: StateFlow<TimelineHead>,
    sync: StateFlow<AgentCoreSyncState>,
): StateFlow<ResponseTpsSample?> = auxiliaryVisibleValue(head, sync) { current ->
    if (current.headIndex < 0) null
    else (storage.getLastCommitsIn(
        0..current.headIndex, setOf(AgentCommitType.LlmRequestMetaResponse), 1, current.revertClock,
    ).lastOrNull()?.commit as? LlmRequestMeta.Response)
        ?.let { ResponseTpsSample(it.outputTokens, it.elapsedNanoseconds, it.timingScope) }
}

/**
 * Non-blocking, failure-isolated visible value for auxiliary projections (e.g. token count).
 * Starts as null while loading and never cancels the binding or fails the tab on auxiliary errors.
 */
private fun <T> CoroutineScope.auxiliaryVisibleValue(
    head: StateFlow<TimelineHead>,
    sync: StateFlow<AgentCoreSyncState>,
    read: suspend (TimelineHead) -> T?,
): StateFlow<T?> {
    val value = MutableStateFlow<T?>(null)
    launch {
        var lastLoaded: TimelineHead? = null
        combine(head, sync, ::Pair).collectLatest { (current, status) ->
            if (lastLoaded?.revertClock != current.revertClock) value.value = null
            if (status != AgentCoreSyncState.Ready || current == lastLoaded) return@collectLatest
            try {
                val loaded = read(current)
                if (head.value == current) {
                    value.value = loaded
                    lastLoaded = current
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An auxiliary read can fail without invalidating the core.
            }
        }
    }
    return value.asStateFlow()
}
