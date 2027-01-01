package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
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
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandObservation
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandSettlement
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentObservationRound
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.AskUserTrackSnapshot
import io.github.stream29.kodex.frontend.component.agent.contract.observeAgentCommand
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.frontend.component.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseInitialBackoff
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseMaxBackoff
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryProjectionPort
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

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
) {
    /** Each read publishes at its own cut. Only A50 can acknowledge a generation for writes. */
    private data class Projections(
        val observedHead: TimelineHead? = null,
        val published: AgentSnapshotResult? = null,
        val publishedWindowHead: TimelineHead? = null,
        val open: AgentSnapshotResult.Open? = null,
        // A50 also invalidates unversioned ACP options. A read covers only frames seen at start.
        val arrivals: Long = 0,
        val covered: Long = 0,
        val round: Round? = null,
        val disconnected: AgentCoreSyncState = AgentCoreSyncState.Reconnecting,
    ) {
        val publishedDerivedHead get() = published?.head
        val head = observedHead.newest(publishedDerivedHead).newest(publishedWindowHead)
        val refreshTarget: TimelineHead? get() {
            val derived = published ?: return null
            val target = head ?: return null
            if (observedHead?.revertClock != target.revertClock) return null
            val acpDirty = derived.core.settings.runner is AgentRunnerSettings.Acp && arrivals > covered
            return target.takeIf { it != derived.head || acpDirty }
        }
        val writableRound get() = round?.takeIf {
            !it.failure.isCompleted && observedHead != null &&
                observedHead.revertClock == head?.revertClock &&
                observedHead.revertClock == publishedDerivedHead?.revertClock
        }

        fun acceptWindow(next: TimelineHead): Projections {
            checkGeneration(next)
            return copy(publishedWindowHead = publishedWindowHead.newest(next))
        }

        fun checkGeneration(next: TimelineHead) {
            val current = head ?: return
            if (next.revertClock.value < current.revertClock.value) {
                throw RevertClockMismatchException(next.revertClock, current.revertClock)
            }
        }
    }

    private val projections = MutableStateFlow(Projections())
    val publishedCore: StateFlow<AgentSnapshotResult?> = projections.projectState { it.published }
    val initialOpen: AgentSnapshotResult.Open get() = checkNotNull(projections.value.open)
    // Null until the first real A51 frame. Keep the last sample across a disconnected round.
    private val observedTurn = MutableStateFlow<Boolean?>(null)
    val observedRunning = observedTurn.asStateFlow()
    private val turn = MutableStateFlow<TurnState>(TurnState.NotActive)
    private val activeTurnClock = MutableStateFlow<TurnClock?>(null)
    /** Keep the last start even if the turn stops before admission returns or before a commit. */
    val lastActiveTurnClock = activeTurnClock.asStateFlow()
    private val queue = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    private val initialized = CompletableDeferred<Unit>()
    val sync = projections.projectState {
        if (it.writableRound != null) AgentCoreSyncState.Ready else it.disconnected
    }
    private val mutableRecoveryEpoch = MutableStateFlow(0L)
    val recoveryEpoch: StateFlow<Long> = mutableRecoveryEpoch.asStateFlow()

    val subscriptions: AgentSessionSubscriptions = object : AgentSessionSubscriptions {
        override val head = projections.projectState { checkNotNull(it.head) }
        override val turnState = turn.asStateFlow()
        override val controls = queue.asStateFlow()
        override val turnErrors = liveErrors?.forAgent(agentId) ?: emptyFlow()
        override fun captureObservationRound(): AgentObservationRound {
            val round = activeRound()
            return object : AgentObservationRound {
                override val lost: Deferred<*> = round.failure
                override fun ensureCurrent() {
                    check(round === activeRound()) { "The Agent subscriptions changed before admission." }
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
    val acpConfigOptions = publishedCore.projectState { it?.core?.acpConfigOptions.orEmpty() }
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
        page.launch { coordinate() }.invokeOnCompletion { failure ->
            if (failure != null) {
                olderCache?.clearAllState()
                contextAxisCoordinator.onBindingReset(ContextAxisResetReason.BindingClosed)
                contextCurrentSourcesCoordinator.close()
                initialized.completeExceptionally(failure)
            }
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

    /** Observe live rejections before admission, without waiting for a transport registration. */
    suspend fun <T> observeCommand(
        write: suspend (commandId: String, before: TimelineHead) -> TurnControlAccepted,
        extraObservation: StateFlow<*>? = null,
        evaluate: suspend (AgentCommandObservation) -> AgentCommandSettlement<T>,
    ): T = observeAgentCommand(
        observations = subscriptions,
        publishedCore = publishedCore,
        admit = write,
        extraObservation = extraObservation,
        evaluate = evaluate,
    )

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
                it.copy(round = null, disconnected = if (upgrading) it.disconnected else AgentCoreSyncState.Reconnecting)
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
        val haveHead = CompletableDeferred<Unit>()
        val haveTurn = CompletableDeferred<Unit>()
        val haveQueue = CompletableDeferred<Unit>()
        val derivedScheduler = createTrailingRefreshScheduler(
            scope = this,
            window = derivedRefreshWindow,
        ) {
            val current = projections.value
            val target = current.refreshTarget ?: return@createTrailingRefreshScheduler
            if (round.failure.isCompleted) return@createTrailingRefreshScheduler
            try {
                val result = runtime.snapshot(agentId, AgentSnapshotQuery.Core(target))
                currentCoroutineContext().ensureActive()
                if (round.failure.isCompleted) return@createTrailingRefreshScheduler
                check(result is AgentSnapshotResult.Core && result.head == target)
                projections.update { latest ->
                    latest.checkGeneration(target)
                    latest.copy(published = result, covered = maxOf(latest.covered, current.arrivals))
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
                    projections.first { (it.observedHead?.revertClock?.value ?: rejected) > rejected }
                }
                if (calibrated == null) {
                    round.failure.complete(RoundFailure("state snapshot", BusinessCallException(
                        BusinessCallFailure.Transient, "A67", "Snapshot generation changed", failure,
                    )))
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
        fun <T> observe(
            route: io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute<*, *, *>,
            stream: () -> Flow<T>, receive: suspend (T) -> Unit,
        ) = launch {
            val name = "${route.businessMethod} (${route.id} ${route.pathTemplate})"
            try {
                stream().collect(receive)
                round.failure.complete(RoundFailure(name, BusinessCallException(BusinessCallFailure.Transient, route.id, "$name ended (EOF)")))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                round.failure.complete(RoundFailure(name, failure))
            }
        }
        observe(StatelessAgentRoutes.controlsSnapshot, { runtime.observeControlsSnapshot(agentId) }) {
            queue.value = it
            haveQueue.complete(Unit)
        }
        observe(StatelessAgentRoutes.turnState, { runtime.observeTurnState(agentId) }) {
            if (it is TurnState.Active && it.turnClock != null) activeTurnClock.value = it.turnClock
            turn.value = it
            observedTurn.value = it is TurnState.Active
            haveTurn.complete(Unit)
        }
        var receivedFirstHeadFrame = false
        observe(StatelessAgentRoutes.headChanges, { runtime.observeHead(agentId) }) {
            val isColdFirstFrame = !receivedFirstHeadFrame && !recovering
            receivedFirstHeadFrame = true
            projections.update { previous ->
                previous.copy(
                    observedHead = previous.observedHead.newest(it),
                    arrivals = if (isColdFirstFrame) previous.arrivals else previous.arrivals + 1,
                    publishedWindowHead = previous.publishedWindowHead?.takeUnless { window ->
                        window.revertClock.value < it.revertClock.value
                    },
                )
            }
            projections.value.head?.let { current ->
                olderCache?.onGenerationChanged(current.revertClock)
                contextAxisCoordinator.onGenerationChanged(current.revertClock)
                contextCurrentSourcesCoordinator.onGenerationChanged(current.revertClock)
            }
            if (it.revertClock == projections.value.observedHead?.revertClock) haveHead.complete(Unit)
        }
        val failure = round.failure.await()
        derivedScheduler.close()
        coroutineContext.cancelChildren()
        projections.update {
            it.copy(round = null, disconnected = failure.cause.recoveryState() ?: AgentCoreSyncState.Reconnecting)
        }
        failure to round.healthy
    }

    private suspend fun openSnapshot() {
        val query = AgentSnapshotQuery.Open(initialWindow)
        var retried = false
        while (true) {
            val captured = projections.value.arrivals
            try {
                val result = runtime.snapshot(agentId, query)
                currentCoroutineContext().ensureActive()
                check(result is AgentSnapshotResult.Open)
                projections.update { latest ->
                    latest.acceptWindow(result.head).copy(
                        open = result, published = result, covered = maxOf(latest.covered, captured),
                    )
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

    private data class RoundFailure(val stream: String, val cause: Throwable)

    private class Round {
        val failure = CompletableDeferred<RoundFailure>()
        var healthy = false
    }
}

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
