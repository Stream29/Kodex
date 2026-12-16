package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcomeUnknown
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.app.agent.contract.AskUserTrackSnapshot
import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseInitialBackoff
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseMaxBackoff
import io.github.stream29.kodex.cli.history.HistoryProjectionPort
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal fun SharedFlow<AgentTurnError>.forAgent(agentId: AgentId): Flow<TurnError> =
    mapNotNull { if (it.agentId == agentId) it.error else null }

internal class BuiltInSessionCore(
    private val page: CoroutineScope,
    private val agentId: AgentId,
    client: BusinessHttpClient,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    private val invalidate: (Throwable) -> Unit,
    private val jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
    private val notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    val runtime: AgentBusiness = httpAgentBusiness(client),
    private val derivedRefreshWindow: Duration = DefaultDerivedRefreshWindow,
    private val initialWindow: InitialWindow = InitialWindow.Latest(HistoryPaging.InitialLoadSize),
) {
    /** Each read publishes at its own cut. Only A50 can acknowledge a generation for writes. */
    private data class Projections(
        val observedHead: TimelineHead? = null,
        val published: AgentSnapshotResult? = null,
        val publishedWindowHead: TimelineHead? = null,
        val open: AgentSnapshotResult.Open? = null,
        val round: Round? = null,
        val disconnected: AgentCoreSyncState = AgentCoreSyncState.Reconnecting,
    ) {
        val publishedDerivedHead get() = published?.head
        val head = observedHead.newest(publishedDerivedHead).newest(publishedWindowHead)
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
        override fun observeStreamingContent(cursor: StreamingCursor) =
            runtime.observeStreamingContent(agentId, cursor)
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
            page.coroutineContext.ensureActive()
            query.atHead?.let { currentHead().requireHistoryBoundary(it) }
            val result = runtime.history(agentId, query)
            currentCoroutineContext().ensureActive()
            page.coroutineContext.ensureActive()
            query.atHead?.let { check(result.head == it) { "History returned a different cut." } }
            if (result is AgentHistoryResult.Window) {
                projections.update { it.acceptWindow(result.head) }
            } else {
                projections.value.checkGeneration(result.head)
            }
            return result
        }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    val acpConfigOptions = publishedCore.map { observed ->
        val settings = observed?.core?.settings ?: return@map null
        (settings.runner as? AgentRunnerSettings.Acp)?.let { settings.cwd.environmentId to it.providerConfig.clientConfigId }
    }.distinctUntilChanged().transformLatest { clientKey ->
        emit(emptyList())
        if (clientKey != null) emitAll(resilientRpcFlow("ACP options", { runtime.observeAcpConfigOptions(agentId) }, notifications))
    }.stateIn(page, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), emptyList())
    val state = publishedCore.projectState { checkNotNull(it).core.state }
    val settings = publishedCore.projectState { checkNotNull(it).core.settings }
    val askUserUpdates = publishedCore.projectState { checkNotNull(it).core.ask }
    val askUserTrackUpdates = publishedCore.projectState {
        val observed = checkNotNull(it)
        AskUserTrackSnapshot(observed.head.revertClock, observed.core.ask)
    }
    val pendingAskUser = askUserUpdates.projectState { snapshot ->
        snapshot?.entries?.filter(AskUserEntry::isPending)?.minByOrNull(AskUserEntry::askId)
    }

    init {
        page.launch { coordinate() }.invokeOnCompletion { failure ->
            if (failure != null) initialized.completeExceptionally(failure)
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
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun observeCommand(
        commandId: String,
        write: suspend (TimelineHead) -> TurnControlAccepted,
        extraObservation: Flow<Any?>? = null,
        effect: suspend (before: TimelineHead, now: TimelineHead, turn: TurnState) -> Boolean,
    ): TimelineHead = supervisorScope {
        val round = activeRound()
        val before = subscriptions.head.value
        val queueBefore = subscriptions.controls.value.version
        val rejection = CompletableDeferred<TurnError>()
        val tap = launch(start = CoroutineStart.UNDISPATCHED) {
            subscriptions.turnErrors.collect { if (it.commandId == commandId) rejection.complete(it) }
        }
        try {
            check(round === activeRound()) { "The Agent subscriptions changed before admission." }
            val accepted = write(before)
            check(accepted.commandId == commandId) { "Admission returned a different command ID." }
            val settlement = async {
                var seenQueued = false
                combine(
                    subscriptions.head, subscriptions.controls, subscriptions.turnState,
                    publishedCore, extraObservation ?: flowOf(null),
                ) { head, queue, turn, _, _ ->
                    val queued = queue.commands.any { it.commandId == commandId }
                    seenQueued = seenQueued || queued
                    val left = !queued && (seenQueued || queue.version < queueBefore || queue.version - queueBefore >= 2)
                    Triple(head, turn, left)
                }.transformLatest { (head, turn, left) ->
                    if (head.revertClock != before.revertClock) throw AgentTimelineControlOutcomeUnknown(commandId)
                    val applied = try {
                        effect(before, head, turn)
                    } catch (_: RevertClockMismatchException) {
                        false
                    } catch (_: CacheNonceMismatch) {
                        false
                    }
                    if (applied) {
                        emit(head)
                    } else if (left && turn == TurnState.NotActive) {
                        // Claim precedes execution; Head and TurnErrors are independent of the queue.
                        delay(2.seconds)
                        throw AgentTimelineControlOutcomeUnknown(commandId)
                    }
                }.first()
            }
            try {
                select {
                    rejection.onAwait { throw AgentTimelineControlRejected(it) }
                    round.failure.onAwait { throw AgentTimelineControlOutcomeUnknown(commandId) }
                    settlement.onAwait { it }
                }
            } finally {
                settlement.cancel()
            }
        } finally {
            tap.cancel()
        }
    }

    private suspend fun coordinate() = coroutineScope {
        val outage = RpcOutage(this, notifications)
        var opening: Deferred<RoundFailure?>? = null
        try {
            val backoff = SessionRecoveryBackoff(jitter = jitter)
            val expired = async { notifications.authenticationExpired.filterNotNull().first() }
            var interrupted = false
            while (notifications.authenticationExpired.value == null) {
                val recovering = interrupted
                // An SSE disconnect must not cancel a valid in-flight cold read.
                if (!initialized.isCompleted && opening == null) {
                    opening = async {
                        try {
                            refreshSnapshot()
                            null
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            RoundFailure("initial snapshot", failure)
                        }
                    }
                }
                val cold = opening
                val attempt = async { runRound(outage, recovering, cold) }
                val result = select<Pair<RoundFailure, Boolean>?> {
                    expired.onAwait { null }
                    attempt.onAwait { it }
                }
                if (result == null) {
                    attempt.cancel()
                    break
                }
                val (ended, healthy) = result
                if (cold != null && cold.isCompleted && (initialized.isCompleted || cold.await() === ended)) {
                    opening = null
                }
                val (stream, failure) = ended
                if (healthy) backoff.reset()
                if (failure.recoveryState() == null) {
                    if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) notifications.onAuthExpired(failure)
                    coreSyncLogger.warn(failure) { "Agent #${agentId.value} $stream observations stopped." }
                    val reason = when (failure.businessErrorCode) {
                        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound(failure)
                        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound(failure)
                        else -> failure
                    }
                    initialized.completeExceptionally(reason)
                    invalidate(reason)
                    expired.cancel()
                    return@coroutineScope
                }
                interrupted = true
                outage.interrupted("Agent #${agentId.value} $stream", failure)
                notifications.waitForRetry(backoff.next())
            }
            expired.cancel()
            projections.update { it.copy(round = null, disconnected = AgentCoreSyncState.Reconnecting) }
            val expiredFailure = IllegalStateException(checkNotNull(notifications.authenticationExpired.value))
            initialized.completeExceptionally(expiredFailure)
            invalidate(expiredFailure)
        } finally {
            opening?.cancel()
            outage.close()
        }
    }

    private suspend fun runRound(
        outage: RpcOutage,
        recovering: Boolean,
        opening: Deferred<RoundFailure?>?,
    ): Pair<RoundFailure, Boolean> = coroutineScope {
        val round = Round()
        val haveHead = CompletableDeferred<Unit>()
        val haveTurn = CompletableDeferred<Unit>()
        val haveQueue = CompletableDeferred<Unit>()
        var cold = opening
        val derivedScheduler = createTrailingRefreshScheduler(
            scope = this,
            window = derivedRefreshWindow,
            initialDirty = cold != null,
        ) {
            try {
                val initial = cold
                if (initial != null) {
                    cold = null
                    initial.await()?.let { round.failure.complete(it) }
                } else {
                    refreshSnapshot(round)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                round.failure.complete(RoundFailure("state snapshot", failure))
            }
        }
        launch {
            // No new At while A50 is behind a newer Open/Window generation.
            haveHead.await()
            projections.projectState { current ->
                current.head?.takeIf {
                    current.observedHead?.revertClock == it.revertClock && current.publishedDerivedHead != it
                }
            }.collect { if (it != null) derivedScheduler.requestRefresh() }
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
            haveTurn.complete(Unit)
        }
        observe(StatelessAgentRoutes.headChanges, { runtime.observeHead(agentId) }) {
            projections.update { previous ->
                previous.copy(
                    observedHead = previous.observedHead.newest(it),
                    publishedWindowHead = previous.publishedWindowHead?.takeUnless { window ->
                        window.revertClock.value < it.revertClock.value
                    },
                )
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

    private suspend fun refreshSnapshot(round: Round? = null) {
        repeat(2) { attempt ->
            if (round?.failure?.isCompleted == true) return
            val current = projections.value
            val target = current.head
            val query = when {
                current.open == null -> AgentSnapshotQuery.Open(initialWindow)
                target == null || target == current.publishedDerivedHead -> return
                current.observedHead?.revertClock != target.revertClock -> return
                else -> AgentSnapshotQuery.Core(target)
            }
            try {
                val result = runtime.snapshot(agentId, query)
                currentCoroutineContext().ensureActive()
                if (round?.failure?.isCompleted == true) return
                when (query) {
                    is AgentSnapshotQuery.Open -> check(result is AgentSnapshotResult.Open)
                    is AgentSnapshotQuery.Core -> check(result is AgentSnapshotResult.Core && result.head == query.atHead)
                }
                projections.update { latest ->
                    latest.checkGeneration(result.head)
                    if (result is AgentSnapshotResult.Open) {
                        latest.acceptWindow(result.head).copy(open = result, published = result)
                    } else {
                        latest.copy(published = result)
                    }
                }
                initialized.complete(Unit)
                return
            } catch (failure: Exception) {
                if (!failure.isHeadMismatch()) throw failure
                if (query is AgentSnapshotQuery.Open && (query.window as? InitialWindow.Around)?.expectedClock != null) {
                    throw failure
                }
                if (attempt != 0) {
                    if (round != null && target != projections.value.head) return // A newer signal owns the trailing read.
                    throw BusinessCallException(BusinessCallFailure.Transient, "A67", "Snapshot generation changed", failure)
                }
            }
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

private fun Throwable.isHeadMismatch(): Boolean = when (this) {
    is RevertClockMismatchException, is CacheNonceMismatch -> true
    is BusinessCallException -> businessErrorCode == BusinessErrorCode.REVERT_CLOCK_MISMATCH
    else -> false
}

private val coreSyncLogger = KotlinLogging.logger {}

private fun Throwable.recoveryState(): AgentCoreSyncState? = when {
    businessErrorCode == BusinessErrorCode.BUSY -> AgentCoreSyncState.Busy
    isRetryableRpcRead() -> AgentCoreSyncState.Reconnecting
    else -> null
}
