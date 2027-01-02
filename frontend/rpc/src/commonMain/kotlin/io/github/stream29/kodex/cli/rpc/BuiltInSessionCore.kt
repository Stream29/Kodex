package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveCancelReason
import io.github.stream29.kodex.agentturn.contract.LiveTurnPhase
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailAcpOptionsTransition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseInitialBackoff
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseMaxBackoff
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandObservation
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandSettlement
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentObservationRound
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlOutcomeUnknown
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryProjectionPort
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.AskUserTrackSnapshot
import io.github.stream29.kodex.frontend.component.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
import io.github.stream29.kodex.frontend.rpc.projection.DefaultDetailIdleGraceDuration
import io.github.stream29.kodex.frontend.rpc.projection.PersonalAcpOptionsState
import io.github.stream29.kodex.frontend.rpc.projection.PersonalDetailBarrierTracker
import io.github.stream29.kodex.frontend.rpc.projection.PersonalDetailBarrierUnknown
import io.github.stream29.kodex.frontend.rpc.projection.PersonalDetailInputOutcome
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceAgentRecord
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceConnectionPhase
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionState
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal fun SharedFlow<AgentTurnError>.forAgent(agentId: AgentId): Flow<TurnError> =
    mapNotNull { if (it.agentId == agentId) it.error else null }

