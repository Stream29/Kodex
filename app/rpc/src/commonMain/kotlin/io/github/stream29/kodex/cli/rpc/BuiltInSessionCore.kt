package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcomeUnknown
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.app.agent.contract.AskUserTrackSnapshot
import io.github.stream29.kodex.app.application.contract.TrailingRefreshScheduler
import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseInitialBackoff
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseMaxBackoff
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpCachedAgentStorage
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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

internal class BuiltInSessionCore(
    private val page: CoroutineScope,
    private val agentId: AgentId,
    client: BusinessHttpClient,
    private val errorSubscription: TurnErrorSubscription,
    private val invalidate: (Throwable) -> Unit,
    private val jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
    private val notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    val runtime: StatelessAgentBusiness = httpStatelessAgentBusiness(client),
    private val storageFactory: (() -> ObservableKodexAgentStorage)? = null,
    private val derivedRefreshWindow: Duration = DefaultDerivedRefreshWindow,
) {
    private data class Derived(
        val revertClock: RevertClock,
        val state: AgentStateSnapshot,
        val settings: KodexAgentSettings,
        val ask: AskUserSnapshot?,
    )

    private data class HeadObservation(
        val seq: Long = 0L,
        val head: TimelineHead? = null,
    )

    private val head = MutableStateFlow<TimelineHead?>(null)
    private val turn = MutableStateFlow<TurnState?>(null)
    private val activeTurnClock = MutableStateFlow<TurnClock?>(null)
    /** Keep the last start even if the turn stops before admission returns or before a commit. */
    val lastActiveTurnClock = activeTurnClock.asStateFlow()
    private val queue = MutableStateFlow<ControlsSnapshot?>(null)
    private val errors = MutableSharedFlow<TurnError>()
    private val derived = MutableStateFlow<Derived?>(null)
    private val available = MutableStateFlow<Round?>(null)
    private val initialized = CompletableDeferred<Unit>()
    private val mutableSync = MutableStateFlow(AgentCoreSyncState.Reconnecting)
    val sync = mutableSync.asStateFlow()
    private val mutableRecoveryEpoch = MutableStateFlow(0L)
    val recoveryEpoch: StateFlow<Long> = mutableRecoveryEpoch.asStateFlow()

    val subscriptions: AgentSessionSubscriptions = object : AgentSessionSubscriptions {
        override val head = this@BuiltInSessionCore.head.projectState { checkNotNull(it) }
        override val turnState = turn.projectState { checkNotNull(it) }
        override val controls = queue.projectState { checkNotNull(it) }
        override val turnErrors = errors.asSharedFlow()
        override fun observeStreamingContent(cursor: StreamingCursor) = checkedOutputAttempt(cursor) {
            runtime.observeStreamingContent(agentId, it)
        }
    }

    // The cache survives transport rounds. Only the durable RevertClock invalidates history.
    val storage by lazy {
        storageFactory?.invoke() ?: page.httpCachedAgentStorage(agentId, client, subscriptions.head) { Unit }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    val acpConfigOptions = derived.map { observed ->
        val settings = observed?.settings ?: return@map null
        (settings.runner as? AgentRunnerSettings.Acp)?.let { settings.cwd.environmentId to it.providerConfig.clientConfigId }
    }.distinctUntilChanged().transformLatest { clientKey ->
        emit(emptyList())
        if (clientKey != null) emitAll(resilientRpcFlow("ACP options", { runtime.observeAcpConfigOptions(agentId) }, notifications))
    }.stateIn(page, SharingStarted.Eagerly, emptyList())
    val state = derived.projectState { checkNotNull(it).state }
    val settings = derived.projectState { checkNotNull(it).settings }
    val askUserUpdates = derived.projectState { checkNotNull(it).ask }
    val askUserTrackUpdates = derived.projectState {
        val observed = checkNotNull(it)
        AskUserTrackSnapshot(observed.revertClock, observed.ask)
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
        return checkNotNull(available.value?.takeUnless { it.failure.isCompleted }) {
            "The Agent subscriptions are not synchronized."
        }
    }

    suspend fun admit(write: suspend () -> TurnControlAccepted): TurnControlAccepted {
        activeRound()
        return write()
    }

    /**
     * The local error collector starts before the request; the transport's registration
     * and queue snapshot are already required by activeRound(). Never replay an admission.
     */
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
            errors.collect { if (it.commandId == commandId) rejection.complete(it) }
        }
        try {
            check(round === activeRound()) { "The Agent subscriptions changed before admission." }
            val accepted = write(before)
            check(accepted.commandId == commandId) { "Admission returned a different command ID." }
            val settlement = async {
                var seenQueued = false
                combine(subscriptions.head, subscriptions.controls, subscriptions.turnState, extraObservation ?: flowOf(null)) { head, queue, turn, _ ->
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
        try {
            val backoff = SessionRecoveryBackoff(jitter = jitter)
            val expired = async { notifications.authenticationExpired.filterNotNull().first() }
            var interrupted = false
            while (notifications.authenticationExpired.value == null) {
                val recovering = interrupted
                val attempt = async { runRound(outage, recovering) }
                val result = select<Pair<RoundFailure, Boolean>?> {
                    expired.onAwait { null }
                    attempt.onAwait { it }
                }
                if (result == null) {
                    attempt.cancel()
                    break
                }
                val (ended, healthy) = result
                val (stream, failure) = ended
                if (healthy) backoff.reset()
                if (failure.recoveryState() == null) {
                    if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) notifications.onAuthExpired(failure)
                    coreSyncLogger.warn(failure) { "Agent #${agentId.value} $stream observations stopped." }
                    val reason = when (failure.businessErrorCode) {
                        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound().also { it.addSuppressed(failure) }
                        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound().also { it.addSuppressed(failure) }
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
            available.value = null
            mutableSync.value = AgentCoreSyncState.Reconnecting
            val expiredFailure = IllegalStateException(checkNotNull(notifications.authenticationExpired.value))
            initialized.completeExceptionally(expiredFailure)
            invalidate(expiredFailure)
        } finally {
            outage.close()
        }
    }

    private suspend fun runRound(outage: RpcOutage, recovering: Boolean): Pair<RoundFailure, Boolean> = coroutineScope {
        val round = Round()
        val localHead = MutableStateFlow(HeadObservation())
        val haveTurn = CompletableDeferred<Unit>()
        val haveQueue = CompletableDeferred<Unit>()
        val haveErrors = CompletableDeferred<Unit>()
        var lastLoadedKey: TimelineHead? = null
        var lastExhaustedMismatch: HeadObservation? = null
        lateinit var derivedScheduler: TrailingRefreshScheduler
        derivedScheduler = createTrailingRefreshScheduler(
            scope = this,
            window = derivedRefreshWindow,
            initialActive = true,
            initialDirty = false,
        ) {
            try {
                var mismatchRetried = false
                while (true) {
                    if (round.failure.isCompleted) return@createTrailingRefreshScheduler
                    val observed = localHead.value
                    val key = observed.head ?: return@createTrailingRefreshScheduler
                    if (key == lastLoadedKey) return@createTrailingRefreshScheduler
                    if (observed == lastExhaustedMismatch) return@createTrailingRefreshScheduler
                    val values = try {
                        loadDerived(storage, key)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (failure.isHeadMismatch()) {
                            if (!mismatchRetried) {
                                mismatchRetried = true
                                continue
                            }
                            lastExhaustedMismatch = observed
                            val latest = localHead.value
                            if (latest.head != null && latest.head != key && latest.head != lastLoadedKey) {
                                derivedScheduler.requestRefresh()
                            }
                            return@createTrailingRefreshScheduler
                        }
                        throw failure
                    }
                    haveErrors.await()
                    haveQueue.await()
                    haveTurn.await()
                    if (round.failure.isCompleted) return@createTrailingRefreshScheduler
                    val current = localHead.value
                    if (current.head != key) {
                        if (current.head != null && current.head != lastLoadedKey) {
                            derivedScheduler.requestRefresh()
                        }
                        return@createTrailingRefreshScheduler
                    }
                    derived.value = values
                    lastLoadedKey = key
                    lastExhaustedMismatch = null
                    if (available.value == null) {
                        available.value = round
                        mutableSync.value = AgentCoreSyncState.Ready
                        if (recovering) mutableRecoveryEpoch.value++
                        initialized.complete(Unit)
                        outage.recovered()
                        launch {
                            delay(BusinessSseKeepaliveInterval)
                            round.healthy = true
                        }
                    }
                    return@createTrailingRefreshScheduler
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                round.failure.complete(RoundFailure("state snapshot", failure))
            }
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
        observe(StatelessAgentRoutes.turnErrors, { errorSubscription.observe(agentId) { haveErrors.complete(Unit) } }) {
            check(haveErrors.isCompleted) { "TurnErrors was delivered before subscription registration." }
            errors.emit(it)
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
            head.value = it
            localHead.update { previous -> HeadObservation(previous.seq + 1L, it) }
            derivedScheduler.requestRefresh()
        }
        val failure = round.failure.await()
        derivedScheduler.close()
        available.value = null
        mutableSync.value = failure.cause.recoveryState() ?: AgentCoreSyncState.Reconnecting
        coroutineContext.cancelChildren()
        failure to round.healthy
    }

    private suspend fun loadDerived(storage: ObservableKodexAgentStorage, head: TimelineHead): Derived = coroutineScope {
        val state = async { runtime.getStateAt(AgentStatePosition(agentId, head.revertClock, head.headIndex)) }
        val settings = async {
            storage.getLastCommitsIn(0..head.headIndex, AgentCommitType.SettingsTypes, 1, head.revertClock)
                .lastOrNull()?.commit as? KodexAgentSettings
        }
        val ask = async {
            storage.getLastCommitsIn(0..head.headIndex, AgentCommitType.AskUserTypes, 1, head.revertClock)
                .lastOrNull()?.commit as? AskUserSnapshot
        }
        Derived(head.revertClock, state.await(), checkNotNull(settings.await()) { "Agent timeline is missing settings." }, ask.await())
    }

    private data class RoundFailure(val stream: String, val cause: Throwable)

    private class Round {
        val failure = CompletableDeferred<RoundFailure>()
        var healthy = false
    }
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
