package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.agent.contract.AgentTerminalsLoadState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControls
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.history.HistoryProjectionPort
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Instant

internal interface SessionBindingActions {
    suspend fun resume()
    suspend fun stop(request: AgentControlStopRequest): StopResult
    fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>
    suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
    suspend fun forkHistory(untilExclusive: Long, selectedCacheNonce: Long): AgentId
    suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult
    suspend fun applyExecutionIntent(intent: ExecutionConfigurationIntent, expectedEpoch: RevertClock, resume: Boolean): ReconfigureAgentExecutionResult
    suspend fun renameAgent(name: String)
}

internal data class TerminalSnapshot(
    val sessions: Map<EnvironmentTerminalRef, EnvironmentTerminalSummary> = emptyMap(),
    val status: AgentTerminalsLoadState = AgentTerminalsLoadState.Loading,
)

internal class RpcSessionBinding private constructor(
    val agentId: AgentId,
    private val agent: HttpBoundAgent,
    val running: StateFlow<Boolean>,
    internal val terminalSnapshot: StateFlow<TerminalSnapshot>,
    internal val retryTerminals: (AgentTerminalsLoadState.Failed) -> Unit,
    val pendingSteer: StateFlow<List<AgentCommit.Steerable>>,
    internal val controls: StateFlow<ControlsSnapshot>,
    private val owner: Job,
    private val actions: SessionBindingActions,
    private val onAgentRenamed: (String) -> Unit,
    private val invalidate: (Throwable) -> Unit,
) {
    private val core = agent.core
    val observedRunning = core.observedRunning
    lateinit var summaryName: StateFlow<String>
    val settings: StateFlow<KodexAgentSettings> = core.settings
    val projection: HistoryProjectionPort = agent.projection
    val publishedCore: StateFlow<AgentSnapshotResult?> = agent.publishedCore
    val initialOpen: AgentSnapshotResult.Open = agent.initialOpen
    val head: StateFlow<TimelineHead> = agent.subscriptions.head
    val turnState: StateFlow<TurnState> = agent.subscriptions.turnState
    val state: StateFlow<AgentStateSnapshot> = agent.state
    internal val timelineControls: AgentTimelineControls = agent.timelineControls
    internal val askUserUpdates = core.askUserUpdates
    internal val askUserTrackUpdates = core.askUserTrackUpdates
    internal val pendingAskUser = core.pendingAskUser
    val environmentTerminals: StateFlow<Map<EnvironmentTerminalRef, EnvironmentTerminalSummary>> =
        terminalSnapshot.projectState { it.sessions }
    internal fun observeStreamingContent(cursor: StreamingCursor) = agent.subscriptions.observeStreamingContent(cursor)
    internal suspend fun submitAskUserAnswer(askId: AskId, request: BusinessRequests.SubmitAnswer) =
        command(requiresCore = false) { agent.submitAskUserAnswer(askId, request) }
    internal suspend fun admitSubmit(request: TurnControlRequests.Submit) = command { agent.admitSubmit(request) }
    val llmRequestMeta: StateFlow<LlmRequestMeta?> = publishedCore.projectState { it?.core?.llmRequestMeta }
    val tokenCount: StateFlow<LlmRequestMeta?> = llmRequestMeta
    val latestResponseTpsSample: StateFlow<ResponseTpsSample?> = publishedCore.projectState { snapshot ->
        snapshot?.core?.latestResponseTpsSample?.let { ResponseTpsSample(it.outputTokens, it.elapsedNanoseconds, it.timingScope) }
    }
    val acpConfigOptions: StateFlow<List<AcpConfigOption>> = core.acpConfigOptions

    fun ensureActive(): Unit = owner.ensureActive()
    internal val coreSync = core.sync
    internal val recoveryEpoch = core.recoveryEpoch
    internal fun commandEpoch(): Any = core.commandEpoch()
    internal fun ensureCommandEpoch(epoch: Any?) {
        check(epoch === commandEpoch()) { "The Agent was resynchronized. Repeat the action using the current view." }
    }
    /** Reports against this exact binding generation, not whichever tab binding comes later. */
    internal fun failRecovery(failure: Throwable) { if (owner.isActive) invalidate(failure) }

    private suspend fun <R> command(requiresCore: Boolean = true, action: suspend () -> R): R = coroutineScope {
        val caller = coroutineContext[Job]!!
        val detach = owner.invokeOnCompletion { caller.cancel() }
        try {
            owner.ensureActive()
            if (requiresCore) core.commandEpoch()
            action()
        } catch (error: Throwable) {
            val reason = error.toKnownSessionRejectionOrNull() ?: error
            if (reason is AgentNotFound || reason is SessionNotFound) invalidate(reason)
            throw reason
        } finally {
            detach.dispose()
        }
    }

    suspend fun submit(content: List<ContentItem>): Unit =
        command { agent.submit(content) }
    suspend fun resume(): Unit = command { actions.resume() }
    fun captureStopTarget(): AgentControlStopRequest? = agent.captureStopTarget()
    suspend fun stop(request: AgentControlStopRequest): StopResult = command { actions.stop(request) }
    suspend fun stop(): StopResult = command {
        val request = captureStopTarget() ?: return@command StopResult.NoActiveWork
        actions.stop(request)
    }
    fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
        command(requiresCore = false) { actions.followEnvironmentTerminalOutput(ref, offset).collect { emit(it) } }
    }
    suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef): Unit =
        command(requiresCore = false) { actions.killEnvironmentTerminal(ref) }
    suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
        command { actions.reconfigureExecution(request) }
    internal suspend fun applyExecutionIntent(
        intent: ExecutionConfigurationIntent,
        resume: Boolean,
        expectedEpoch: Long = head.value.revertClock.value,
        checkOwner: () -> Unit = {},
    ): ReconfigureAgentExecutionResult = command {
        coroutineScope {
            val request = requireNotNull(coroutineContext[Job])
            val link = owner.invokeOnCompletion { request.cancel() }
            try {
                checkOwner()
                actions.applyExecutionIntent(intent, RevertClock(expectedEpoch), resume).also { owner.ensureActive() }
            } finally {
                link.dispose()
            }
        }
    }

    suspend fun renameAgent(name: String): Unit =
        command {
            actions.renameAgent(name)
            onAgentRenamed(name)
        }
    suspend fun forkHistory(untilExclusive: Long, selectedCacheNonce: Long): AgentId =
        command { actions.forkHistory(untilExclusive, selectedCacheNonce) }
    suspend fun readCreatedAt(): Instant? =
        initialOpen.metadata.selected.createdAt?.takeUnless { it == Instant.DISTANT_PAST }
    suspend fun readUpdatedAt(): Instant? =
        publishedCore.value?.core?.updatedAt?.takeUnless { it == Instant.DISTANT_PAST }

    internal companion object {
        suspend fun createFromHttp(
            global: GlobalBusiness,
            runtime: AgentBusiness,
            client: BusinessHttpClient,
            liveErrors: SharedFlow<AgentTurnError>? = null,
            scope: CoroutineScope,
            agentId: AgentId,
            invalidate: (Throwable) -> Unit,
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
            onAgentRenamed: (String) -> Unit = {},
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
                override suspend fun resume() = httpBinding.resume()
                override suspend fun stop(request: AgentControlStopRequest): StopResult = httpBinding.stop(request)
                override fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong) =
                    global.followEnvironmentTerminalOutput(ref, offset)
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    global.killEnvironmentTerminal(ref)
                override suspend fun forkHistory(untilExclusive: Long, selectedCacheNonce: Long) =
                    global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
                    core.switchExecution(
                        agentId, request.executionIntent(core.settings.value),
                        request.expectNonce?.toLong()?.let(::RevertClock) ?: core.subscriptions.head.value.revertClock,
                        resume = request.resume, validateEnvironmentDirectory = global::validateEnvironmentDirectory,
                    )
                override suspend fun applyExecutionIntent(intent: ExecutionConfigurationIntent, expectedEpoch: RevertClock, resume: Boolean) =
                    core.switchExecution(agentId, intent, expectedEpoch, resume, global::validateEnvironmentDirectory)
                override suspend fun renameAgent(name: String) = runtime.renameAgent(agentId, name)
            }
            return RpcSessionBinding(
                agentId = agentId,
                agent = httpBinding,
                running = core.subscriptions.turnState.projectState { it is TurnState.Active },
                terminalSnapshot = terminals.asStateFlow(),
                retryTerminals = { failure ->
                    if (terminalOwner.isActive && terminals.value.status === failure) terminalRefresh.update { it + 1 }
                },
                pendingSteer = httpBinding.pendingSteer,
                controls = core.subscriptions.controls,
                owner = owner,
                actions = actions,
                onAgentRenamed = onAgentRenamed,
                invalidate = invalidate,
            )
        }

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