internal class BuiltInSessionCore(
    private val page: CoroutineScope,
    private val agentId: AgentId,
    val runtime: AgentBusiness,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    private val invalidate: (Throwable) -> Unit,
    private val jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
    private val notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    private val derivedRefreshWindow: Duration = DefaultDerivedRefreshWindow,
    private val initialWindow: InitialWindow = InitialWindow.Latest(HistoryPaging.InitialLoadSize),
    val historyCache: HistorySummaryCachePort? = null,
    val contextAxisCache: ContextAxisCachePort? = null,
    workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
    unifiedProjection: StateFlow<WorkspaceAgentRecord?>? = null,
    initialForeground: Boolean = true,
) {
    /**
     * Authoritative current-session projection state (§4.4, §6.3).
     *
     * - [confirmedHead] derives strictly from unified G168 `D/L` (personal) or target-scoped A72
     *   `AgentStateFrame` (non-personal / standalone) via [unifiedHead].
     * - Independent historical window reads (`(revertClock, cut, range)`) never overwrite or regress
     *   a newer current projection ([acceptWindow]).
     * - Disconnecting clears [round] and [detailReadyRoundToken], revoking write confirmation while
     *   retaining last displayable values ([published], [head], ACP options).
     * - Three-state A52 [AcpOptionsRevision] transitions drive [acpRefreshRequested] strictly on
     *   `Available` bridge replacement / `configRev` advance / recovery, and set
     *   [acpOptionsClearedByUnbound] ONLY on confirmed `Unbound` (never on `Unavailable` or disconnect).
     */
    private data class Projections(
        val unifiedHead: TimelineHead? = null,
        val published: AgentSnapshotResult? = null,
        val publishedWindowHead: TimelineHead? = null,
        val open: AgentSnapshotResult.Open? = null,
        val acpRefreshRequested: Long = 0L,
        val acpRefreshCovered: Long = 0L,
        val acpOptionsClearedByUnbound: Boolean = false,
        val round: Round? = null,
        val detailReadyRoundToken: Long? = null,
        val disconnected: AgentCoreSyncState = AgentCoreSyncState.Reconnecting,
    ) {
        val confirmedHead: TimelineHead? get() = unifiedHead
        val publishedDerivedHead: TimelineHead? get() = published?.head
        val head: TimelineHead? = confirmedHead.newest(publishedDerivedHead).newest(publishedWindowHead)
        val refreshTarget: TimelineHead?
            get() {
                val derived = published ?: return null
                val target = head ?: return null
                if (confirmedHead?.revertClock != target.revertClock) return null
                val acpDirty = !acpOptionsClearedByUnbound && acpRefreshRequested > acpRefreshCovered
                return target.takeIf { it != derived.head || acpDirty }
            }
        val writableRound: Round?
            get() = round?.takeIf {
                val confirmed = confirmedHead
                !it.failure.isCompleted &&
                    detailReadyRoundToken != null &&
                    confirmed != null &&
                    confirmed.revertClock == head?.revertClock &&
                    confirmed.revertClock == publishedDerivedHead?.revertClock
            }

        fun acceptWindow(next: TimelineHead): Projections {
            checkGeneration(next)
            val current = head
            // Older (revertClock, cut, range) history windows must never overwrite a newer current projection.
            if (current != null && next.revertClock == current.revertClock && next.headIndex <= current.headIndex) {
                return this
            }
            return copy(publishedWindowHead = publishedWindowHead.newest(next))
        }

        fun checkGeneration(next: TimelineHead) {
            val current = head ?: return
            if (next.revertClock.value < current.revertClock.value) {
                throw RevertClockMismatchException(next.revertClock, current.revertClock)
            }
        }
    }

    private val workspaceProjectionSource = MutableStateFlow<StateFlow<WorkspaceProjectionState>?>(workspaceProjection)
    private val unifiedProjectionSource = MutableStateFlow<StateFlow<WorkspaceAgentRecord?>?>(unifiedProjection)
    private val unifiedRecord = MutableStateFlow<WorkspaceAgentRecord?>(
        workspaceProjection?.value?.let { wsState ->
            wsState.agents[agentId]
                ?: wsState.nonPersonalTargets[agentId]?.projection?.let { projection ->
                    WorkspaceAgentRecord(durable = projection.durable, projection = projection)
                }
        } ?: unifiedProjection?.value,
    )
    internal val unifiedAgentRecord: StateFlow<WorkspaceAgentRecord?> = unifiedRecord.asStateFlow()

    private val foregroundIntent = MutableStateFlow(initialForeground)
    private val barrierUnknowns = MutableSharedFlow<PersonalDetailBarrierUnknown>(extraBufferCapacity = 64)
    private val detailTracker = PersonalDetailBarrierTracker(
        agentId = agentId,
        timerScope = page,
        idleGraceDuration = DefaultDetailIdleGraceDuration,
        onBarrierUnknown = { unknown -> barrierUnknowns.emit(unknown) },
        onAcpOptionsTransition = { transition -> handleAcpOptionsTransition(transition) },
    )

    private val projections = MutableStateFlow(
        Projections(unifiedHead = unifiedRecord.value?.durable?.head),
    )
    val publishedCore: StateFlow<AgentSnapshotResult?> = projections.projectState { it.published }
    val initialOpen: AgentSnapshotResult.Open get() = checkNotNull(projections.value.open)
    // Null until the first real live state. Keep the last sample across a disconnected round.
    private val observedTurn = MutableStateFlow<Boolean?>(
        when (unifiedRecord.value?.live) {
            is LiveTurnState.Active -> true
            is LiveTurnState.Idle -> false
            null -> null
        },
    )
    val observedRunning: StateFlow<Boolean?> = observedTurn.asStateFlow()
    private val turn = MutableStateFlow<TurnState>(
        unifiedRecord.value?.live?.toTurnState() ?: TurnState.NotActive,
    )
    private val activeTurnClock = MutableStateFlow<TurnClock?>(
        unifiedRecord.value?.let { record ->
            (record.live as? LiveTurnState.Active)?.turnClock
                ?: record.committedTurnClock.takeIf { it.value > 0L }
        },
    )
    /** Keep the last start even if the turn stops before admission returns or before a commit. */
    val lastActiveTurnClock: StateFlow<TurnClock?> = activeTurnClock.asStateFlow()
    private val latestDetailFrame = MutableStateFlow<AgentDetailFrame?>(null)
    internal val detailFrame: StateFlow<AgentDetailFrame?> = latestDetailFrame.asStateFlow()
    internal val acpOptionsState: StateFlow<PersonalAcpOptionsState> = detailTracker.acpOptionsState
    internal val isInternallyBusy: Boolean
        get() = latestDetailFrame.value?.let { it.internalActiveOrReserved || it.retainedOrClaimed } == true
    private val queue = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    private val initialized = CompletableDeferred<Unit>()
    val sync: StateFlow<AgentCoreSyncState> = projections.projectState {
        if (it.writableRound != null) AgentCoreSyncState.Ready else it.disconnected
    }
    private val mutableRecoveryEpoch = MutableStateFlow(0L)
    val recoveryEpoch: StateFlow<Long> = mutableRecoveryEpoch.asStateFlow()

    internal val displayRunning: StateFlow<Boolean> =
        combine(turn, unifiedRecord, projections) { currentTurn, unified, current ->
            currentTurn is TurnState.Active ||
                unified?.displayRunning == true ||
                current.published?.core?.state?.value?.durablePosition is AgentStateValue.AwaitPending
        }.stateIn(
            page,
            SharingStarted.Eagerly,
            turn.value is TurnState.Active || unifiedRecord.value?.displayRunning == true,
        )

    val subscriptions: AgentSessionSubscriptions = object : AgentSessionSubscriptions {
        override val head = projections.projectState { checkNotNull(it.head) }
        override val turnState = turn.asStateFlow()
        override val controls = queue.asStateFlow()
        override val turnErrors = liveErrors?.forAgent(agentId) ?: emptyFlow()
        override fun captureObservationRound(): AgentObservationRound {
            val round = activeRound()
            val detailToken = projections.value.detailReadyRoundToken
            return object : AgentObservationRound {
                override val lost: Deferred<*> = round.failure
                override fun ensureCurrent() {
                    check(round === activeRound() && projections.value.detailReadyRoundToken == detailToken) {
                        "The Agent subscriptions changed before admission."
                    }
                }
            }
        }
        override fun observeStreamingContent(cursor: StreamingCursor) =
            runtime.observeStreamingContent(agentId, cursor)
    }

    private val olderCache: OlderHistoryCacheCoordinator? = historyCache?.let { cache ->
        OlderHistoryCacheCoordinator(
            agentId = agentId,
            historyCache = cache,
            ensurePageActive = { page.coroutineContext.ensureActive() },
            isAuthorizedAndActive = {
                page.coroutineContext.isActive &&
                    notifications.authenticationExpired.value == null &&
                    !notifications.upgradeQuiesced.value
            },
            currentHead = { checkNotNull(projections.value.head) },
            checkGeneration = { next -> projections.value.checkGeneration(next) },
            acceptWindowHead = { next ->
                projections.update { it.acceptWindow(next) }
                contextAxisCoordinator.onGenerationChanged(next.revertClock)
                contextCurrentSourcesCoordinator.onGenerationChanged(next.revertClock)
            },
        )
    }

    val projection: HistoryProjectionPort = object : HistoryProjectionPort {
        override val agentId = this@BuiltInSessionCore.agentId
        override val head = subscriptions.head
        override val publishedCore = this@BuiltInSessionCore.publishedCore
        override val initialWindow: AgentHistoryResult.Window?
            get() {
                val current = projections.value
                val seed = current.open ?: return null
                if (seed.head.revertClock != current.head?.revertClock) return null
                return AgentHistoryResult.Window(seed.head, seed.window, seed.core.lastStreamInvalidatingIndex)
            }

        override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult {
            try {
                val coordinator = olderCache
                if (coordinator != null) {
                    when (query) {
                        is AgentHistoryQuery.Window -> {
                            val windowQuery = query.query
                            if (windowQuery is WindowQuery.Older) {
                                return coordinator.readOlder(windowQuery) { runtime.history(agentId, it) }
                            }
                        }
                        is AgentHistoryQuery.Group -> {
                            return coordinator.readGroup(query) { runtime.history(agentId, it) }
                        }
                        else -> Unit
                    }
                }
                page.coroutineContext.ensureActive()
                query.atHead?.let { currentHead().requireHistoryBoundary(it) }
                val result = runtime.history(agentId, query)
                currentCoroutineContext().ensureActive()
                page.coroutineContext.ensureActive()
                query.atHead?.let { check(result.head == it) { "History returned a different cut." } }
                if (result is AgentHistoryResult.Window || result is AgentHistoryResult.NoWindow) {
                    projections.update { it.acceptWindow(result.head) }
                    olderCache?.onGenerationChanged(result.head.revertClock)
                    contextAxisCoordinator.onGenerationChanged(result.head.revertClock)
                    contextCurrentSourcesCoordinator.onGenerationChanged(result.head.revertClock)
                } else {
                    projections.value.checkGeneration(result.head)
                }
                return result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                observeHistoryOrCoreFailureForContextInspection(query.atHead, failure)
                throw failure
            }
        }

        override fun onOlderResultSettled(result: AgentHistoryResult, accepted: Boolean) {
            olderCache?.onOlderResultSettled(result, accepted)
        }
    }

    private val contextSettlementGate: ContextInspectionSettlementGate = ContextInspectionSettlementGate()

    private val contextAxisCoordinator: ContextAxisCoordinator = ContextAxisCoordinator(
        agentId = agentId,
        projection = projection,
        contextAxisCache = contextAxisCache,
        ensureBindingActiveCheck = { page.coroutineContext.ensureActive() },
        isAuthorizedAndActive = {
            page.coroutineContext.isActive &&
                notifications.authenticationExpired.value == null &&
                !notifications.upgradeQuiesced.value
        },
        isAuthExpired = { notifications.authenticationExpired.value != null },
        isUpgradeQuiesced = { notifications.upgradeQuiesced.value },
        invokeContextSources = { query -> runtime.contextSources(agentId, query) },
        settlementGate = contextSettlementGate,
        onGenerationRejectedNotice = { rejectedClock ->
            convergeContextInspectionRevertClockMismatch(rejectedClock)
        },
    )
    val contextAxis: ContextAxisInspectionPort
        get() = contextAxisCoordinator
    val contextSourcesAccess: ContextSourcesBindingAccess
        get() = contextAxisCoordinator.contextSourcesAccess
    private val contextCurrentSourcesCoordinator: ContextCurrentSourcesCoordinator =
        ContextCurrentSourcesCoordinator(
            agentId = agentId,
            scope = page,
            runtime = runtime,
            currentHead = { checkNotNull(projections.value.head) },
            isBindingActive = { page.coroutineContext.isActive },
            isAuthorized = {
                page.coroutineContext.isActive && notifications.authenticationExpired.value == null
            },
            isUpgradeQuiesced = { notifications.upgradeQuiesced.value },
            settlementGate = contextSettlementGate,
            onAuthExpired = { failure ->
                olderCache?.clearAllState()
                convergeContextInspectionHardFailure(ContextAxisResetReason.AuthExpired)
                notifications.onAuthExpired(failure)
            },
            onUpgradeRequired = { _ ->
                olderCache?.clearAllState()
                convergeContextInspectionHardFailure(ContextAxisResetReason.UpgradeRequired)
            },
            onTargetUnavailable = { _ ->
                olderCache?.clearAllState()
                convergeContextInspectionHardFailure(ContextAxisResetReason.TargetUnavailable)
            },
            onRevertClockMismatch = { rejectedClock ->
                convergeContextInspectionRevertClockMismatch(rejectedClock)
            },
        )
    val contextCurrentSources: ContextCurrentSourcesCoordinator
        get() = contextCurrentSourcesCoordinator
    val acpConfigOptions: StateFlow<List<AcpConfigOption>> = projections.projectState { current ->
        if (current.acpOptionsClearedByUnbound) emptyList()
        else current.published?.core?.acpConfigOptions.orEmpty()
    }
    val state = publishedCore.projectState { checkNotNull(it).core.state }
    val settings = publishedCore.projectState { checkNotNull(it).core.settings }
    val askUserTrackUpdates = projections.projectState { current ->
        val clock = checkNotNull(current.head).revertClock
        AskUserTrackSnapshot(clock, current.published?.takeIf { it.head.revertClock == clock }?.core?.pendingAsk)
    }
    val parkedStopSnapshot: StateFlow<AgentSnapshotResult?> = projections.projectState { current ->
        val clock = current.head?.revertClock ?: return@projectState null
        current.published?.takeIf { snapshot ->
            snapshot.head.revertClock == clock &&
                snapshot.core.state.value.durablePosition is AgentStateValue.AwaitPending &&
                (snapshot.core.pendingSnapshotIndex ?: 0L) > 0L &&
                snapshot.core.pendingAsk == null
        }
    }

    init {
        val disposeContextSourcesReset = contextAxisCoordinator.contextSourcesAccess.registerResetListener { reason ->
            when (reason) {
                ContextAxisResetReason.PanelClosed -> contextCurrentSourcesCoordinator.onPanelClosed()
                ContextAxisResetReason.RevertClockChanged -> {
                    contextCurrentSourcesCoordinator.releaseSources()
                    projections.value.head?.let { current ->
                        contextCurrentSourcesCoordinator.onGenerationChanged(current.revertClock)
                    }
                }
                ContextAxisResetReason.AuthExpired ->
                    contextCurrentSourcesCoordinator.onHardReset(ContextCurrentSourcesFailure.Unauthenticated)
                ContextAxisResetReason.AccessDenied ->
                    contextCurrentSourcesCoordinator.onHardReset(ContextCurrentSourcesFailure.Forbidden)
                ContextAxisResetReason.UpgradeRequired ->
                    contextCurrentSourcesCoordinator.onHardReset(ContextCurrentSourcesFailure.UpgradeRequired)
                ContextAxisResetReason.TargetUnavailable ->
                    contextCurrentSourcesCoordinator.onHardReset(ContextCurrentSourcesFailure.TargetNotFound)
                ContextAxisResetReason.BindingClosed ->
                    contextCurrentSourcesCoordinator.close()
            }
        }
        page.coroutineContext[Job]?.invokeOnCompletion {
            disposeContextSourcesReset()
            olderCache?.clearAllState()
            contextAxisCoordinator.onBindingReset(ContextAxisResetReason.BindingClosed)
            contextCurrentSourcesCoordinator.close()
        }
        page.launch {
            foregroundIntent.collect { foreground ->
                detailTracker.setForeground(foreground)
            }
        }
        page.launch {
            combine(workspaceProjectionSource, unifiedProjectionSource) { ws, unified ->
                if (ws == null) unified else null
            }.distinctUntilChanged().collectLatest { source ->
                if (source == null) return@collectLatest
                source.collect { record ->
                    if (record != null) applyUnifiedRecord(record)
                }
            }
        }
        page.launch { coordinate() }.invokeOnCompletion { failure ->
            if (failure != null) {
                olderCache?.clearAllState()
                contextAxisCoordinator.onBindingReset(ContextAxisResetReason.BindingClosed)
                contextCurrentSourcesCoordinator.close()
                initialized.completeExceptionally(failure)
            }
        }
    }

    internal fun setForeground(foreground: Boolean) {
        foregroundIntent.value = foreground
    }

    internal fun attachWorkspaceProjection(source: StateFlow<WorkspaceProjectionState>?) {
        workspaceProjectionSource.value = source
        val wsState = source?.value ?: return
        val personal = wsState.agents[agentId]
        if (personal != null) {
            applyUnifiedRecord(personal)
        } else {
            wsState.nonPersonalTargets[agentId]?.projection?.let(::applyAgentProjection)
        }
    }

    internal fun attachUnifiedProjection(source: StateFlow<WorkspaceAgentRecord?>?) {
        unifiedProjectionSource.value = source
        if (workspaceProjectionSource.value == null) {
            source?.value?.let(::applyUnifiedRecord)
        }
    }

    suspend fun awaitInitial() = initialized.await()
    fun commandEpoch(): Any = activeRound()
    private fun activeRound(): Round {
        page.coroutineContext.ensureActive()
        return checkNotNull(projections.value.writableRound) {
            "The Agent subscriptions are not synchronized."
        }
    }

    suspend fun admit(write: suspend () -> TurnControlAccepted): TurnControlAccepted {
        activeRound()
        return write()
    }

    /**
     * Admits one control command and observes settlement strictly through [PersonalDetailBarrierTracker]
     * (§4.4):
     * - Pre-admission taps A54 `(agentId, commandId)` rejections and barrier `Unknown` outcomes.
     * - Installs a post-admission causal barrier (`admittedControlsVersion`) bound to the exact
     *   active A52 observation round so pre-admission cached frames never satisfy the barrier.
     * - Starts the 2s idle grace timer ONLY when `!internalActiveOrReserved && !retainedOrClaimed`
     *   holds at `queueVersion >= admittedControlsVersion` without `commandId`.
     * - Idle grace expiry or observation round loss ALWAYS resolves to
     *   [AgentTimelineControlOutcomeUnknown], never command success.
     */
    @OptIn(ExperimentalUuidApi::class)
    suspend fun <T> observeCommand(
        write: suspend (commandId: String, before: TimelineHead) -> TurnControlAccepted,
        extraObservation: StateFlow<*>? = null,
        evaluate: suspend (AgentCommandObservation) -> AgentCommandSettlement<T>,
    ): T = supervisorScope {
        val commandId = Uuid.random().toString()
        val round = activeRound()
        val detailRoundToken = requireNotNull(projections.value.detailReadyRoundToken) {
            "The Agent detail stream is not synchronized."
        }
        val before = subscriptions.head.value
        val queueBefore = requireNotNull(latestDetailFrame.value) {
            "The Agent detail frame is not initialized."
        }.queueVersion

        val rejection = CompletableDeferred<TurnError>()
        val barrierUnknown = CompletableDeferred<PersonalDetailBarrierUnknown>()
        val errorTap = launch(start = CoroutineStart.UNDISPATCHED) {
            subscriptions.turnErrors.collect { error ->
                if (error.commandId == commandId) rejection.complete(error)
            }
        }
        val unknownTap = launch(start = CoroutineStart.UNDISPATCHED) {
            barrierUnknowns.collect { unknown ->
                if (unknown.barrier.commandId == commandId) barrierUnknown.complete(unknown)
            }
        }
        var barrierRegistered = false
        try {
            check(round === activeRound() && projections.value.detailReadyRoundToken == detailRoundToken) {
                "The Agent subscriptions changed before admission."
            }
            val accepted = write(commandId, before)
            check(accepted.commandId == commandId) { "Admission returned a different command ID." }

            val postAdmitFrame = latestDetailFrame.value
            val admittedControlsVersion = if (
                postAdmitFrame != null &&
                projections.value.detailReadyRoundToken == detailRoundToken &&
                postAdmitFrame.queueVersion >= queueBefore &&
                postAdmitFrame.containsCommand(commandId)
            ) {
                postAdmitFrame.queueVersion
            } else if (queueBefore == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                queueBefore + 1L
            }

            val initialDecision = detailTracker.registerCommandBarrier(
                commandId = commandId,
                admittedControlsVersion = admittedControlsVersion,
                observationRoundToken = detailRoundToken,
            )
            barrierRegistered = true
            if (initialDecision is AgentDetailBarrierDecision.ObservationRoundLost) {
                throw AgentTimelineControlOutcomeUnknown(commandId)
            }

            val outcome = CompletableDeferred<T>()
            val settlement = launch {
                var seenQueued = false
                try {
                    combine(
                        subscriptions.head,
                        detailTracker.streamState,
                        subscriptions.turnState,
                        publishedCore,
                        extraObservation ?: flowOf(null),
                    ) { head, detailState, turnState, snapshot, _ ->
                        val activeFrame = (detailState as? AgentDetailStreamState.Ready)
                            ?.takeIf { it.observationRoundToken == detailRoundToken }
                            ?.currentFrame
                        val queued = activeFrame?.containsCommand(commandId) == true
                        seenQueued = seenQueued || queued
                        val leftQueue = activeFrame != null &&
                            activeFrame.queueVersion >= admittedControlsVersion &&
                            !queued &&
                            (seenQueued || activeFrame.queueVersion > admittedControlsVersion || activeFrame.isInternallyIdle)
                        AgentCommandObservation(
                            before = before,
                            head = head,
                            turnState = turnState,
                            publishedCore = snapshot,
                            leftQueue = leftQueue,
                        )
                    }.collectLatest { observation ->
                        val result = try {
                            evaluate(observation)
                        } catch (_: RevertClockMismatchException) {
                            AgentCommandSettlement.Pending
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            outcome.completeExceptionally(failure)
                            return@collectLatest
                        }
                        when (result) {
                            AgentCommandSettlement.Pending -> Unit
                            is AgentCommandSettlement.Settled -> outcome.complete(result.value)
                            AgentCommandSettlement.Unknown ->
                                outcome.completeExceptionally(AgentTimelineControlOutcomeUnknown(commandId))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    outcome.completeExceptionally(failure)
                }
            }
            try {
                select<T> {
                    rejection.onAwait { throw AgentTimelineControlRejected(it) }
                    barrierUnknown.onAwait { throw AgentTimelineControlOutcomeUnknown(commandId) }
                    round.failure.onAwait { throw AgentTimelineControlOutcomeUnknown(commandId) }
                    outcome.onAwait { it }
                }
            } finally {
                settlement.cancel()
            }
        } finally {
            errorTap.cancel()
            unknownTap.cancel()
            if (barrierRegistered) {
                withContext(NonCancellable) {
                    detailTracker.resolveCommandSettled(commandId)
                }
            }
        }
    }

    private fun handleAcpOptionsTransition(transition: AgentDetailAcpOptionsTransition) {
        when (transition) {
            is AgentDetailAcpOptionsTransition.Unbound -> {
                projections.update { latest ->
                    latest.copy(
                        acpOptionsClearedByUnbound = true,
                        acpRefreshCovered = latest.acpRefreshRequested,
                    )
                }
            }
            is AgentDetailAcpOptionsTransition.Unavailable -> {
                // Unavailable never clears prior ACP options or forges Unbound (§4.4).
            }
            is AgentDetailAcpOptionsTransition.Unchanged -> {
                projections.update { latest ->
                    if (latest.acpOptionsClearedByUnbound) latest.copy(acpOptionsClearedByUnbound = false) else latest
                }
            }
            is AgentDetailAcpOptionsTransition.InitialAvailable,
            is AgentDetailAcpOptionsTransition.Advanced,
            is AgentDetailAcpOptionsTransition.BridgeReplaced,
            is AgentDetailAcpOptionsTransition.Recovered,
            -> {
                projections.update { latest ->
                    latest.copy(
                        acpRefreshRequested = latest.acpRefreshRequested + 1L,
                        acpOptionsClearedByUnbound = false,
                    )
                }
            }
            is AgentDetailAcpOptionsTransition.SameBridgeRegression -> Unit
        }
    }

    private fun applyAgentProjection(projection: AgentProjection) {
        applyUnifiedRecord(WorkspaceAgentRecord(durable = projection.durable, projection = projection))
    }

    private fun applyUnifiedRecord(record: WorkspaceAgentRecord) {
        unifiedRecord.value = record
        val incomingHead = record.durable.head
        projections.update { previous ->
            val nextUnified = previous.unifiedHead.newest(incomingHead)
            val nextWindow = previous.publishedWindowHead?.takeUnless { window ->
                nextUnified != null && window.revertClock.value < nextUnified.revertClock.value
            }
            previous.copy(unifiedHead = nextUnified, publishedWindowHead = nextWindow)
        }
        projections.value.head?.let { current ->
            olderCache?.onGenerationChanged(current.revertClock)
            contextAxisCoordinator.onGenerationChanged(current.revertClock)
            contextCurrentSourcesCoordinator.onGenerationChanged(current.revertClock)
        }
        if (record.committedTurnClock.value > 0L) {
            activeTurnClock.update { prior ->
                if (prior == null || record.committedTurnClock.value > prior.value) record.committedTurnClock else prior
            }
        }
        when (val live = record.live) {
            is LiveTurnState.Active -> {
                activeTurnClock.update { prior ->
                    if (prior == null || live.turnClock.value >= prior.value) live.turnClock else prior
                }
                turn.value = live.toTurnState()
                observedTurn.value = true
            }
            is LiveTurnState.Idle -> {
                turn.value = TurnState.NotActive
                observedTurn.value = false
            }
            null -> {
                // Unconfirmed live discovery must never fabricate Idle; retain last displayable state.
            }
        }
    }

    private suspend fun coordinate() = coroutineScope {
        val outage = RpcOutage(this, notifications)
        var opening: Deferred<RoundFailure?>? = null
        try {
            val backoff = SessionRecoveryBackoff(jitter = jitter)
            val stopped = async { notifications.awaitStop() }
            var interrupted = false
            while (!notifications.isStopped) {
                val recovering = interrupted
                // An SSE disconnect must not cancel a valid in-flight cold read.
                if (!initialized.isCompleted && opening == null) {
                    opening = async {
                        try {
                            openSnapshot()
                            initialized.complete(Unit)
                            null
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            RoundFailure("initial snapshot", failure)
                        }
                    }
                }
                val round = Round()
                val attempt = async { runRound(outage, recovering, round) }
                val cold = opening
                val watching = cold?.let {
                    launch { it.await()?.let { failure -> round.failure.complete(failure) } }
                }
                val result = select<Pair<RoundFailure, Boolean>?> {
                    stopped.onAwait { null }
                    attempt.onAwait { it }
                }
                watching?.cancel()
                if (result == null) {
                    attempt.cancelAndJoin()
                    break
                }
                val (ended, healthy) = result
                if (cold != null && cold.isCompleted && (initialized.isCompleted || cold.await() === ended)) {
                    opening = null
                }
                val (stream, failure) = ended
                if (failure is ProjectionSourceChangedException) {
                    continue
                }
                if (notifications.upgradeQuiesced.value) break
                if (healthy) backoff.reset()
                if (failure.recoveryState() == null) {
                    if (failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
                        olderCache?.clearAllState()
                        contextAxisCoordinator.onBindingReset(ContextAxisResetReason.AuthExpired)
                        notifications.onAuthExpired(failure)
                        if (initialized.isCompleted && notifications.authenticationExpired.value != null) break
                    }
                    if (notifications.upgradeQuiesced.value) {
                        olderCache?.clearAllState()
                        contextAxisCoordinator.onBindingReset(ContextAxisResetReason.UpgradeRequired)
                        break
                    }
                    coreSyncLogger.warn(failure) { "Agent #${agentId.value} $stream observations stopped." }
                    val reason = when (failure.businessErrorCode) {
                        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound(failure)
                        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound(failure)
                        else -> failure
                    }
                    olderCache?.clearAllState()
                    contextAxisCoordinator.onBindingReset(reason.toContextAxisBindingResetReason())
                    initialized.completeExceptionally(reason)
                    invalidate(reason)
                    stopped.cancel()
                    return@coroutineScope
                }
                interrupted = true
                outage.interrupted("Agent #${agentId.value} $stream", failure)
                notifications.waitForRetry(backoff.next())
            }
            stopped.cancel()
            val upgrading = notifications.upgradeQuiesced.value
            projections.update {
                it.copy(
                    round = null,
                    detailReadyRoundToken = null,
                    disconnected = if (upgrading) it.disconnected else AgentCoreSyncState.Reconnecting,
                )
            }
            // Keep an opened binding alive for the host's exit drain, without admitting new commands.
            if (upgrading || (initialized.isCompleted && notifications.authenticationExpired.value != null)) {
                olderCache?.clearAllState()
                contextAxisCoordinator.onBindingReset(
                    if (upgrading) ContextAxisResetReason.UpgradeRequired else ContextAxisResetReason.AuthExpired,
                )
                opening?.cancelAndJoin()
                opening = null
                outage.close()
                awaitCancellation()
            }
            val expiredFailure = IllegalStateException(checkNotNull(notifications.authenticationExpired.value))
            olderCache?.clearAllState()
            contextAxisCoordinator.onBindingReset(ContextAxisResetReason.AuthExpired)
            initialized.completeExceptionally(expiredFailure)
            invalidate(expiredFailure)
        } finally {
            withContext(NonCancellable) {
                detailTracker.close()
            }
            olderCache?.clearAllState()
            contextAxisCoordinator.onBindingReset(ContextAxisResetReason.BindingClosed)
            opening?.cancel()
            outage.close()
        }
    }

    private suspend fun runRound(
        outage: RpcOutage,
        recovering: Boolean,
        round: Round,
    ): Pair<RoundFailure, Boolean> = coroutineScope {
        val attachedWorkspace = workspaceProjectionSource.value
        val haveHead = CompletableDeferred<Unit>()
        val haveTurn = CompletableDeferred<Unit>()
        val haveQueue = CompletableDeferred<Unit>()
        val derivedScheduler = createTrailingRefreshScheduler(
            scope = this,
            window = derivedRefreshWindow,
        ) {
            val current = projections.value
            val target = current.refreshTarget ?: return@createTrailingRefreshScheduler
            val requestedAtStart = current.acpRefreshRequested
            if (round.failure.isCompleted) return@createTrailingRefreshScheduler
            try {
                val result = runtime.snapshot(agentId, AgentSnapshotQuery.Core(target))
                currentCoroutineContext().ensureActive()
                if (round.failure.isCompleted) return@createTrailingRefreshScheduler
                check(result is AgentSnapshotResult.Core && result.head == target)
                projections.update { latest ->
                    latest.checkGeneration(target)
                    val nextPublished = if (latest.published == null || target.isNewerOrEqual(latest.published.head)) {
                        result
                    } else {
                        latest.published
                    }
                    latest.copy(
                        published = nextPublished,
                        acpRefreshCovered = maxOf(latest.acpRefreshCovered, requestedAtStart),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                observeHistoryOrCoreFailureForContextInspection(target, failure)
                if (!failure.isHeadMismatch()) {
                    round.failure.complete(RoundFailure("state snapshot", failure))
                    return@createTrailingRefreshScheduler
                }
                // A higher index in the rejected generation is not evidence of a new branch.
                val rejected = target.revertClock.value
                if (checkNotNull(projections.value.head).revertClock.value > rejected) return@createTrailingRefreshScheduler
                val calibrated = withTimeoutOrNull(HeadCalibrationWait) {
                    projections.first { (it.confirmedHead?.revertClock?.value ?: rejected) > rejected }
                }
                if (calibrated == null) {
                    round.failure.complete(
                        RoundFailure(
                            "state snapshot",
                            BusinessCallException(
                                BusinessCallFailure.Transient,
                                "A67",
                                "Snapshot generation changed",
                                failure,
                            ),
                        ),
                    )
                }
            }
        }
        launch {
            // Re-evaluate after every publication, including Open and A68, and on round entry.
            haveHead.await()
            projections.collect { if (it.refreshTarget != null) derivedScheduler.requestRefresh() }
        }
        launch {
            haveHead.await()
            haveTurn.await()
            haveQueue.await()
            initialized.await()
            projections.update { it.copy(round = round, disconnected = AgentCoreSyncState.Reconnecting) }
            sync.first { it == AgentCoreSyncState.Ready }
            if (recovering) mutableRecoveryEpoch.value++
            outage.recovered()
            delay(BusinessSseKeepaliveInterval)
            round.healthy = true
        }
        launch {
            workspaceProjectionSource.first { it !== attachedWorkspace }
            round.failure.complete(RoundFailure("projection source", ProjectionSourceChangedException()))
        }

        // Personal A52 atomic detail stream wired strictly through PersonalDetailBarrierTracker (§4.4).
        launch {
            val route = StatelessAgentRoutes.controlsSnapshot
            val name = "${route.businessMethod} (${route.id} ${route.pathTemplate})"
            while (currentCoroutineContext().isActive && !round.failure.isCompleted) {
                if (!detailTracker.shouldObserve.value) {
                    projections.update { it.copy(detailReadyRoundToken = null) }
                    detailTracker.shouldObserve.first { it }
                    continue
                }
                val detailRoundToken = detailTracker.beginObservationRound()
                projections.update { it.copy(detailReadyRoundToken = null) }
                var demandDropped = false
                var streamFailure: Throwable? = null
                var terminalRejection: AgentDetailFrameRejection? = null
                var closedCleanly = false
                try {
                    coroutineScope {
                        val collector = launch {
                            try {
                                runtime.observeControlsSnapshot(agentId).collect { frame ->
                                    currentCoroutineContext().ensureActive()
                                    when (
                                        val outcome = detailTracker.onWireInput(
                                            detailRoundToken,
                                            AgentDetailWireInput.Frame(frame),
                                        )
                                    ) {
                                        is PersonalDetailInputOutcome.Applied -> {
                                            latestDetailFrame.value = frame
                                            queue.value = frame.controlsSnapshot
                                            projections.update { it.copy(detailReadyRoundToken = detailRoundToken) }
                                            haveQueue.complete(Unit)
                                        }
                                        is PersonalDetailInputOutcome.Rejected -> {
                                            terminalRejection = outcome.reason
                                            throw CancellationException("A52 detail frame rejected: ${outcome.reason}")
                                        }
                                        is PersonalDetailInputOutcome.RoundClosed -> {
                                            closedCleanly = true
                                            throw CancellationException("A52 detail round closed.")
                                        }
                                        PersonalDetailInputOutcome.StaleRoundIgnored -> {
                                            throw CancellationException("A52 detail round superseded.")
                                        }
                                    }
                                }
                                when (
                                    val eofOutcome = detailTracker.onWireInput(
                                        detailRoundToken,
                                        AgentDetailWireInput.EndOfStream,
                                    )
                                ) {
                                    is PersonalDetailInputOutcome.Rejected -> terminalRejection = eofOutcome.reason
                                    is PersonalDetailInputOutcome.RoundClosed -> closedCleanly = true
                                    else -> closedCleanly = true
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                streamFailure = failure
                            }
                        }
                        val demandWatcher = launch {
                            detailTracker.shouldObserve.first { !it }
                            demandDropped = true
                            collector.cancel()
                        }
                        try {
                            collector.join()
                        } finally {
                            demandWatcher.cancel()
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        projections.update { current ->
                            if (current.detailReadyRoundToken == detailRoundToken) {
                                current.copy(detailReadyRoundToken = null)
                            } else {
                                current
                            }
                        }
                        detailTracker.onObservationRoundLost(expectedRoundToken = detailRoundToken)
                    }
                }
                if (demandDropped && !detailTracker.shouldObserve.value) {
                    continue
                }
                val capturedFailure = streamFailure
                val capturedRejection = terminalRejection
                val cause = when {
                    capturedFailure != null -> capturedFailure
                    capturedRejection != null -> BusinessCallException(
                        BusinessCallFailure.Unconfirmed,
                        route.id,
                        "$name rejected by A52 contract: $capturedRejection",
                    )
                    closedCleanly -> BusinessCallException(
                        BusinessCallFailure.Transient,
                        route.id,
                        "$name ended (EOF)",
                    )
                    else -> BusinessCallException(
                        BusinessCallFailure.Transient,
                        route.id,
                        "$name observation round lost",
                    )
                }
                round.failure.complete(RoundFailure(name, cause))
                return@launch
            }
        }

        if (attachedWorkspace != null) {
            // Unified G168 D/L (personal) or workspace-tracked A72 (non-personal) drives confirmed head & live state.
            launch {
                var sawLivePhase = false
                attachedWorkspace.collect { wsState ->
                    val nonPersonal = wsState.nonPersonalTargets[agentId]
                    if (nonPersonal != null && agentId !in wsState.agents) {
                        if (nonPersonal.isDeleted) {
                            round.failure.complete(RoundFailure("agent state (A72)", AgentNotFound()))
                            return@collect
                        }
                        val npStop = nonPersonal.terminalStop
                        if (npStop != null) {
                            val cause = npStop.cause ?: BusinessCallException(
                                BusinessCallFailure.Transient,
                                StatelessAgentRoutes.agentState.id,
                                npStop.detail ?: "Non-personal agent state stream stopped (${npStop.reason})",
                            )
                            round.failure.complete(RoundFailure("agent state (A72)", cause))
                            return@collect
                        }
                        val npProjection = nonPersonal.projection
                        if (npProjection != null) {
                            applyAgentProjection(npProjection)
                            if (npProjection.durable.head.revertClock == projections.value.confirmedHead?.revertClock) {
                                haveHead.complete(Unit)
                            }
                            haveTurn.complete(Unit)
                        }
                        return@collect
                    }
                    val terminal = wsState.connection.terminalStop
                    if (terminal != null) {
                        val cause = terminal.cause ?: BusinessCallException(
                            BusinessCallFailure.Transient,
                            "G168",
                            terminal.detail ?: "Workspace stream stopped (${terminal.reason})",
                        )
                        round.failure.complete(RoundFailure("workspace projection (G168)", cause))
                        return@collect
                    }
                    if (wsState.connection.phase != WorkspaceConnectionPhase.Live) {
                        if (sawLivePhase) {
                            round.failure.complete(
                                RoundFailure(
                                    "workspace projection (G168)",
                                    BusinessCallException(
                                        BusinessCallFailure.Transient,
                                        "G168",
                                        "Workspace projection disconnected (${wsState.connection.phase})",
                                    ),
                                ),
                            )
                        }
                        return@collect
                    }
                    sawLivePhase = true
                    val record = wsState.agents[agentId]
                    val discoveryConfirmed = wsState.connection.isLiveDiscoveryConfirmedFor(agentId)
                    if (record != null) {
                        applyUnifiedRecord(record)
                        if (record.durable.head.revertClock == projections.value.confirmedHead?.revertClock) {
                            haveHead.complete(Unit)
                        }
                        if (record.projection != null) {
                            haveTurn.complete(Unit)
                        } else if (discoveryConfirmed) {
                            turn.value = TurnState.NotActive
                            observedTurn.value = false
                            haveTurn.complete(Unit)
                        }
                    } else if (discoveryConfirmed) {
                        turn.value = TurnState.NotActive
                        observedTurn.value = false
                        haveTurn.complete(Unit)
                        val publishedHead = projections.value.published?.head
                        if (publishedHead != null) {
                            projections.update { previous ->
                                if (previous.unifiedHead == null) previous.copy(unifiedHead = publishedHead) else previous
                            }
                            haveHead.complete(Unit)
                        }
                    }
                }
            }
            launch {
                initialized.await()
                val wsState = attachedWorkspace.value
                if (wsState.connection.phase == WorkspaceConnectionPhase.Live &&
                    wsState.agents[agentId] == null &&
                    wsState.nonPersonalTargets[agentId] == null &&
                    wsState.connection.isLiveDiscoveryConfirmedFor(agentId)
                ) {
                    val publishedHead = projections.value.published?.head
                    if (publishedHead != null) {
                        projections.update { previous ->
                            if (previous.unifiedHead == null) previous.copy(unifiedHead = publishedHead) else previous
                        }
                        haveHead.complete(Unit)
                    }
                }
            }
        } else {
            // Standalone / non-workspace binding driven strictly by target-scoped A72 (AgentStateFrame).
            launch {
                val route = StatelessAgentRoutes.agentState
                val name = "${route.businessMethod} (${route.id} ${route.pathTemplate})"
                var streamState: AgentStateStreamState = AgentStateStreamState.AwaitingSnapshot(
                    binding = AgentStateTargetBinding(targetAgentId = agentId),
                )
                try {
                    runtime.observeAgentState(agentId).collect { frame ->
                        currentCoroutineContext().ensureActive()
                        when (val step = reduceAgentStateWireInput(streamState, AgentStateWireInput.Frame(frame))) {
                            is AgentStateStreamStep.ReadyEstablished -> {
                                streamState = step.state
                                applyAgentProjection(step.state.projection)
                                if (step.state.projection.durable.head.revertClock == projections.value.confirmedHead?.revertClock) {
                                    haveHead.complete(Unit)
                                }
                                haveTurn.complete(Unit)
                            }
                            is AgentStateStreamStep.Updated -> {
                                streamState = step.state
                                applyAgentProjection(step.state.projection)
                                if (step.state.projection.durable.head.revertClock == projections.value.confirmedHead?.revertClock) {
                                    haveHead.complete(Unit)
                                }
                                haveTurn.complete(Unit)
                            }
                            is AgentStateStreamStep.ChildrenInvalidated -> {
                                streamState = step.state
                            }
                            is AgentStateStreamStep.Deleted -> {
                                streamState = step.state
                                round.failure.complete(RoundFailure(name, AgentNotFound()))
                                throw CancellationException("Agent #${agentId.value} deleted.")
                            }
                            is AgentStateStreamStep.KeepaliveIgnored -> {
                                streamState = step.state
                            }
                            is AgentStateStreamStep.Closed -> {
                                streamState = step.state
                                round.failure.complete(
                                    RoundFailure(
                                        name,
                                        BusinessCallException(BusinessCallFailure.Transient, route.id, "$name ended (EOF)"),
                                    ),
                                )
                                throw CancellationException("A72 stream closed.")
                            }
                            is AgentStateStreamStep.Rejected -> {
                                round.failure.complete(
                                    RoundFailure(
                                        name,
                                        BusinessCallException(
                                            BusinessCallFailure.Unconfirmed,
                                            route.id,
                                            "$name rejected by A72 contract: ${step.reason}",
                                        ),
                                    ),
                                )
                                throw CancellationException("A72 frame rejected: ${step.reason}")
                            }
                        }
                    }
                    val eof = reduceAgentStateWireInput(streamState, AgentStateWireInput.EndOfStream)
                    val detail = if (eof is AgentStateStreamStep.Rejected) {
                        "$name ended before snapshot (${eof.reason})"
                    } else {
                        "$name ended (EOF)"
                    }
                    round.failure.complete(
                        RoundFailure(
                            name,
                            BusinessCallException(BusinessCallFailure.Transient, route.id, detail),
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    round.failure.complete(RoundFailure(name, failure))
                }
            }
        }

        val failure = round.failure.await()
        derivedScheduler.close()
        coroutineContext.cancelChildren()
        projections.update {
            it.copy(
                round = null,
                detailReadyRoundToken = null,
                disconnected = failure.cause.recoveryState() ?: AgentCoreSyncState.Reconnecting,
            )
        }
        failure to round.healthy
    }

    private suspend fun openSnapshot() {
        val query = AgentSnapshotQuery.Open(initialWindow)
        var retried = false
        while (true) {
            try {
                val result = runtime.snapshot(agentId, query)
                currentCoroutineContext().ensureActive()
                check(result is AgentSnapshotResult.Open)
                projections.update { latest ->
                    val accepted = latest.acceptWindow(result.head)
                    val nextPublished = if (accepted.published == null || result.head.isNewerOrEqual(accepted.published.head)) {
                        result
                    } else {
                        accepted.published
                    }
                    accepted.copy(open = result, published = nextPublished)
                }
                return
            } catch (failure: Exception) {
                observeHistoryOrCoreFailureForContextInspection(null, failure)
                if (!failure.isHeadMismatch() || (initialWindow as? InitialWindow.Around)?.expectedClock != null) throw failure
                if (retried) {
                    throw BusinessCallException(BusinessCallFailure.Transient, "A67", "Snapshot generation changed", failure)
                }
                retried = true
            }
        }
    }

    /**
     * Converges known hard failures from main history `projection.read` (including Older/Group),
     * A68 axis/hover, and A67 Core reads into both Context Inspection domains without altering
     * main-area return values, exceptions, or recovery.
     */
    private fun observeHistoryOrCoreFailureForContextInspection(
        queryHead: TimelineHead?,
        failure: Throwable,
    ) {
        when {
            failure.isHeadMismatch() -> {
                val rejectedClock = queryHead?.revertClock
                    ?: (failure as? RevertClockMismatchException)?.expected
                    ?: projections.value.head?.revertClock
                convergeContextInspectionRevertClockMismatch(rejectedClock)
            }
            failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) -> {
                convergeContextInspectionHardFailure(ContextAxisResetReason.AuthExpired)
            }
            failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) -> {
                convergeContextInspectionHardFailure(ContextAxisResetReason.UpgradeRequired)
            }
            failure is AgentNotFound || failure is SessionNotFound ||
                failure.hasBusinessErrorCode(BusinessErrorCode.AGENT_NOT_FOUND) ||
                failure.hasBusinessErrorCode(BusinessErrorCode.SESSION_NOT_FOUND) -> {
                convergeContextInspectionHardFailure(ContextAxisResetReason.TargetUnavailable)
            }
            failure.hasBusinessErrorCode(BusinessErrorCode.FORBIDDEN) ||
                failure.hasBusinessErrorCode(BusinessErrorCode.FORBIDDEN_SCOPE) -> {
                convergeContextInspectionHardFailure(ContextAxisResetReason.AccessDenied)
            }
        }
    }

    private fun convergeContextInspectionHardFailure(reason: ContextAxisResetReason) {
        contextAxisCoordinator.onBindingReset(reason)
        contextSettlementGate.onHardReset()
    }

    private fun convergeContextInspectionRevertClockMismatch(rejectedClock: RevertClock?) {
        val clock = rejectedClock ?: projections.value.head?.revertClock ?: return
        val axisAffected = contextAxisCoordinator.onGenerationRejected(clock)
        val sourcesAffected = contextCurrentSourcesCoordinator.onGenerationRejected(clock)
        if (axisAffected || sourcesAffected) {
            contextSettlementGate.onHardReset()
        }
    }

    private class ProjectionSourceChangedException : Exception("Workspace projection source changed.")

    private data class RoundFailure(val stream: String, val cause: Throwable)

    private class Round {
        val failure = CompletableDeferred<RoundFailure>()
        var healthy = false
    }
}

private fun LiveTurnState.toTurnState(): TurnState = when (this) {
    is LiveTurnState.Idle -> TurnState.NotActive
    is LiveTurnState.Active -> TurnState.Active(
        leaseId = leaseId,
        turnClock = turnClock,
        phase = phase.toTurnPhase(streamRef),
    )
}

private fun LiveTurnPhase.toTurnPhase(streamRef: TurnStream?): TurnPhase = when (this) {
    LiveTurnPhase.Running -> TurnPhase.Running
    LiveTurnPhase.RequestLlm -> TurnPhase.RequestLlm(stream = streamRef)
    LiveTurnPhase.ExecuteTool -> TurnPhase.ExecuteTool
    LiveTurnPhase.Compacting -> TurnPhase.Compacting
    is LiveTurnPhase.Cancelling -> TurnPhase.Cancelling(
        when (reason) {
            LiveCancelReason.Cancelled -> TurnStopReason.Cancelled
            LiveCancelReason.Failed -> TurnStopReason.Failed("Turn failed.")
        },
    )
}

private fun TimelineHead.isNewerOrEqual(other: TimelineHead): Boolean =
    if (revertClock != other.revertClock) revertClock.value > other.revertClock.value
    else headIndex >= other.headIndex

private fun TimelineHead?.newest(other: TimelineHead?): TimelineHead? = when {
    this == null -> other
    other == null -> this
    revertClock != other.revertClock -> if (revertClock.value > other.revertClock.value) this else other
    headIndex >= other.headIndex -> this
    else -> other
}

internal class SessionRecoveryBackoff(
    private val initial: Duration = BusinessSseInitialBackoff,
    private val jitter: () -> Double,
) {
    private var base = initial

    fun next(): Duration =
        (base.coerceAtMost(BusinessSseMaxBackoff / 1.2) * jitter()).also {
            base = (base * 2).coerceAtMost(BusinessSseMaxBackoff)
        }

    fun reset() { base = initial }
}

private val DefaultDerivedRefreshWindow: Duration = 120.milliseconds
private val HeadCalibrationWait = 500.milliseconds

private fun Throwable.isHeadMismatch(): Boolean = when (this) {
    is RevertClockMismatchException -> true
    is BusinessCallException -> businessErrorCode == BusinessErrorCode.REVERT_CLOCK_MISMATCH
    else -> false
}

private val coreSyncLogger = KotlinLogging.logger {}

private fun Throwable.recoveryState(): AgentCoreSyncState? = when {
    businessErrorCode == BusinessErrorCode.BUSY -> AgentCoreSyncState.Busy
    isRetryableRpcRead() -> AgentCoreSyncState.Reconnecting
    else -> null
}
