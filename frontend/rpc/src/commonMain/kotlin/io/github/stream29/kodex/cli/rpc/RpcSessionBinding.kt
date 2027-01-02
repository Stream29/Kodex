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
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminalsLoadState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControls
import io.github.stream29.kodex.frontend.component.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryProjectionPort
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
import io.github.stream29.kodex.frontend.rpc.projection.PersonalAcpOptionsState
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceAgentRecord
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionState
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
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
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
    fun followEnvironmentTerminalOutput(ref: ScriptRunRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame>
    suspend fun killEnvironmentTerminal(ref: ScriptRunRef)
    suspend fun forkHistory(untilExclusive: Long, expectedRevertClock: Long): AgentId
    suspend fun applyExecutionIntent(intent: ExecutionConfigurationIntent, expectedRevertClock: RevertClock, resume: Boolean?): ReconfigureAgentExecutionResult
}

internal data class TerminalSnapshot(
    val sessions: Map<ScriptRunRef, EnvironmentTerminalSummary> = emptyMap(),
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
    private val invalidate: (Throwable) -> Unit,
) {
    private val core = agent.core
    val observedRunning = core.observedRunning
    lateinit var summaryName: StateFlow<String>
    val settings: StateFlow<KodexAgentSettings> = core.settings
    val projection: HistoryProjectionPort = agent.projection
    internal val contextAxis: ContextAxisInspectionPort = agent.contextAxis
    internal val contextSourcesAccess: ContextSourcesBindingAccess = agent.contextSourcesAccess
    internal val contextCurrentSources: ContextCurrentSourcesCoordinator = agent.contextCurrentSources
    val publishedCore: StateFlow<AgentSnapshotResult?> = agent.publishedCore
    val initialOpen: AgentSnapshotResult.Open = agent.initialOpen
    val head: StateFlow<TimelineHead> = agent.subscriptions.head
    val turnState: StateFlow<TurnState> = agent.subscriptions.turnState
    val state: StateFlow<AgentStateSnapshot> = agent.state
    val pendingSnapshotIndex: StateFlow<Long?> = core.parkedStopSnapshot.projectState { it?.core?.pendingSnapshotIndex }
    internal val timelineControls: AgentTimelineControls = agent.timelineControls
    internal val askUserTrackUpdates = core.askUserTrackUpdates
    val environmentTerminals: StateFlow<Map<ScriptRunRef, EnvironmentTerminalSummary>> =
        terminalSnapshot.projectState { it.sessions }
    internal fun observeStreamingContent(cursor: StreamingCursor) = agent.subscriptions.observeStreamingContent(cursor)
    internal suspend fun submitAskUserAnswer(askId: AskId, request: BusinessRequests.SubmitAnswer) =
        command(requiresCore = false) { agent.submitAskUserAnswer(askId, request) }
    internal suspend fun admitSubmit(request: TurnControlRequests.Submit) = command { agent.admitSubmit(request) }
    val llmRequestMeta: StateFlow<LlmRequestMeta?> = publishedCore.projectState { it?.core?.llmRequestMeta }
    val tokenCount: StateFlow<LlmRequestMeta?> = llmRequestMeta
    val latestResponseTpsSample: StateFlow<ResponseTpsSample?> = publishedCore.projectState { snapshot ->
        snapshot?.core?.latestResponseTpsSample?.let {
            ResponseTpsSample(
                outputTokens = it.outputTokens,
                elapsedNanoseconds = it.elapsedNanoseconds,
                timingScope = it.timingScope,
                estimateMode = it.estimateMode,
                decodeTps = it.decodeTps,
                effectiveE2eTps = it.effectiveE2eTps,
                fixedOverheadNs = it.fixedOverheadNs,
                windowSampleCount = it.windowSampleCount,
            )
        }
    }
    val acpConfigOptions: StateFlow<List<AcpConfigOption>> = core.acpConfigOptions
    internal val detailFrame: StateFlow<AgentDetailFrame?> = core.detailFrame
    internal val acpOptionsState: StateFlow<PersonalAcpOptionsState> = core.acpOptionsState
    internal val unifiedAgentRecord: StateFlow<WorkspaceAgentRecord?> = core.unifiedAgentRecord
    internal val displayRunning: StateFlow<Boolean> = core.displayRunning
    internal val isInternallyBusy: Boolean get() = core.isInternallyBusy
    internal fun setForeground(foreground: Boolean) = core.setForeground(foreground)
    internal fun attachWorkspaceProjection(source: StateFlow<WorkspaceProjectionState>?) =
        core.attachWorkspaceProjection(source)
    internal fun attachUnifiedProjection(source: StateFlow<WorkspaceAgentRecord?>?) =
        core.attachUnifiedProjection(source)

    internal val isActive: Boolean get() = owner.isActive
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

    suspend fun resume(): Unit = command { actions.resume() }
    fun captureStopTarget(): AgentControlStopRequest? = agent.captureStopTarget()
    suspend fun stop(request: AgentControlStopRequest): StopResult = command { actions.stop(request) }
    fun followEnvironmentTerminalOutput(ref: ScriptRunRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
        command(requiresCore = false) { actions.followEnvironmentTerminalOutput(ref, offset).collect { emit(it) } }
    }
    suspend fun killEnvironmentTerminal(ref: ScriptRunRef): Unit =
        command(requiresCore = false) { actions.killEnvironmentTerminal(ref) }
    suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult =
        applyExecutionIntent(
            executionTarget(request.targetCwd, request.targetProviderConfig),
            request.resume,
            request.expectedRevertClock?.toLong() ?: head.value.revertClock.value,
        )
    internal suspend fun applyExecutionIntent(
        intent: ExecutionConfigurationIntent,
        resume: Boolean?,
        expectedRevertClock: Long = head.value.revertClock.value,
        checkOwner: () -> Unit = {},
    ): ReconfigureAgentExecutionResult = command {
        checkOwner()
        actions.applyExecutionIntent(intent, RevertClock(expectedRevertClock), resume).also { owner.ensureActive() }
    }

    suspend fun renameAgent(action: suspend () -> Unit): Unit =
        command(requiresCore = false) { action() }
    suspend fun forkHistory(untilExclusive: Long, expectedRevertClock: Long): AgentId =
        command { actions.forkHistory(untilExclusive, expectedRevertClock) }
    suspend fun readCreatedAt(): Instant? =
        initialOpen.metadata.selected.createdAt?.takeUnless { it == Instant.DISTANT_PAST }
    suspend fun readUpdatedAt(): Instant? =
        publishedCore.value?.core?.updatedAt?.takeUnless { it == Instant.DISTANT_PAST }

    internal companion object {
        suspend fun createFromHttp(
            global: GlobalBusiness,
            runtime: AgentBusiness,
            liveErrors: SharedFlow<AgentTurnError>? = null,
            scope: CoroutineScope,
            agentId: AgentId,
            invalidate: (Throwable) -> Unit,
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
            historyCache: HistorySummaryCachePort? = null,
            contextAxisCache: ContextAxisCachePort? = null,
            workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
            unifiedProjection: StateFlow<WorkspaceAgentRecord?>? = null,
            initialForeground: Boolean = true,
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val terminalOwner = Job(owner)
            val httpBinding = scope.bindHttpRuntime(
                agentId = agentId,
                runtime = runtime,
                liveErrors = liveErrors,
                onOwnerInvalid = { reason ->
                    terminalOwner.cancel()
                    invalidate(reason)
                },
                notifications = reconnectNotifications,
                historyCache = historyCache,
                contextAxisCache = contextAxisCache,
                workspaceProjection = workspaceProjection,
                unifiedProjection = unifiedProjection,
                initialForeground = initialForeground,
            )
            val core = httpBinding.core
            val terminals = MutableStateFlow(TerminalSnapshot())
            val terminalRefresh = MutableStateFlow(0L)
            val terminalRoute = GlobalBusinessRoutes.listEnvironmentTerminalsFlow
            val terminalStream = "Script Runs for Agent #${agentId.value}"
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
                override fun followEnvironmentTerminalOutput(ref: ScriptRunRef, offset: ULong) =
                    global.followEnvironmentTerminalOutput(ref, offset)
                override suspend fun killEnvironmentTerminal(ref: ScriptRunRef) =
                    global.killEnvironmentTerminal(ref)
                override suspend fun forkHistory(untilExclusive: Long, expectedRevertClock: Long) =
                    global.forkAgentHistory(agentId, untilExclusive, expectedRevertClock)
                override suspend fun applyExecutionIntent(intent: ExecutionConfigurationIntent, expectedRevertClock: RevertClock, resume: Boolean?) =
                    core.switchExecution(agentId, intent, expectedRevertClock, resume)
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
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound(this)
        else -> null
    }
}

internal fun Throwable.businessDetailOr(fallback: String): String = "$fallback ${frontendDiagnostic()}"
