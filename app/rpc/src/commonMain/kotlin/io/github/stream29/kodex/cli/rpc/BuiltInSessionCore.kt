package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseInitialBackoff
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseMaxBackoff
import io.github.stream29.kodex.rpc.client.http.InvalidSessionHttpReply
import io.github.stream29.kodex.rpc.client.http.builtInSessionObservations
import io.github.stream29.kodex.rpc.client.http.httpCachedAgentStorage
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class BuiltInSessionCore(
    private val page: CoroutineScope,
    private val agentId: AgentId,
    private val runtime: AgentBusiness,
    private val invalidate: (Throwable) -> Unit,
    private val jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
) {
    class Initial(
        val storage: ObservableKodexAgentStorage,
        val output: HttpOutput,
        val tokenCount: StateFlow<LlmRequestMeta?>,
        val latestResponseTpsSample: StateFlow<ResponseTpsSample?>,
    )

    private data class Timeline(val nonce: Long, val tail: Int)
    private data class Derived(val settings: KodexAgentSettings, val ask: AskUserEntry?)
    private data class Exit(val failure: Throwable, val healthy: Boolean)

    private val firstProjection = CompletableDeferred<Initial>()
    private val opened = MutableStateFlow(false)
    private val writable = MutableStateFlow<Round?>(null)
    private val historyEpoch = MutableStateFlow<Round?>(null)
    val readEpoch: StateFlow<Any?> = historyEpoch.asStateFlow()
    private val mutableSync = MutableStateFlow(AgentCoreSyncState.Ready)
    val sync: StateFlow<AgentCoreSyncState> = mutableSync.asStateFlow()
    private val timeline = MutableStateFlow<Timeline?>(null)
    private val snapshot = MutableStateFlow<AgentStateSnapshot?>(null)
    val state = snapshot.projectState { checkNotNull(it).toLegacyAgentStateValue() }
    private val mutableRunning = MutableStateFlow<Boolean?>(null)
    private val mutablePending = MutableStateFlow<List<AgentCommit.Steerable>?>(null)
    private val derived = MutableStateFlow<Derived?>(null)
    val running = mutableRunning.projectState { checkNotNull(it) }
    val pendingSteer = mutablePending.projectState { checkNotNull(it) }
    val settings = derived.projectState { checkNotNull(it).settings }
    val pendingAskUser = derived.projectState { checkNotNull(it).ask }

    init {
        page.launch { coordinate() }
    }

    suspend fun awaitInitial(): Initial = firstProjection.await()

    /** Set only after the original initial queries, including the unarchive receipt, succeed. */
    fun opened() { opened.value = true }

    fun commandEpoch(): Any = checkNotNull(writable.value) { "The Agent is not synchronized." }

    suspend fun rejectCommand(epoch: Any, failure: Throwable) {
        val round = writable.value?.takeIf { it === epoch } ?: return
        round.fail(failure)
    }

    private suspend fun coordinate() {
        val backoff = SessionRecoveryBackoff(jitter)
        var first = true
        while (true) {
            currentCoroutineContext().ensureActive()
            val exit = runRound(first)
            if (exit.healthy) backoff.reset()
            if (!opened.value || exit.failure.recoveryState() == null) {
                val failure = exit.failure
                logTerminal(failure)
                val reason = when (failure.errorCode()) {
                    BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
                    BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound()
                    else -> failure
                }
                firstProjection.completeExceptionally(reason)
                invalidate(reason)
                return
            }
            first = false
            delay(backoff.next())
        }
    }

    private suspend fun runRound(first: Boolean): Exit = coroutineScope {
        val round = Round(this)
        val reads = builtInSessionObservations(runtime, round::streamHealthy)
        round.launch {
            if (!first) verifyAdmission(reads)
            round.launch {
                while (true) {
                    delay(20.seconds)
                    renew(reads)
                }
            }
            val nonce = round.observe(first, { runtime.getCacheNonce(agentId) }) { reads.getCacheNonceFlow(agentId) }
            val tail = round.observe(first, { runtime.getLatestIndex(agentId) }) { reads.getLatestIndexFlow(agentId) }
            val state = round.observe(first, { runtime.getState(agentId) }, { snapshot.value = it }) {
                reads.getStateFlow(agentId)
            }
            val running = round.observe(first, { runtime.getRunningTurn(agentId) }, { mutableRunning.value = it }) {
                reads.getRunningTurnFlow(agentId)
            }
            val pending = round.observe(first, { runtime.getPendingSteer(agentId) }, { mutablePending.value = it }) {
                reads.getPendingSteerFlow(agentId)
            }

            val output = CompletableDeferred<HttpOutput>()
            if (first) round.launch {
                state.filterNotNull().first()
                round.apply {
                    val initial = checkNotNull(state.value)
                    snapshot.value = initial
                    output.complete(page.projectHttpOutput(agentId, runtime, initial, snapshot.filterNotNull()))
                }
            }
            val initialTimeline = Timeline(nonce.filterNotNull().first(), tail.filterNotNull().first())
            var initialStorage: ObservableKodexAgentStorage? = null
            var tokenCount: StateFlow<LlmRequestMeta?>? = null
            var latestResponseTpsSample: StateFlow<ResponseTpsSample?>? = null
            if (first) round.apply {
                timeline.value = initialTimeline
                historyEpoch.value = round
                val storage = page.httpCachedAgentStorage(
                    agentId, runtime, timeline.projectState { checkNotNull(it).nonce },
                    timeline.projectState { checkNotNull(it).tail },
                ) { historyEpoch.value }
                initialStorage = storage
                tokenCount = page.auxiliaryVisibleValue(storage, sync) { position ->
                    if (position >= 0) storage.getLlmRequestMetaAtOrNull(position) else null
                }
                latestResponseTpsSample = page.observeLatestResponseTpsSample(storage, sync)
            }

            combine(nonce.filterNotNull(), tail.filterNotNull()) { n, t -> Timeline(n, t) }.collectLatest { key ->
                val values = try {
                    loadDerived(reads, key)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (nonce.value != key.nonce || tail.value != key.tail) return@collectLatest
                    throw failure
                } ?: return@collectLatest
                // A10 overlaps the three other initial observations. On recovery the first
                // frame of each stream counts, including a frame equal to the retained value.
                state.filterNotNull().first()
                running.filterNotNull().first()
                pending.filterNotNull().first()
                val preview = if (first) output.await() else null
                round.apply {
                    if (nonce.value != key.nonce || tail.value != key.tail) return@apply
                    if (!round.published.value) {
                        snapshot.value = checkNotNull(state.value)
                        mutableRunning.value = checkNotNull(running.value)
                        mutablePending.value = checkNotNull(pending.value)
                        round.published.value = true
                        round.launch {
                            delay(BusinessSseKeepaliveInterval)
                            // A stalled connection can take longer than one keepalive interval to
                            // time out. Silence after the first frame must not reset the budget.
                            round.healthyStreams.first { it.size == CoreObservationCount }
                            round.apply { round.healthy = true }
                        }
                    }
                    derived.value = values
                    timeline.value = key
                    historyEpoch.value = round
                    writable.value = round
                    mutableSync.value = AgentCoreSyncState.Ready
                    if (preview != null && !firstProjection.isCompleted) {
                        firstProjection.complete(Initial(
                            checkNotNull(initialStorage), preview, checkNotNull(tokenCount), checkNotNull(latestResponseTpsSample),
                        ))
                    }
                }
            }
        }
        val failure = round.failure.await()
        // Normal scope exit joins all children, including cancellation cleanup, before another round.
        coroutineContext.cancelChildren()
        Exit(failure, round.healthy)
    }

    private suspend fun verifyAdmission(reads: AgentBusiness) {
        try {
            reads.getCacheNonce(agentId)
        } catch (failure: Throwable) {
            if (failure !is AgentNotActive && failure.errorCode() != BusinessErrorCode.AGENT_NOT_ACTIVE) throw failure
            currentCoroutineContext().ensureActive()
            renew(reads)
        }
    }

    private suspend fun renew(reads: AgentBusiness) {
        try {
            reads.keepAgentAlive(agentId)
        } catch (failure: BusinessCallException) {
            if (failure.failure == BusinessCallFailure.Unconfirmed ||
                failure.errorCode() == BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED
            ) throw BusinessCallException(BusinessCallFailure.Transient)
            throw failure
        }
    }

    private suspend fun loadDerived(reads: AgentBusiness, key: Timeline): Derived? = try {
        coroutineScope {
            check(key.tail >= 0) { "Agent timeline is missing its initialization." }
            val settings = async {
                reads.getLastCommitsIn(agentId, key.nonce, 0, key.tail, AgentCommitType.SettingsTypes, 1)
                    .lastOrNull()?.commit as? KodexAgentSettings
            }
            val ask = async {
                (reads.getLastCommitsIn(agentId, key.nonce, 0, key.tail, AgentCommitType.AskUserTypes, 1)
                    .lastOrNull()?.commit as? AskUserSnapshot)
                    ?.entries?.filter { it.answer == null }?.minByOrNull { it.askId }
            }
            Derived(checkNotNull(settings.await()) { "Agent timeline is missing settings." }, ask.await())
        }
    } catch (failure: Exception) {
        // The nonce observer supplies the next key. Do not poll or re-read a rejected key.
        if (failure is CacheNonceMismatch || failure.errorCode() == BusinessErrorCode.CACHE_NONCE_MISMATCH) null else throw failure
    }

    private inner class Round(private val scope: CoroutineScope) {
        private val lock = Mutex()
        val failure = CompletableDeferred<Throwable>()
        val published = MutableStateFlow(false)
        val healthyStreams = MutableStateFlow(setOf<String>())
        var healthy = false

        fun streamHealthy(routeId: String) {
            if (published.value && !failure.isCompleted) healthyStreams.update { it + routeId }
        }

        fun launch(block: suspend () -> Unit) {
            scope.launch {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    fail(error)
                }
            }
        }

        suspend fun fail(error: Throwable) = lock.withLock {
            if (!failure.isCompleted) {
                writable.value = null
                historyEpoch.value = null
                mutableSync.value = error.recoveryState() ?: AgentCoreSyncState.Reconnecting
                failure.complete(error)
            }
        }

        suspend fun apply(block: () -> Unit) = lock.withLock {
            currentCoroutineContext().ensureActive()
            if (!failure.isCompleted) block()
        }

        fun <T : Any> observe(
            first: Boolean, initial: suspend () -> T, publish: (T) -> Unit = {}, stream: () -> Flow<T>,
        ): StateFlow<T?> {
            val sample = MutableStateFlow<T?>(null)
            suspend fun receive(value: T) = apply {
                sample.value = value
                if (published.value || first) publish(value)
            }
            launch {
                if (first) receive(initial())
                stream().collect { receive(it) }
                throw BusinessCallException(BusinessCallFailure.Transient)
            }
            return sample
        }
    }
}

