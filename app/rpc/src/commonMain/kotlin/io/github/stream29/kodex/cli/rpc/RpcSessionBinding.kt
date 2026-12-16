@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTerminalsLoadState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControls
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
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Instant

internal interface SessionBindingActions {
    suspend fun submit(content: List<ContentItem>)
    suspend fun resume()
    suspend fun stop()
    fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>
    suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
    suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId
    suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult
    suspend fun applyExecutionPatch(patch: ExecutionConfigurationIntent.Patch, expectedEpoch: RevertClock): ReconfigureAgentExecutionResult
    suspend fun renameSession(name: String)
}

internal data class TerminalSnapshot(
    val sessions: Map<EnvironmentTerminalRef, EnvironmentTerminalSummary> = emptyMap(),
    val status: AgentTerminalsLoadState = AgentTerminalsLoadState.Loading,
)

public actual class RpcSessionBinding private constructor(
    public actual val agentId: AgentId,
    public actual val storage: ObservableKodexAgentStorage,
    public actual val latestIndex: StateFlow<Int>,
    private val agent: HttpBoundAgent,
    public actual val running: StateFlow<Boolean>,
    internal val terminalSnapshot: StateFlow<TerminalSnapshot>,
    internal val retryTerminals: (AgentTerminalsLoadState.Failed) -> Unit,
    public actual val settings: SuspendMutableStateFlow<KodexAgentSettings>,
    public actual val pendingSteer: StateFlow<List<AgentCommit.Steerable>>,
    internal val controls: StateFlow<ControlsSnapshot>,
    public actual val tokenCount: StateFlow<LlmRequestMeta?>,
    public actual val latestResponseTpsSample: StateFlow<ResponseTpsSample?>,
    private val owner: Job,
    private val actions: SessionBindingActions,
    private val onSessionRenamed: () -> Unit,
    private val invalidate: (Throwable) -> Unit,
) {
    private val core = agent.core
    public actual val head: StateFlow<TimelineHead> = agent.subscriptions.head
    public actual val turnState: StateFlow<TurnState> = agent.subscriptions.turnState
    public actual val state: StateFlow<AgentStateSnapshot> = agent.state
    internal val timelineControls: AgentTimelineControls = agent.timelineControls
    internal val askUserUpdates = core.askUserUpdates
    internal val askUserTrackUpdates = core.askUserTrackUpdates
    public actual val environmentTerminals: StateFlow<Map<EnvironmentTerminalRef, EnvironmentTerminalSummary>> =
        terminalSnapshot.projectState { it.sessions }
    internal fun observeStreamingContent(cursor: StreamingCursor) = agent.subscriptions.observeStreamingContent(cursor)
    internal suspend fun submitAskUserAnswer(askId: AskId, request: BusinessRequests.SubmitAnswer) =
        command { agent.submitAskUserAnswer(askId, request) }
    internal suspend fun admitSubmit(request: TurnControlRequests.Submit) = command { agent.admitSubmit(request) }
    public actual val llmRequestMeta: StateFlow<LlmRequestMeta?> = tokenCount
    public actual val acpConfigOptions: StateFlow<List<AcpConfigOption>> = core.acpConfigOptions

    public actual fun ensureActive(): Unit = owner.ensureActive()
    internal val coreSync = core.sync
    internal val recoveryEpoch = core.recoveryEpoch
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
    public actual fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
        command(requiresCore = false) { actions.followEnvironmentTerminalOutput(ref, offset).collect { emit(it) } }
    }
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

    public actual suspend fun renameSession(name: String): Unit =
        command {
            actions.renameSession(name)
            onSessionRenamed()
        }
    public actual suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId =
        command { actions.forkHistory(untilExclusive, selectedCacheNonce) }
    public actual suspend fun readCreatedAt(): Instant? =
        storage.getCommitAtOrBefore(0)?.createdAt?.takeIf { it != Instant.DISTANT_PAST }
    public actual suspend fun readUpdatedAt(): Instant? =
        latestIndex.value.takeIf { it >= 0 }?.let {
            storage.getCommitAtOrBefore(it)?.createdAt?.takeIf { ts -> ts != Instant.DISTANT_PAST }
        }

    internal companion object {
        @OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)
        suspend fun createFromHttp(
            global: GlobalBusiness,
            runtime: AgentBusiness,
            client: BusinessHttpClient,
            liveErrors: SharedFlow<AgentTurnError>? = null,
            scope: CoroutineScope,
            agentId: AgentId,
            invalidate: (Throwable) -> Unit,
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
            onSessionRenamed: () -> Unit = {},
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val terminalOwner = Job(owner)
            val httpBinding = scope.bindHttpRuntime(
                agentId,
                client,
                liveErrors,
                { reason ->
                    terminalOwner.cancel()
                    invalidate(reason)
                },
                reconnectNotifications,
                runtime = runtime,
            )
            val core = httpBinding.core
            val storage = httpBinding.storage
            val latest = storage.latestIndexFlow
            val terminals = MutableStateFlow(TerminalSnapshot())
            val terminalRefresh = MutableStateFlow(0L)
            val terminalRoute = GlobalBusinessRoutes.listEnvironmentTerminalsFlow
            val terminalStream = "Terminal Sessions for Agent #${agentId.value}"
            fun publishFailure(failure: Throwable) {
                val status = AgentTerminalsLoadState.Failed(
                    failure.businessDetailOr("Could not load $terminalStream (${terminalRoute.id} ${terminalRoute.pathTemplate})."),
                )
                terminals.update { it.copy(status = status) }
            }
            CoroutineScope(scope.coroutineContext + terminalOwner).launch {
                terminals.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { visible ->
                    if (!visible) return@collectLatest
                    try {
                        terminalRefresh.collectLatest {
                            terminals.update { it.copy(status = AgentTerminalsLoadState.Loading) }
                            resilientRpcFlow(
                                terminalStream,
                                { global.listEnvironmentTerminalsFlow(agentId = agentId) },
                                reconnectNotifications,
                                route = terminalRoute,
                                onInterrupted = { failure, retry -> if (!retry) publishFailure(failure) },
                                onSustained = ::publishFailure,
                                onStopped = ::publishFailure,
                            ).collect {
                                terminals.value = TerminalSnapshot(
                                    it.associateBy(EnvironmentTerminalSummary::ref), AgentTerminalsLoadState.Loaded,
                                )
                            }
                        }
                    } finally {
                        terminals.value = TerminalSnapshot()
                    }
                }
            }
            val actions = object : SessionBindingActions {
                override suspend fun submit(content: List<ContentItem>) = httpBinding.submit(content)
                override suspend fun resume() = httpBinding.resume()
                override suspend fun stop() = httpBinding.stop()
                override fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong) =
                    global.followEnvironmentTerminalOutput(ref, offset)
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    global.killEnvironmentTerminal(ref)
                override suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
                    core.switchExecution(
                        agentId, request.executionIntent(core.settings.value),
                        request.expectNonce?.toLong()?.let(::RevertClock) ?: core.subscriptions.head.value.revertClock,
                        global::validateDirectory,
                    )
                override suspend fun applyExecutionPatch(patch: ExecutionConfigurationIntent.Patch, expectedEpoch: RevertClock) =
                    core.switchExecution(agentId, patch, expectedEpoch, global::validateDirectory)
                override suspend fun renameSession(name: String) = runtime.renameSession(agentId, name)
            }
            return RpcSessionBinding(
                agentId = agentId,
                storage = storage,
                latestIndex = latest,
                agent = httpBinding,
                running = core.subscriptions.turnState.projectState { it is TurnState.Active },
                terminalSnapshot = terminals.asStateFlow(),
                retryTerminals = { failure ->
                    if (terminalOwner.isActive && terminals.value.status === failure) terminalRefresh.update { it + 1 }
                },
                settings = core.settings.asSuspendMutableStateFlow { expect, update ->
                    runSessionCommand(owner, invalidate, core) { runtime.compareAndSetSettings(agentId, expect, update) }
                },
                pendingSteer = httpBinding.pendingSteer,
                controls = core.subscriptions.controls,
                tokenCount = scope.auxiliaryVisibleValue(core.subscriptions.head, core.sync, core.recoveryEpoch) { head ->
                    if (head.headIndex >= 0) storage.getLlmRequestMetaAtOrNull(head.headIndex) else null
                },
                latestResponseTpsSample = scope.observeLatestResponseTpsSample(storage, core.subscriptions.head, core.sync, core.recoveryEpoch),
                owner = owner,
                actions = actions,
                onSessionRenamed = onSessionRenamed,
                invalidate = invalidate,
            )
        }

    }
}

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
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound(this)
        BusinessErrorCode.CACHE_NONCE_MISMATCH -> CacheNonceMismatch(this)
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound(this)
        else -> null
    }
}

internal fun Throwable.businessDetailOr(fallback: String): String = "$fallback ${frontendDiagnostic()}"

/**
 * Loads the latest completed response or prompt turn with a speed sample.
 */
private fun CoroutineScope.observeLatestResponseTpsSample(
    storage: ObservableKodexAgentStorage,
    head: StateFlow<TimelineHead>,
    sync: StateFlow<AgentCoreSyncState>,
    recoveryEpoch: StateFlow<Long>,
): StateFlow<ResponseTpsSample?> = auxiliaryVisibleValue(head, sync, recoveryEpoch) { current ->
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
    recoveryEpoch: StateFlow<Long>,
    read: suspend (TimelineHead) -> T?,
): StateFlow<T?> {
    val value = MutableStateFlow<T?>(null)
    launch {
        var lastLoaded: TimelineHead? = null
        combine(head, sync, recoveryEpoch, ::Triple).collectLatest { (current, status, _) ->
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