private const val CoreObservationCount = 5

internal class SessionRecoveryBackoff(private val jitter: () -> Double) {
    private var base = BusinessSseInitialBackoff

    // Jitter below the ceiling as well, so a sustained outage never synchronizes busy tabs.
    fun next(): Duration =
        (base.coerceAtMost(BusinessSseMaxBackoff / 1.2) * jitter()).also {
            base = (base * 2).coerceAtMost(BusinessSseMaxBackoff)
        }

    fun reset() { base = BusinessSseInitialBackoff }
}

private val coreSyncLogger = KotlinLogging.logger {}

private fun Throwable.errorCode(): BusinessErrorCode? =
    ((this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error?.code

private fun Throwable.recoveryState(): AgentCoreSyncState? = when {
    errorCode() == BusinessErrorCode.BUSY -> AgentCoreSyncState.Busy
    errorCode() in setOf(BusinessErrorCode.AGENT_NOT_ACTIVE, BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.DEADLINE_EXCEEDED) ||
        this is AgentNotActive || (this is BusinessCallException && failure == BusinessCallFailure.Transient) ->
        AgentCoreSyncState.Reconnecting
    else -> null
}

private fun logTerminal(failure: Throwable) {
    val reported = ((failure as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error
    when {
        failure is InvalidSessionHttpReply -> coreSyncLogger.warn { failure.message }
        reported != null -> coreSyncLogger.warn {
            "Core Agent sync stopped: ${reported.code} (request ${reported.requestId.takeIf {
                it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c == '-' }
            } ?: "redacted"})."
        }
        failure is AgentNotFound -> coreSyncLogger.warn { "Core Agent sync stopped: Agent not found." }
        else -> coreSyncLogger.warn { "Core Agent sync stopped: ${failure::class.simpleName}." }
    }
}
