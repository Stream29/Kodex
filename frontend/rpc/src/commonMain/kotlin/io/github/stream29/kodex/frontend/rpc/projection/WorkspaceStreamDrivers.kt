package io.github.stream29.kodex.frontend.rpc.projection

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailAcpOptionsTransition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailCommandBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeEndResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeStepResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.app.sessioncatalog.contract.advanceWorkspaceHandshake
import io.github.stream29.kodex.app.sessioncatalog.contract.evaluateAgentDetailSettlementBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.isValidWorkspaceCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyWorkspaceStreamEnd
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val driverLogger = KotlinLogging.logger {}

internal val DefaultDetailIdleGraceDuration: Duration = 2.seconds

/** Connection lifecycle phase for personal workspace G168 and target-scoped observation drivers (§6.4). */
internal enum class WorkspaceConnectionPhase {
    Closed,
    Connecting,
    Syncing,
    Live,
    Reconnecting,
}

/** Reducer verdict returned after attempting to atomically apply one incoming G168 [WorkspaceFrame]. */
internal sealed interface FrameApplyVerdict {
    /** Frame was atomically accepted by the workspace reducer. */
    data object Accepted : FrameApplyVerdict

    /** Frame cannot be applied continuously; close the current stream attempt and resync. */
    data class RequiresResync(
        val reason: ProjectionResyncReason? = null,
        val detail: String? = null,
    ) : FrameApplyVerdict
}

/** Authoritative terminal stop classification that must not blindly reconnect (§4.5, §4.6, §6.4). */
internal enum class WorkspaceTerminalStopReason {
    Closed,
    UpgradeRequired,
    Unauthenticated,
    Forbidden,
    TargetUnavailable,
    ProtocolRejected,
}

/** Structured terminal stop record emitted when a stream driver stops permanently. */
internal data class WorkspaceTerminalStop(
    val reason: WorkspaceTerminalStopReason,
    val cause: Throwable? = null,
    val detail: String? = null,
)

/** Bounded exponential backoff parameters shared by G168, A72, A52, and G121 drivers. */
internal data class StreamReconnectBackoffPolicy(
    val initialDelay: Duration = 500.milliseconds,
    val maxDelay: Duration = 15.seconds,
    val busyInitialDelay: Duration = 2.seconds,
    val busyMaxDelay: Duration = 30.seconds,
    val maxExponent: Int = 6,
    val jitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
) {
    init {
        require(initialDelay > Duration.ZERO) { "initialDelay must be positive, got $initialDelay." }
        require(maxDelay >= initialDelay) { "maxDelay ($maxDelay) must be >= initialDelay ($initialDelay)." }
        require(busyInitialDelay > Duration.ZERO) { "busyInitialDelay must be positive, got $busyInitialDelay." }
        require(busyMaxDelay >= busyInitialDelay) {
            "busyMaxDelay ($busyMaxDelay) must be >= busyInitialDelay ($busyInitialDelay)."
        }
        require(maxExponent in 0..20) { "maxExponent must be in 0..20, got $maxExponent." }
    }
}

internal class StreamBackoffTracker(
    private val policy: StreamReconnectBackoffPolicy,
) {
    private var consecutiveFailures: Int = 0
    private var lastBusy: Boolean? = null

    fun reset() {
        consecutiveFailures = 0
        lastBusy = null
    }

    fun nextDelay(busy: Boolean): Duration {
        if (lastBusy != busy) {
            consecutiveFailures = 0
        }
        lastBusy = busy
        val (initial, max) = if (busy) {
            policy.busyInitialDelay to policy.busyMaxDelay
        } else {
            policy.initialDelay to policy.maxDelay
        }
        val shift = consecutiveFailures.coerceAtMost(policy.maxExponent)
        val base = (initial * (1 shl shift)).coerceAtMost(max)
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(policy.maxExponent)
        val rawFactor = policy.jitter()
        val clampedFactor = if (rawFactor.isNaN() || rawFactor.isInfinite()) 1.0 else rawFactor.coerceIn(0.5, 1.5)
        return (base.coerceAtMost(max / 1.2) * clampedFactor).coerceIn(Duration.ZERO, max)
    }
}

internal sealed interface StreamFailureDisposition {
    data class Retryable(
        val busy: Boolean,
        val requiresResync: Boolean = false,
    ) : StreamFailureDisposition

    data class Terminal(
        val reason: WorkspaceTerminalStopReason,
    ) : StreamFailureDisposition
}

internal fun Throwable.projectionBusinessErrorCode(): BusinessErrorCode? {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        val code = (current as? BusinessCallException)?.reportedError?.code
        if (code != null) return code
        current = current.cause
    }
    return null
}

internal fun Throwable.hasProjectionCause(predicate: (Throwable) -> Boolean): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if (predicate(current)) return true
        current = current.cause
    }
    return false
}

internal fun classifyProjectionFailure(
    failure: Throwable,
    stopOnNotFound: Boolean,
): StreamFailureDisposition {
    val code = failure.projectionBusinessErrorCode()
    if (code != null) {
        return when (code) {
            BusinessErrorCode.UPGRADE_REQUIRED ->
                StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.UpgradeRequired)
            BusinessErrorCode.UNAUTHENTICATED ->
                StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.Unauthenticated)
            BusinessErrorCode.FORBIDDEN,
            BusinessErrorCode.FORBIDDEN_SCOPE,
            -> StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.Forbidden)
            BusinessErrorCode.AGENT_NOT_FOUND,
            BusinessErrorCode.SESSION_NOT_FOUND,
            BusinessErrorCode.NOT_FOUND,
            -> if (stopOnNotFound) {
                StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.TargetUnavailable)
            } else {
                StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.ProtocolRejected)
            }
            BusinessErrorCode.BUSY,
            BusinessErrorCode.RATE_LIMITED,
            -> StreamFailureDisposition.Retryable(busy = true)
            BusinessErrorCode.UNAVAILABLE,
            BusinessErrorCode.DEADLINE_EXCEEDED,
            BusinessErrorCode.PROVIDER_UNAVAILABLE,
            -> StreamFailureDisposition.Retryable(busy = false)
            BusinessErrorCode.CURSOR_EXPIRED,
            BusinessErrorCode.STREAM_NOT_RETAINED,
            BusinessErrorCode.STREAM_NOT_CURRENT,
            -> StreamFailureDisposition.Retryable(busy = false, requiresResync = true)
            else -> StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.ProtocolRejected)
        }
    }
    if (failure is BusinessCallException) {
        return when (failure.failure) {
            BusinessCallFailure.Transient -> StreamFailureDisposition.Retryable(busy = false)
            BusinessCallFailure.NotSent ->
                if (failure.hasProjectionCause { it is BusinessTransportUnavailable || it is IOException }) {
                    StreamFailureDisposition.Retryable(busy = false)
                } else {
                    StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.ProtocolRejected)
                }
            BusinessCallFailure.Unconfirmed ->
                if (failure.hasProjectionCause { it is BusinessTransportUnavailable || it is IOException }) {
                    StreamFailureDisposition.Retryable(busy = false)
                } else {
                    StreamFailureDisposition.Retryable(busy = false, requiresResync = true)
                }
            is BusinessCallFailure.Reported ->
                StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.ProtocolRejected)
        }
    }
    if (failure.hasProjectionCause { it is BusinessTransportUnavailable || it is IOException }) {
        return StreamFailureDisposition.Retryable(busy = false)
    }
    return StreamFailureDisposition.Terminal(WorkspaceTerminalStopReason.ProtocolRejected)
}

internal suspend fun waitBackoffInterruptibly(
    delayDuration: Duration,
    shouldStop: () -> Boolean,
    stopSignals: Flow<Unit>,
    wakeSignals: Flow<Unit>,
) {
    if (shouldStop() || delayDuration <= Duration.ZERO) return
    withTimeoutOrNull(delayDuration) {
        merge(
            stopSignals,
            wakeSignals,
            flow {
                if (shouldStop()) emit(Unit) else awaitCancellation()
            },
        ).first()
    }
}

/**
 * Single-stream driver for the personal workspace G168 SSE route
 * (`POST /api/session-catalog/state/changes`, §4.1–§4.3, §6.4).
 *
 * Guarantees:
 * - Drives strictly one active G168 stream at a time (`Closed -> Connecting -> Syncing -> Live -> Reconnecting`).
 * - Constructs a fresh [WorkspaceSubscribeRequest] from [readConfirmedCursor] on every open and
 *   every reconnect; never reuses a previous request body and never advances the cursor ahead of
 *   the reducer's atomic [onFrame] commit.
 * - Validates §4.3 handshake, owner binding, chunk order, and cursor/watermark continuity via
 *   [advanceWorkspaceHandshake] and [verifyWorkspaceStreamEnd] before delivering frames.
 * - Closes the current attempt immediately on [FrameApplyVerdict.RequiresResync] or stream failure
 *   and reconnects with bounded exponential backoff, while propagating [CancellationException]
 *   immediately and stopping permanently on HTTP 426 (`UPGRADE_REQUIRED`) or auth/permission rejections.
 */
internal class WorkspaceG168StreamDriver(
    private val openStream: (WorkspaceSubscribeRequest) -> Flow<WorkspaceFrame>,
    private val readConfirmedCursor: suspend () -> ObservationCursor?,
    private val onFrame: suspend (WorkspaceFrame) -> FrameApplyVerdict,
    private val expectedOwner: () -> ProjectionOwner? = { null },
    private val readConfirmedWatermark: suspend () -> AgentWatermark? = { null },
    private val maxActiveEntries: Int? = null,
    private val backoffPolicy: StreamReconnectBackoffPolicy = StreamReconnectBackoffPolicy(),
    private val shouldStop: () -> Boolean = { false },
    private val stopSignals: Flow<Unit> = emptyFlow(),
    private val onlineWakeups: Flow<Unit> = emptyFlow(),
    private val onAttemptStarting: suspend (attemptNumber: Long, request: WorkspaceSubscribeRequest) -> Unit = { _, _ -> },
    private val onResyncRequested: suspend (reason: ProjectionResyncReason?, detail: String?) -> Unit = { _, _ -> },
    private val onAttemptInterrupted: suspend (cause: Throwable?, willRetry: Boolean, retryDelay: Duration?) -> Unit = { _, _, _ -> },
    private val onTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
) {
    private val lifecycleMutex = Mutex()
    private val _phase = MutableStateFlow(WorkspaceConnectionPhase.Closed)
    val phase: StateFlow<WorkspaceConnectionPhase> = _phase.asStateFlow()

    private val _terminalStop = MutableStateFlow<WorkspaceTerminalStop?>(null)
    val terminalStop: StateFlow<WorkspaceTerminalStop?> = _terminalStop.asStateFlow()

    private val closedFlag = MutableStateFlow(false)
    private val wakeups = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val resyncChannel = Channel<ResyncSignal>(capacity = Channel.CONFLATED)

    private var activeRunJob: Job? = null
    private val running = MutableStateFlow(false)

    private data class ResyncSignal(
        val reason: ProjectionResyncReason?,
        val detail: String?,
    )

    private sealed interface AttemptAbort {
        data object Stop : AttemptAbort
        data class Resync(
            val reason: ProjectionResyncReason?,
            val detail: String?,
        ) : AttemptAbort
    }

    /** Launches the single G168 driver loop on [scope], returning the existing active job if already started. */
    suspend fun start(scope: CoroutineScope): Job = lifecycleMutex.withLock {
        check(!closedFlag.value) { "WorkspaceG168StreamDriver has already been closed." }
        activeRunJob?.takeIf { it.isActive }?.let { return@withLock it }
        val job = scope.launch {
            run()
        }
        activeRunJob = job
        job
    }

    /** Requests immediate abort of the current stream attempt and a fresh resync attempt. */
    fun requestResync(
        reason: ProjectionResyncReason? = null,
        detail: String? = null,
    ) {
        if (closedFlag.value) return
        resyncChannel.trySend(ResyncSignal(reason = reason, detail = detail))
        wakeups.tryEmit(Unit)
    }

    /** Wakes the driver early if it is currently waiting in reconnect backoff. */
    fun wakeReconnect() {
        if (!closedFlag.value) {
            wakeups.tryEmit(Unit)
        }
    }

    /** Permanently stops the driver and cancels any active G168 stream attempt. */
    suspend fun close() {
        val jobToCancel = lifecycleMutex.withLock {
            closedFlag.value = true
            wakeups.tryEmit(Unit)
            activeRunJob
        }
        jobToCancel?.cancel()
        jobToCancel?.join()
        _phase.value = WorkspaceConnectionPhase.Closed
    }

    /** Runs the single G168 connection and recovery loop in the caller's coroutine until closed or terminally stopped. */
    suspend fun run(): WorkspaceTerminalStop {
        check(running.compareAndSet(expect = false, update = true)) {
            "WorkspaceG168StreamDriver allows strictly one concurrent G168 stream loop."
        }
        if (closedFlag.value) {
            running.value = false
            val stop = _terminalStop.value ?: WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed)
            _terminalStop.value = stop
            _phase.value = WorkspaceConnectionPhase.Closed
            return stop
        }
        val backoff = StreamBackoffTracker(backoffPolicy)
        var attemptNumber = 0L
        val combinedStops = merge(
            stopSignals,
            closedFlag.filter { it }.let { closedFlow ->
                flow {
                    closedFlow.first()
                    emit(Unit)
                }
            },
        )
        val combinedWakeups = merge(onlineWakeups, wakeups)

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (closedFlag.value || shouldStop()) {
                    return finishTerminal(WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed))
                }
                drainStaleResyncSignals()

                attemptNumber += 1L
                _phase.value = WorkspaceConnectionPhase.Connecting

                val confirmedCursor = try {
                    readConfirmedCursor()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val outcome = handleLoopException(failure, backoff, combinedStops, combinedWakeups)
                    if (outcome != null) return finishTerminal(outcome)
                    continue
                }

                if (confirmedCursor != null && !isValidWorkspaceCursor(confirmedCursor)) {
                    val detail = "Confirmed cursor failed workspace cursor validation; requesting resync."
                    onResyncRequested(ProjectionResyncReason.ReplayUnavailable, detail)
                    _phase.value = WorkspaceConnectionPhase.Reconnecting
                    val retryDelay = backoff.nextDelay(busy = false)
                    onAttemptInterrupted(null, true, retryDelay)
                    waitBackoffInterruptibly(
                        delayDuration = retryDelay,
                        shouldStop = { closedFlag.value || shouldStop() },
                        stopSignals = combinedStops,
                        wakeSignals = combinedWakeups,
                    )
                    continue
                }

                val confirmedWatermark = if (confirmedCursor != null) {
                    try {
                        readConfirmedWatermark()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        val outcome = handleLoopException(failure, backoff, combinedStops, combinedWakeups)
                        if (outcome != null) return finishTerminal(outcome)
                        continue
                    }
                } else {
                    null
                }

                // Construct a brand-new subscribe request from the reducer's confirmed cursor on every attempt.
                val request = WorkspaceSubscribeRequest(cursor = confirmedCursor)
                onAttemptStarting(attemptNumber, request)

                val attemptAbort = MutableStateFlow<AttemptAbort?>(null)
                var attemptFailure: Throwable? = null
                var handshakeState: WorkspaceFrameHandshakeState? = expectedOwner()?.let { owner ->
                    initialWorkspaceHandshakeState(
                        owner = owner,
                        requestCursor = confirmedCursor,
                        lastConfirmedWatermark = confirmedWatermark,
                        maxActiveEntries = maxActiveEntries,
                    )
                }
                var reachedLiveInAttempt = false
                var appliedPostReadyDelta = false

                coroutineScope {
                    val attemptJob = launch {
                        try {
                            openStream(request).collect { frame ->
                                currentCoroutineContext().ensureActive()
                                val currentHandshake = handshakeState ?: initialWorkspaceHandshakeState(
                                    owner = frame.owner,
                                    requestCursor = confirmedCursor,
                                    lastConfirmedWatermark = confirmedWatermark,
                                    maxActiveEntries = maxActiveEntries,
                                )
                                when (val step = advanceWorkspaceHandshake(currentHandshake, frame)) {
                                    is WorkspaceFrameHandshakeStepResult.Rejected -> {
                                        val detail = "G168 handshake/continuity violation: ${step.violation}."
                                        attemptAbort.compareAndSet(
                                            expect = null,
                                            update = AttemptAbort.Resync(
                                                reason = ProjectionResyncReason.JournalCorruption,
                                                detail = detail,
                                            ),
                                        )
                                        throw CancellationException(detail)
                                    }
                                    is WorkspaceFrameHandshakeStepResult.Accepted -> {
                                        val nextState = step.nextState
                                        if (nextState.phase != WorkspaceFrameHandshakePhase.Streaming ||
                                            frame is WorkspaceFrame.Ready ||
                                            frame is WorkspaceFrame.Resync
                                        ) {
                                            _phase.value = WorkspaceConnectionPhase.Syncing
                                        }
                                        when (val verdict = onFrame(frame)) {
                                            FrameApplyVerdict.Accepted -> {
                                                handshakeState = nextState
                                                if (nextState.phase == WorkspaceFrameHandshakePhase.Streaming) {
                                                    _phase.value = WorkspaceConnectionPhase.Live
                                                    reachedLiveInAttempt = true
                                                    if (frame is WorkspaceFrame.Delta) {
                                                        appliedPostReadyDelta = true
                                                        backoff.reset()
                                                    }
                                                } else {
                                                    _phase.value = WorkspaceConnectionPhase.Syncing
                                                }
                                            }
                                            is FrameApplyVerdict.RequiresResync -> {
                                                attemptAbort.compareAndSet(
                                                    expect = null,
                                                    update = AttemptAbort.Resync(
                                                        reason = verdict.reason,
                                                        detail = verdict.detail,
                                                    ),
                                                )
                                                throw CancellationException(verdict.detail ?: "Reducer requested G168 resync.")
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            attemptFailure = failure
                        }
                    }

                    val controlWatcher = launch {
                        merge(
                            combinedStops.let { stops ->
                                flow {
                                    stops.collect { emit(AttemptAbort.Stop) }
                                }
                            },
                            resyncChannel.receiveAsFlow().let { resyncs ->
                                flow {
                                    resyncs.collect { sig ->
                                        emit(AttemptAbort.Resync(reason = sig.reason, detail = sig.detail))
                                    }
                                }
                            },
                        ).collect { signal ->
                            if (attemptAbort.compareAndSet(expect = null, update = signal)) {
                                attemptJob.cancel()
                            }
                        }
                    }

                    try {
                        attemptJob.join()
                    } finally {
                        controlWatcher.cancel()
                    }
                }

                currentCoroutineContext().ensureActive()
                if (closedFlag.value || shouldStop()) {
                    return finishTerminal(WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed))
                }

                val abort = attemptAbort.value
                if (abort != null) {
                    when (abort) {
                        AttemptAbort.Stop -> return finishTerminal(
                            WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed),
                        )
                        is AttemptAbort.Resync -> {
                            onResyncRequested(abort.reason, abort.detail)
                            _phase.value = WorkspaceConnectionPhase.Reconnecting
                            val retryDelay = backoff.nextDelay(busy = false)
                            onAttemptInterrupted(null, true, retryDelay)
                            waitBackoffInterruptibly(
                                delayDuration = retryDelay,
                                shouldStop = { closedFlag.value || shouldStop() },
                                stopSignals = combinedStops,
                                wakeSignals = combinedWakeups,
                            )
                            continue
                        }
                    }
                }

                val failure = attemptFailure
                if (failure != null) {
                    val terminal = handleLoopException(failure, backoff, combinedStops, combinedWakeups)
                    if (terminal != null) return finishTerminal(terminal)
                    continue
                }

                // Stream ended cleanly (EOF). Verify §4.3 handshake completion and continue recovery (§6.4).
                val finalHandshake = handshakeState
                val endViolation = when {
                    finalHandshake == null -> "G168 stream closed with zero business frames (EOF)."
                    else -> when (val endCheck = verifyWorkspaceStreamEnd(finalHandshake)) {
                        WorkspaceFrameHandshakeEndResult.Valid -> null
                        is WorkspaceFrameHandshakeEndResult.Rejected ->
                            "G168 stream closed before completing handshake: ${endCheck.violation}."
                    }
                }
                if (endViolation != null) {
                    onResyncRequested(ProjectionResyncReason.ReplayUnavailable, endViolation)
                } else if (reachedLiveInAttempt && appliedPostReadyDelta) {
                    backoff.reset()
                }
                _phase.value = WorkspaceConnectionPhase.Reconnecting
                val eofFailure = BusinessCallException(
                    failure = BusinessCallFailure.Transient,
                    routeId = "G168",
                    detail = endViolation ?: "G168 stream ended (EOF); reconnecting from confirmed cursor.",
                )
                val retryDelay = backoff.nextDelay(busy = false)
                onAttemptInterrupted(eofFailure, true, retryDelay)
                waitBackoffInterruptibly(
                    delayDuration = retryDelay,
                    shouldStop = { closedFlag.value || shouldStop() },
                    stopSignals = combinedStops,
                    wakeSignals = combinedWakeups,
                )
            }
        } finally {
            running.value = false
            _phase.value = WorkspaceConnectionPhase.Closed
        }
    }

    private fun drainStaleResyncSignals() {
        while (resyncChannel.tryReceive().isSuccess) {
            // Discard signals already subsumed by starting a brand-new attempt.
        }
    }

    private suspend fun handleLoopException(
        failure: Throwable,
        backoff: StreamBackoffTracker,
        combinedStops: Flow<Unit>,
        combinedWakeups: Flow<Unit>,
    ): WorkspaceTerminalStop? {
        if (failure is CancellationException) throw failure
        currentCoroutineContext().ensureActive()
        if (closedFlag.value || shouldStop()) {
            return WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed, cause = failure)
        }
        return when (val disposition = classifyProjectionFailure(failure, stopOnNotFound = false)) {
            is StreamFailureDisposition.Terminal -> {
                onAttemptInterrupted(failure, false, null)
                WorkspaceTerminalStop(
                    reason = disposition.reason,
                    cause = failure,
                    detail = failure.message,
                )
            }
            is StreamFailureDisposition.Retryable -> {
                if (disposition.requiresResync) {
                    onResyncRequested(ProjectionResyncReason.ReplayUnavailable, failure.message)
                }
                _phase.value = WorkspaceConnectionPhase.Reconnecting
                val retryDelay = backoff.nextDelay(busy = disposition.busy)
                driverLogger.debug(failure) { "G168 stream interrupted; reconnecting after $retryDelay." }
                onAttemptInterrupted(failure, true, retryDelay)
                waitBackoffInterruptibly(
                    delayDuration = retryDelay,
                    shouldStop = { closedFlag.value || shouldStop() },
                    stopSignals = combinedStops,
                    wakeSignals = combinedWakeups,
                )
                null
            }
        }
    }

    private suspend fun finishTerminal(stop: WorkspaceTerminalStop): WorkspaceTerminalStop {
        _terminalStop.value = stop
        _phase.value = WorkspaceConnectionPhase.Closed
        onTerminalStop(stop)
        return stop
    }
}

private fun initialWorkspaceHandshakeState(
    owner: ProjectionOwner,
    requestCursor: ObservationCursor?,
    lastConfirmedWatermark: AgentWatermark?,
    maxActiveEntries: Int?,
): WorkspaceFrameHandshakeState = if (requestCursor == null) {
    WorkspaceFrameHandshakeState.forFreshSubscribe(
        owner = owner,
        maxActiveEntries = maxActiveEntries,
    )
} else {
    WorkspaceFrameHandshakeState.forResumeSubscribe(
        owner = owner,
        requestCursor = requestCursor,
        lastConfirmedWatermark = lastConfirmedWatermark,
        maxActiveEntries = maxActiveEntries,
    )
}

/**
 * Target-scoped driver for non-personal A72 observation (`GET /api/agents/{agentId}/state/changes`, §4.5).
 *
 * Guarantees:
 * - Strictly isolates non-personal target observation from personal `ActiveSet`, personal `H_agent`,
 *   and personal G168 cursors (carries zero references to personal workspace state).
 * - Filters every inbound [AgentStateFrame] and EOF through [AgentStateStreamState] and
 *   [reduceAgentStateWireInput], enforcing opening target-matched [AgentStateFrame.Snapshot],
 *   pinned [AgentStateTargetBinding] identity checks, §1.5 version merges, and post-delete frame
 *   rejection (`FrameAfterTargetDeleted`).
 * - Delivers strictly legal non-rejected [AgentStateStreamStep] results to [onStep]; rejected wire
 *   inputs go exclusively to [onRejection] and abort the attempt immediately.
 * - Terminates without blind retries on authoritative target deletion, HTTP 426, 401, 403, or 404.
 */
internal class NonPersonalAgentStateDriver(
    val binding: AgentStateTargetBinding,
    private val openStream: (AgentId) -> Flow<AgentStateFrame>,
    private val onStep: suspend (AgentStateStreamStep) -> Unit,
    private val backoffPolicy: StreamReconnectBackoffPolicy = StreamReconnectBackoffPolicy(),
    private val shouldStop: () -> Boolean = { false },
    private val stopSignals: Flow<Unit> = emptyFlow(),
    private val onlineWakeups: Flow<Unit> = emptyFlow(),
    private val onRejection: suspend (AgentStateFrameRejection) -> Unit = {},
    private val onInterrupted: suspend (cause: Throwable?, willRetry: Boolean, retryDelay: Duration?) -> Unit = { _, _, _ -> },
    private val onTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
) {
    constructor(
        agentId: AgentId,
        openStream: (AgentId) -> Flow<AgentStateFrame>,
        onStep: suspend (AgentStateStreamStep) -> Unit,
        backoffPolicy: StreamReconnectBackoffPolicy = StreamReconnectBackoffPolicy(),
        shouldStop: () -> Boolean = { false },
        stopSignals: Flow<Unit> = emptyFlow(),
        onlineWakeups: Flow<Unit> = emptyFlow(),
        onRejection: suspend (AgentStateFrameRejection) -> Unit = {},
        onInterrupted: suspend (cause: Throwable?, willRetry: Boolean, retryDelay: Duration?) -> Unit = { _, _, _ -> },
        onTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
    ) : this(
        binding = AgentStateTargetBinding(targetAgentId = agentId),
        openStream = openStream,
        onStep = onStep,
        backoffPolicy = backoffPolicy,
        shouldStop = shouldStop,
        stopSignals = stopSignals,
        onlineWakeups = onlineWakeups,
        onRejection = onRejection,
        onInterrupted = onInterrupted,
        onTerminalStop = onTerminalStop,
    )

    val targetAgentId: AgentId
        get() = binding.targetAgentId

    private val lifecycleMutex = Mutex()
    private val _phase = MutableStateFlow(WorkspaceConnectionPhase.Closed)
    val phase: StateFlow<WorkspaceConnectionPhase> = _phase.asStateFlow()

    private val _streamState = MutableStateFlow<AgentStateStreamState?>(null)
    val streamState: StateFlow<AgentStateStreamState?> = _streamState.asStateFlow()

    private val _terminalStop = MutableStateFlow<WorkspaceTerminalStop?>(null)
    val terminalStop: StateFlow<WorkspaceTerminalStop?> = _terminalStop.asStateFlow()

    private val closedFlag = MutableStateFlow(false)
    private val wakeups = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private var activeRunJob: Job? = null
    private val running = MutableStateFlow(false)

    private sealed interface AttemptStop {
        data object ExternalStop : AttemptStop
        data class Rejected(val reason: AgentStateFrameRejection) : AttemptStop
    }

    /** Launches the single target-scoped A72 driver loop on [scope]. */
    suspend fun start(scope: CoroutineScope): Job = lifecycleMutex.withLock {
        check(!closedFlag.value) { "NonPersonalAgentStateDriver($targetAgentId) has already been closed." }
        activeRunJob?.takeIf { it.isActive }?.let { return@withLock it }
        val job = scope.launch {
            run()
        }
        activeRunJob = job
        job
    }

    /** Wakes the driver early if it is waiting in reconnect backoff. */
    fun wakeReconnect() {
        if (!closedFlag.value) {
            wakeups.tryEmit(Unit)
        }
    }

    /** Permanently closes the A72 observation driver and cancels any active subscription attempt. */
    suspend fun close() {
        val jobToCancel = lifecycleMutex.withLock {
            closedFlag.value = true
            wakeups.tryEmit(Unit)
            activeRunJob
        }
        jobToCancel?.cancel()
        jobToCancel?.join()
        _phase.value = WorkspaceConnectionPhase.Closed
    }

    /** Runs the A72 observation loop until target deletion, terminal rejection, close, or cancellation. */
    suspend fun run(): WorkspaceTerminalStop {
        check(running.compareAndSet(expect = false, update = true)) {
            "NonPersonalAgentStateDriver($targetAgentId) is already running."
        }
        if (closedFlag.value) {
            running.value = false
            val stop = _terminalStop.value ?: WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed)
            _terminalStop.value = stop
            _phase.value = WorkspaceConnectionPhase.Closed
            return stop
        }

        val backoff = StreamBackoffTracker(backoffPolicy)
        var pinnedBinding = binding
        var lastKnownProjection: AgentProjection? = null

        val combinedStops = merge(
            stopSignals,
            closedFlag.filter { it }.let { closedFlow ->
                flow {
                    closedFlow.first()
                    emit(Unit)
                }
            },
        )
        val combinedWakeups = merge(onlineWakeups, wakeups)

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (closedFlag.value || shouldStop()) {
                    return finishTerminal(WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed))
                }

                _phase.value = WorkspaceConnectionPhase.Connecting
                var currentState: AgentStateStreamState = AgentStateStreamState.AwaitingSnapshot(
                    binding = pinnedBinding,
                    priorProjection = lastKnownProjection,
                )
                _streamState.value = currentState

                val attemptStop = MutableStateFlow<AttemptStop?>(null)
                var attemptFailure: Throwable? = null
                var targetDeleted = false

                coroutineScope {
                    val attemptJob = launch {
                        try {
                            openStream(targetAgentId).collect { frame ->
                                currentCoroutineContext().ensureActive()
                                val step = reduceAgentStateWireInput(
                                    state = currentState,
                                    input = AgentStateWireInput.Frame(frame),
                                )
                                when (step) {
                                    is AgentStateStreamStep.ReadyEstablished -> {
                                        currentState = step.state
                                        pinnedBinding = AgentStateTargetBinding(
                                            targetAgentId = step.state.target.agentId,
                                            expectedIdentity = step.state.target,
                                        )
                                        lastKnownProjection = step.state.projection
                                        _streamState.value = currentState
                                        _phase.value = WorkspaceConnectionPhase.Syncing
                                        onStep(step)
                                        _phase.value = WorkspaceConnectionPhase.Live
                                        backoff.reset()
                                    }
                                    is AgentStateStreamStep.Updated -> {
                                        currentState = step.state
                                        lastKnownProjection = step.state.projection
                                        _streamState.value = currentState
                                        onStep(step)
                                    }
                                    is AgentStateStreamStep.ChildrenInvalidated -> {
                                        currentState = step.state
                                        _streamState.value = currentState
                                        onStep(step)
                                    }
                                    is AgentStateStreamStep.Deleted -> {
                                        currentState = step.state
                                        targetDeleted = true
                                        _streamState.value = currentState
                                        onStep(step)
                                    }
                                    is AgentStateStreamStep.KeepaliveIgnored -> {
                                        currentState = step.state
                                    }
                                    is AgentStateStreamStep.Closed -> {
                                        currentState = step.state
                                        _streamState.value = currentState
                                        onStep(step)
                                    }
                                    is AgentStateStreamStep.Rejected -> {
                                        attemptStop.compareAndSet(
                                            expect = null,
                                            update = AttemptStop.Rejected(step.reason),
                                        )
                                        throw CancellationException("A72 frame rejected: ${step.reason}")
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            attemptFailure = failure
                        }
                    }

                    val stopWatcher = launch {
                        combinedStops.first()
                        if (attemptStop.compareAndSet(expect = null, update = AttemptStop.ExternalStop)) {
                            attemptJob.cancel()
                        }
                    }

                    try {
                        attemptJob.join()
                    } finally {
                        stopWatcher.cancel()
                    }
                }

                currentCoroutineContext().ensureActive()
                if (closedFlag.value || shouldStop()) {
                    return finishTerminal(WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed))
                }

                when (val stop = attemptStop.value) {
                    AttemptStop.ExternalStop -> return finishTerminal(
                        WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed),
                    )
                    is AttemptStop.Rejected -> {
                        onRejection(stop.reason)
                        if (targetDeleted || stop.reason is AgentStateFrameRejection.FrameAfterTargetDeleted) {
                            return finishTerminal(
                                WorkspaceTerminalStop(
                                    reason = WorkspaceTerminalStopReason.TargetUnavailable,
                                    detail = "A72 target $targetAgentId deleted; rejected illegal post-delete frame.",
                                ),
                            )
                        }
                        if (stop.reason is AgentStateFrameRejection.TargetAgentIdMismatch ||
                            stop.reason is AgentStateFrameRejection.TargetIdentityMismatch
                        ) {
                            return finishTerminal(
                                WorkspaceTerminalStop(
                                    reason = WorkspaceTerminalStopReason.ProtocolRejected,
                                    detail = "A72 target identity verification failed: ${stop.reason}.",
                                ),
                            )
                        }
                        if (stop.reason is AgentStateFrameRejection.ProjectionRejected) {
                            // Clear prior projection so the next snapshot can rebuild cleanly while keeping identity pinned.
                            lastKnownProjection = null
                        }
                        _phase.value = WorkspaceConnectionPhase.Reconnecting
                        val retryDelay = backoff.nextDelay(busy = false)
                        onInterrupted(null, true, retryDelay)
                        waitBackoffInterruptibly(
                            delayDuration = retryDelay,
                            shouldStop = { closedFlag.value || shouldStop() },
                            stopSignals = combinedStops,
                            wakeSignals = combinedWakeups,
                        )
                        continue
                    }
                    null -> Unit
                }

                val failure = attemptFailure
                if (failure != null) {
                    if (targetDeleted) {
                        return finishTerminal(
                            WorkspaceTerminalStop(
                                reason = WorkspaceTerminalStopReason.TargetUnavailable,
                                cause = failure,
                                detail = "A72 target $targetAgentId was already deleted.",
                            ),
                        )
                    }
                    when (val disposition = classifyProjectionFailure(failure, stopOnNotFound = true)) {
                        is StreamFailureDisposition.Terminal -> {
                            onInterrupted(failure, false, null)
                            return finishTerminal(
                                WorkspaceTerminalStop(
                                    reason = disposition.reason,
                                    cause = failure,
                                    detail = failure.message,
                                ),
                            )
                        }
                        is StreamFailureDisposition.Retryable -> {
                            _phase.value = WorkspaceConnectionPhase.Reconnecting
                            val retryDelay = backoff.nextDelay(busy = disposition.busy)
                            onInterrupted(failure, true, retryDelay)
                            waitBackoffInterruptibly(
                                delayDuration = retryDelay,
                                shouldStop = { closedFlag.value || shouldStop() },
                                stopSignals = combinedStops,
                                wakeSignals = combinedWakeups,
                            )
                            continue
                        }
                    }
                }

                // Clean EOF: reduce EndOfStream through AgentStateStreamState.
                when (val endStep = reduceAgentStateWireInput(currentState, AgentStateWireInput.EndOfStream)) {
                    is AgentStateStreamStep.Closed -> {
                        onStep(endStep)
                        if (endStep.afterTargetDeleted) {
                            return finishTerminal(
                                WorkspaceTerminalStop(
                                    reason = WorkspaceTerminalStopReason.TargetUnavailable,
                                    detail = "A72 target $targetAgentId deleted and stream closed.",
                                ),
                            )
                        }
                    }
                    is AgentStateStreamStep.Rejected -> {
                        onRejection(endStep.reason)
                    }
                    else -> Unit
                }

                _phase.value = WorkspaceConnectionPhase.Reconnecting
                val eofFailure = BusinessCallException(
                    failure = BusinessCallFailure.Transient,
                    routeId = "A72",
                    detail = "A72 stream for $targetAgentId ended (EOF); reconnecting.",
                )
                val retryDelay = backoff.nextDelay(busy = false)
                onInterrupted(eofFailure, true, retryDelay)
                waitBackoffInterruptibly(
                    delayDuration = retryDelay,
                    shouldStop = { closedFlag.value || shouldStop() },
                    stopSignals = combinedStops,
                    wakeSignals = combinedWakeups,
                )
            }
        } finally {
            running.value = false
            _phase.value = WorkspaceConnectionPhase.Closed
        }
    }

    private suspend fun finishTerminal(stop: WorkspaceTerminalStop): WorkspaceTerminalStop {
        _terminalStop.value = stop
        _phase.value = WorkspaceConnectionPhase.Closed
        onTerminalStop(stop)
        return stop
    }
}

/** Reason why a tracked A52 command barrier resolved to Unknown (never command success, §4.4 step 6). */
internal enum class PersonalDetailUnknownReason {
    IdleGraceExpired,
    ObservationRoundLost,
    StreamRejected,
    TrackerClosed,
}

/** Terminal Unknown resolution emitted by [PersonalDetailBarrierTracker] for a tracked command barrier. */
internal data class PersonalDetailBarrierUnknown(
    val agentId: AgentId,
    val barrier: AgentDetailCommandBarrier,
    val decision: AgentDetailBarrierDecision,
    val reason: PersonalDetailUnknownReason,
)

/**
 * Pure personal ACP options tracking projection derived strictly from three-state
 * [AcpOptionsRevision] transitions (§1.6, §4.4).
 *
 * - [isFresh] is `true` ONLY while the active A52 observation round holds [AcpOptionsRevision.Available].
 * - [confirmedUnbound] becomes `true` ONLY on confirmed [AcpOptionsRevision.Unbound]; disconnecting,
 *   reconnecting, wire rejection, or receiving [AcpOptionsRevision.Unavailable] NEVER sets
 *   [confirmedUnbound] and NEVER clears prior UI options.
 */
internal data class PersonalAcpOptionsState(
    val latestRevision: AcpOptionsRevision? = null,
    val lastAvailableRevision: AcpOptionsRevision.Available? = null,
    val isFresh: Boolean = false,
    val confirmedUnbound: Boolean = false,
)

/** Result of feeding one [AgentDetailWireInput] into [PersonalDetailBarrierTracker]. */
internal sealed interface PersonalDetailInputOutcome {
    /** Input belonged to an older or inactive observation round and was ignored. */
    data object StaleRoundIgnored : PersonalDetailInputOutcome

    /** Input was legally reduced in the active round. */
    data class Applied(
        val step: AgentDetailStreamStep,
        val barrierDecisions: Map<String, AgentDetailBarrierDecision>,
    ) : PersonalDetailInputOutcome

    /** Active round closed cleanly; round is now lost and all pending barriers settled Unknown. */
    data class RoundClosed(
        val step: AgentDetailStreamStep.Closed,
    ) : PersonalDetailInputOutcome

    /** Wire violation rejected; active round was revoked fail-closed without clearing ACP options. */
    data class Rejected(
        val reason: AgentDetailFrameRejection,
    ) : PersonalDetailInputOutcome
}

/**
 * Tracks one personal Agent's active A52 (`AgentDetailFrame`) observation round
 * (`observationRoundToken`), post-admission [AgentDetailCommandBarrier]s, 2-second idle-grace
 * timers, and independent three-state personal ACP options transitions (§4.4).
 *
 * Guarantees:
 * - Holds observation demand (`shouldObserve`) for the union of foreground visibility and any
 *   unsettled command barrier (switching tabs never drops pending command settlement obligations).
 * - Never carries cached [AgentDetailFrame] across observation rounds: opening a new round always
 *   starts at [AgentDetailStreamState.AwaitingFirstFrame].
 * - Delegates barrier checks exclusively to [evaluateAgentDetailSettlementBarrier]. Only
 *   [AgentDetailBarrierDecision.EligibleForIdleGrace] starts or continues the 2s idle grace timer;
 *   every other decision or loss/rotation of the observation round immediately cancels the timer.
 * - Idle grace expiry always resolves the command to [PersonalDetailBarrierUnknown] (`Unknown`),
 *   never to command success (§4.4 step 6).
 * - Never treats stale cache, disconnect, or [AcpOptionsRevision.Unavailable] as
 *   [AcpOptionsRevision.Unbound]; only confirmed [AcpOptionsRevision.Unbound] clears ACP options.
 */
internal class PersonalDetailBarrierTracker(
    val agentId: AgentId,
    private val timerScope: CoroutineScope,
    private val idleGraceDuration: Duration = DefaultDetailIdleGraceDuration,
    private val confirmBeforeGraceExpiry: (suspend (AgentId, Long) -> AgentDetailFrame?)? = null,
    private val onBarrierDecision: suspend (AgentDetailCommandBarrier, AgentDetailBarrierDecision) -> Unit = { _, _ -> },
    private val onBarrierUnknown: suspend (PersonalDetailBarrierUnknown) -> Unit = {},
    private val onAcpOptionsTransition: suspend (AgentDetailAcpOptionsTransition) -> Unit = {},
    private val onRoundRejected: suspend (AgentDetailFrameRejection) -> Unit = {},
) {
    init {
        require(idleGraceDuration > Duration.ZERO) {
            "idleGraceDuration must be positive, got $idleGraceDuration."
        }
    }

    private data class TrackedBarrierEntry(
        val barrier: AgentDetailCommandBarrier,
        var lastDecision: AgentDetailBarrierDecision,
        var graceJob: Job? = null,
        var graceToken: Long = 0L,
    )

    private val mutex = Mutex()
    private var nextRoundToken: Long = 0L
    private var nextGraceToken: Long = 0L
    private var foreground: Boolean = false
    private val closedFlag = MutableStateFlow(false)
    private var currentState: AgentDetailStreamState? = null
    private val barriers = LinkedHashMap<String, TrackedBarrierEntry>()

    private val _shouldObserve = MutableStateFlow(false)
    val shouldObserve: StateFlow<Boolean> = _shouldObserve.asStateFlow()

    private val _activeRoundToken = MutableStateFlow<Long?>(null)
    val activeRoundToken: StateFlow<Long?> = _activeRoundToken.asStateFlow()

    private val _streamState = MutableStateFlow<AgentDetailStreamState?>(null)
    val streamState: StateFlow<AgentDetailStreamState?> = _streamState.asStateFlow()

    private val _acpOptionsState = MutableStateFlow(PersonalAcpOptionsState())
    val acpOptionsState: StateFlow<PersonalAcpOptionsState> = _acpOptionsState.asStateFlow()

    /** Updates whether this personal Agent is currently the foreground tab (§4.1, §4.4). */
    suspend fun setForeground(isForeground: Boolean) {
        mutex.withLock {
            if (closedFlag.value) return@withLock
            foreground = isForeground
            publishDemandLocked()
        }
    }

    /** Returns the currently active `observationRoundToken`, or `null` when no round is open. */
    suspend fun currentObservationRoundToken(): Long? = mutex.withLock {
        currentState?.observationRoundToken
    }

    /** Returns the number of currently unsettled command barriers held by this tracker. */
    suspend fun pendingBarrierCount(): Int = mutex.withLock {
        barriers.size
    }

    /** Returns whether an idle grace timer is currently active for [commandId]. */
    suspend fun isIdleGraceRunning(commandId: String): Boolean = mutex.withLock {
        barriers[commandId]?.graceJob?.isActive == true
    }

    /**
     * Starts a fresh A52 observation round with a strictly monotonic [observationRoundToken] and
     * [AgentDetailStreamState.AwaitingFirstFrame] (zero cached frame reuse).
     *
     * Any barriers bound to earlier rounds immediately lose their round, cancel their idle grace
     * timers, and resolve as [PersonalDetailUnknownReason.ObservationRoundLost].
     */
    suspend fun beginObservationRound(): Long {
        val decisionsToNotify = ArrayList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>()
        val unknownsToNotify = ArrayList<PersonalDetailBarrierUnknown>()
        val roundToken = mutex.withLock {
            check(!closedFlag.value) { "PersonalDetailBarrierTracker($agentId) has been closed." }
            nextRoundToken += 1L
            val token = nextRoundToken
            val openingState = AgentDetailStreamState.AwaitingFirstFrame(observationRoundToken = token)
            currentState = openingState
            _activeRoundToken.value = token
            _streamState.value = openingState
            // Mark ACP options non-fresh on round rotation without clearing prior UI options.
            _acpOptionsState.value = _acpOptionsState.value.copy(isFresh = false)
            reevaluateAllBarriersLocked(
                reasonForLost = PersonalDetailUnknownReason.ObservationRoundLost,
                decisionsOut = decisionsToNotify,
                unknownsOut = unknownsToNotify,
            )
            publishDemandLocked()
            token
        }
        dispatchNotifications(decisionsToNotify, unknownsToNotify, acpTransition = null, rejection = null)
        return roundToken
    }

    /**
     * Marks the active A52 observation round as lost (e.g. transport drop or stream close).
     * Cancels all idle grace timers immediately and resolves tracked barriers as `Unknown`.
     * Never clears ACP options (marks `isFresh = false` only).
     */
    suspend fun onObservationRoundLost(expectedRoundToken: Long? = null) {
        val decisionsToNotify = ArrayList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>()
        val unknownsToNotify = ArrayList<PersonalDetailBarrierUnknown>()
        mutex.withLock {
            val active = currentState
            if (expectedRoundToken != null && active?.observationRoundToken != expectedRoundToken) {
                return@withLock
            }
            revokeActiveRoundLocked(
                reason = PersonalDetailUnknownReason.ObservationRoundLost,
                decisionsOut = decisionsToNotify,
                unknownsOut = unknownsToNotify,
            )
        }
        dispatchNotifications(decisionsToNotify, unknownsToNotify, acpTransition = null, rejection = null)
    }

    /**
     * Registers a post-admission [AgentDetailCommandBarrier] and evaluates it immediately against
     * the active observation round.
     *
     * If the barrier's `observationRoundToken` is already lost, it resolves immediately as `Unknown`
     * without starting a timer. Only [AgentDetailBarrierDecision.EligibleForIdleGrace] starts the
     * 2s idle grace timer.
     */
    suspend fun registerCommandBarrier(
        barrier: AgentDetailCommandBarrier,
    ): AgentDetailBarrierDecision {
        val decisionsToNotify = ArrayList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>()
        val unknownsToNotify = ArrayList<PersonalDetailBarrierUnknown>()
        val decision = mutex.withLock {
            check(!closedFlag.value) { "PersonalDetailBarrierTracker($agentId) has been closed." }
            barriers.remove(barrier.commandId)?.let { replaced ->
                cancelGraceLocked(replaced)
            }
            val evaluated = evaluateAgentDetailSettlementBarrier(currentState, barrier)
            decisionsToNotify.add(barrier to evaluated)
            when (evaluated) {
                is AgentDetailBarrierDecision.ObservationRoundLost -> {
                    unknownsToNotify.add(
                        PersonalDetailBarrierUnknown(
                            agentId = agentId,
                            barrier = barrier,
                            decision = evaluated,
                            reason = PersonalDetailUnknownReason.ObservationRoundLost,
                        ),
                    )
                }
                is AgentDetailBarrierDecision.EligibleForIdleGrace -> {
                    val entry = TrackedBarrierEntry(barrier = barrier, lastDecision = evaluated)
                    barriers[barrier.commandId] = entry
                    startGraceTimerIfAbsentLocked(entry)
                }
                is AgentDetailBarrierDecision.AwaitingFirstFrame,
                is AgentDetailBarrierDecision.BeforeAdmissionBarrier,
                AgentDetailBarrierDecision.CommandStillQueued,
                is AgentDetailBarrierDecision.InternallyBusy,
                -> {
                    barriers[barrier.commandId] = TrackedBarrierEntry(
                        barrier = barrier,
                        lastDecision = evaluated,
                    )
                }
            }
            publishDemandLocked()
            evaluated
        }
        dispatchNotifications(decisionsToNotify, unknownsToNotify, acpTransition = null, rejection = null)
        return decision
    }

    /** Convenience overload binding a command to the currently active observation round token. */
    suspend fun registerCommandBarrier(
        commandId: String,
        admittedControlsVersion: Long,
        observationRoundToken: Long,
    ): AgentDetailBarrierDecision = registerCommandBarrier(
        AgentDetailCommandBarrier(
            commandId = commandId,
            admittedControlsVersion = admittedControlsVersion,
            observationRoundToken = observationRoundToken,
        ),
    )

    /**
     * Marks [commandId] settled by an authoritative external business outcome (e.g., projection
     * advance, A54 error frame, or A71 compactResult), cancelling any active idle grace timer.
     */
    suspend fun resolveCommandSettled(commandId: String): Boolean = mutex.withLock {
        val removed = barriers.remove(commandId) ?: return@withLock false
        cancelGraceLocked(removed)
        publishDemandLocked()
        true
    }

    /**
     * Reduces one wire event for [roundToken] through [reduceAgentDetailWireInput] and updates
     * ACP options state and every tracked command barrier atomically.
     */
    suspend fun onWireInput(
        roundToken: Long,
        input: AgentDetailWireInput,
    ): PersonalDetailInputOutcome {
        val decisionsToNotify = ArrayList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>()
        val unknownsToNotify = ArrayList<PersonalDetailBarrierUnknown>()
        var acpTransitionToNotify: AgentDetailAcpOptionsTransition? = null
        var rejectionToNotify: AgentDetailFrameRejection? = null

        val outcome = mutex.withLock {
            val active = currentState
            if (closedFlag.value || active == null || active.observationRoundToken != roundToken) {
                return@withLock PersonalDetailInputOutcome.StaleRoundIgnored
            }
            when (val step = reduceAgentDetailWireInput(active, input)) {
                is AgentDetailStreamStep.ReadyEstablished -> {
                    currentState = step.state
                    _streamState.value = step.state
                    applyAcpTransitionLocked(step.acpTransition)
                    acpTransitionToNotify = step.acpTransition
                    val evaluated = reevaluateAllBarriersLocked(
                        reasonForLost = PersonalDetailUnknownReason.ObservationRoundLost,
                        decisionsOut = decisionsToNotify,
                        unknownsOut = unknownsToNotify,
                    )
                    publishDemandLocked()
                    PersonalDetailInputOutcome.Applied(step = step, barrierDecisions = evaluated)
                }
                is AgentDetailStreamStep.Updated -> {
                    currentState = step.state
                    _streamState.value = step.state
                    applyAcpTransitionLocked(step.acpTransition)
                    acpTransitionToNotify = step.acpTransition
                    val evaluated = reevaluateAllBarriersLocked(
                        reasonForLost = PersonalDetailUnknownReason.ObservationRoundLost,
                        decisionsOut = decisionsToNotify,
                        unknownsOut = unknownsToNotify,
                    )
                    publishDemandLocked()
                    PersonalDetailInputOutcome.Applied(step = step, barrierDecisions = evaluated)
                }
                is AgentDetailStreamStep.KeepaliveIgnored -> {
                    currentState = step.state
                    _streamState.value = step.state
                    PersonalDetailInputOutcome.Applied(
                        step = step,
                        barrierDecisions = barriers.mapValues { (_, entry) -> entry.lastDecision },
                    )
                }
                is AgentDetailStreamStep.Closed -> {
                    revokeActiveRoundLocked(
                        reason = PersonalDetailUnknownReason.ObservationRoundLost,
                        decisionsOut = decisionsToNotify,
                        unknownsOut = unknownsToNotify,
                    )
                    PersonalDetailInputOutcome.RoundClosed(step = step)
                }
                is AgentDetailStreamStep.Rejected -> {
                    rejectionToNotify = step.reason
                    revokeActiveRoundLocked(
                        reason = PersonalDetailUnknownReason.StreamRejected,
                        decisionsOut = decisionsToNotify,
                        unknownsOut = unknownsToNotify,
                    )
                    PersonalDetailInputOutcome.Rejected(reason = step.reason)
                }
            }
        }

        dispatchNotifications(
            decisions = decisionsToNotify,
            unknowns = unknownsToNotify,
            acpTransition = acpTransitionToNotify,
            rejection = rejectionToNotify,
        )
        return outcome
    }

    /**
     * Optional stream-collection driver that binds an A52 [Flow] of [AgentDetailFrame] to this
     * tracker's observation rounds with bounded reconnect backoff while [shouldObserve] is true.
     * Terminates without reconnecting on HTTP 426, 401, 403, or 404.
     */
    suspend fun collectDetailStream(
        openStream: (AgentId) -> Flow<AgentDetailFrame>,
        backoffPolicy: StreamReconnectBackoffPolicy = StreamReconnectBackoffPolicy(),
        shouldStop: () -> Boolean = { false },
        stopSignals: Flow<Unit> = emptyFlow(),
        onlineWakeups: Flow<Unit> = emptyFlow(),
        onTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
    ): WorkspaceTerminalStop {
        val backoff = StreamBackoffTracker(backoffPolicy)
        val combinedStops = merge(
            stopSignals,
            closedFlag.filter { it }.let { closedFlow ->
                flow {
                    closedFlow.first()
                    emit(Unit)
                }
            },
        )
        while (true) {
            currentCoroutineContext().ensureActive()
            if (closedFlag.value || shouldStop()) {
                val stop = WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed)
                onTerminalStop(stop)
                return stop
            }
            if (!shouldObserve.value) {
                val stopped = merge(
                    shouldObserve.filter { it }.let { ready ->
                        flow {
                            ready.first()
                            emit(false)
                        }
                    },
                    combinedStops.let { stops ->
                        flow {
                            stops.first()
                            emit(true)
                        }
                    },
                ).first()
                if (stopped || closedFlag.value || shouldStop()) {
                    val stop = WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed)
                    onTerminalStop(stop)
                    return stop
                }
                continue
            }

            val roundToken = beginObservationRound()
            var attemptFailure: Throwable? = null
            var rejectedOrClosed = false
            var demandDropped = false
            var roundHandled = false

            try {
                coroutineScope {
                    val attemptJob = launch {
                        try {
                            openStream(agentId).collect { frame ->
                                currentCoroutineContext().ensureActive()
                                when (onWireInput(roundToken, AgentDetailWireInput.Frame(frame))) {
                                    is PersonalDetailInputOutcome.Applied -> backoff.reset()
                                    is PersonalDetailInputOutcome.Rejected,
                                    is PersonalDetailInputOutcome.RoundClosed,
                                    PersonalDetailInputOutcome.StaleRoundIgnored,
                                    -> {
                                        rejectedOrClosed = true
                                        throw CancellationException("A52 observation round terminated.")
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            attemptFailure = failure
                        }
                    }
                    val demandWatcher = launch {
                        merge(
                            shouldObserve.filter { !it }.let { inactive ->
                                flow {
                                    inactive.first()
                                    emit(false)
                                }
                            },
                            combinedStops.let { stops ->
                                flow {
                                    stops.first()
                                    emit(true)
                                }
                            },
                        ).collect { isExternalStop ->
                            if (!isExternalStop) {
                                demandDropped = true
                            }
                            attemptJob.cancel()
                        }
                    }
                    try {
                        attemptJob.join()
                    } finally {
                        demandWatcher.cancel()
                    }
                }

                currentCoroutineContext().ensureActive()
                if (closedFlag.value || shouldStop()) {
                    roundHandled = true
                    onObservationRoundLost(expectedRoundToken = roundToken)
                    val stop = WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed)
                    onTerminalStop(stop)
                    return stop
                }
                if (demandDropped) {
                    roundHandled = true
                    onObservationRoundLost(expectedRoundToken = roundToken)
                    backoff.reset()
                    continue
                }
                val failure = attemptFailure
                if (failure != null) {
                    roundHandled = true
                    onObservationRoundLost(expectedRoundToken = roundToken)
                    when (val disposition = classifyProjectionFailure(failure, stopOnNotFound = true)) {
                        is StreamFailureDisposition.Terminal -> {
                            val stop = WorkspaceTerminalStop(
                                reason = disposition.reason,
                                cause = failure,
                                detail = failure.message,
                            )
                            onTerminalStop(stop)
                            return stop
                        }
                        is StreamFailureDisposition.Retryable -> {
                            val retryDelay = backoff.nextDelay(busy = disposition.busy)
                            waitBackoffInterruptibly(
                                delayDuration = retryDelay,
                                shouldStop = { closedFlag.value || shouldStop() || !shouldObserve.value },
                                stopSignals = combinedStops,
                                wakeSignals = onlineWakeups,
                            )
                            continue
                        }
                    }
                }
                roundHandled = true
                if (!rejectedOrClosed) {
                    onWireInput(roundToken, AgentDetailWireInput.EndOfStream)
                }
            } finally {
                if (!roundHandled) {
                    withContext(NonCancellable) {
                        onObservationRoundLost(expectedRoundToken = roundToken)
                    }
                }
            }
            val retryDelay = backoff.nextDelay(busy = false)
            waitBackoffInterruptibly(
                delayDuration = retryDelay,
                shouldStop = { closedFlag.value || shouldStop() || !shouldObserve.value },
                stopSignals = combinedStops,
                wakeSignals = onlineWakeups,
            )
        }
    }

    /** Closes the tracker, cancelling all active idle grace timers and settling remaining barriers as Unknown. */
    suspend fun close() {
        val decisionsToNotify = ArrayList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>()
        val unknownsToNotify = ArrayList<PersonalDetailBarrierUnknown>()
        mutex.withLock {
            if (closedFlag.value) return@withLock
            closedFlag.value = true
            foreground = false
            revokeActiveRoundLocked(
                reason = PersonalDetailUnknownReason.TrackerClosed,
                decisionsOut = decisionsToNotify,
                unknownsOut = unknownsToNotify,
            )
            _shouldObserve.value = false
        }
        dispatchNotifications(decisionsToNotify, unknownsToNotify, acpTransition = null, rejection = null)
    }

    private fun applyAcpTransitionLocked(transition: AgentDetailAcpOptionsTransition) {
        val current = _acpOptionsState.value
        _acpOptionsState.value = when (transition) {
            is AgentDetailAcpOptionsTransition.Unbound -> PersonalAcpOptionsState(
                latestRevision = AcpOptionsRevision.Unbound,
                lastAvailableRevision = null,
                isFresh = false,
                confirmedUnbound = true,
            )
            is AgentDetailAcpOptionsTransition.Unavailable -> current.copy(
                latestRevision = AcpOptionsRevision.Unavailable,
                isFresh = false,
                confirmedUnbound = false,
            )
            is AgentDetailAcpOptionsTransition.InitialAvailable -> PersonalAcpOptionsState(
                latestRevision = transition.revision,
                lastAvailableRevision = transition.revision,
                isFresh = true,
                confirmedUnbound = false,
            )
            is AgentDetailAcpOptionsTransition.Unchanged -> PersonalAcpOptionsState(
                latestRevision = transition.revision,
                lastAvailableRevision = transition.revision,
                isFresh = true,
                confirmedUnbound = false,
            )
            is AgentDetailAcpOptionsTransition.Advanced -> PersonalAcpOptionsState(
                latestRevision = transition.current,
                lastAvailableRevision = transition.current,
                isFresh = true,
                confirmedUnbound = false,
            )
            is AgentDetailAcpOptionsTransition.BridgeReplaced -> PersonalAcpOptionsState(
                latestRevision = transition.current,
                lastAvailableRevision = transition.current,
                isFresh = true,
                confirmedUnbound = false,
            )
            is AgentDetailAcpOptionsTransition.Recovered -> PersonalAcpOptionsState(
                latestRevision = transition.current,
                lastAvailableRevision = transition.current,
                isFresh = true,
                confirmedUnbound = false,
            )
            is AgentDetailAcpOptionsTransition.SameBridgeRegression -> current.copy(
                isFresh = false,
                confirmedUnbound = false,
            )
        }
    }

    private fun revokeActiveRoundLocked(
        reason: PersonalDetailUnknownReason,
        decisionsOut: MutableList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>,
        unknownsOut: MutableList<PersonalDetailBarrierUnknown>,
    ) {
        currentState = null
        _activeRoundToken.value = null
        _streamState.value = null
        // Never treat round loss or rejection as AcpOptionsRevision.Unbound.
        _acpOptionsState.value = _acpOptionsState.value.copy(isFresh = false)
        reevaluateAllBarriersLocked(
            reasonForLost = reason,
            decisionsOut = decisionsOut,
            unknownsOut = unknownsOut,
        )
        publishDemandLocked()
    }

    private fun reevaluateAllBarriersLocked(
        reasonForLost: PersonalDetailUnknownReason,
        decisionsOut: MutableList<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>,
        unknownsOut: MutableList<PersonalDetailBarrierUnknown>,
    ): Map<String, AgentDetailBarrierDecision> {
        val result = LinkedHashMap<String, AgentDetailBarrierDecision>(barriers.size)
        val toRemove = ArrayList<String>()
        for ((commandId, entry) in barriers) {
            val decision = evaluateAgentDetailSettlementBarrier(currentState, entry.barrier)
            entry.lastDecision = decision
            result[commandId] = decision
            decisionsOut.add(entry.barrier to decision)
            when (decision) {
                is AgentDetailBarrierDecision.EligibleForIdleGrace -> {
                    // Only EligibleForIdleGrace starts or continues the 2s timer; never restart an active timer.
                    startGraceTimerIfAbsentLocked(entry)
                }
                is AgentDetailBarrierDecision.ObservationRoundLost -> {
                    cancelGraceLocked(entry)
                    toRemove.add(commandId)
                    unknownsOut.add(
                        PersonalDetailBarrierUnknown(
                            agentId = agentId,
                            barrier = entry.barrier,
                            decision = decision,
                            reason = reasonForLost,
                        ),
                    )
                }
                is AgentDetailBarrierDecision.AwaitingFirstFrame,
                is AgentDetailBarrierDecision.BeforeAdmissionBarrier,
                AgentDetailBarrierDecision.CommandStillQueued,
                is AgentDetailBarrierDecision.InternallyBusy,
                -> {
                    cancelGraceLocked(entry)
                }
            }
        }
        for (commandId in toRemove) {
            barriers.remove(commandId)
        }
        return result
    }

    private fun startGraceTimerIfAbsentLocked(entry: TrackedBarrierEntry) {
        if (entry.graceJob?.isActive == true) return
        nextGraceToken += 1L
        val graceToken = nextGraceToken
        val commandId = entry.barrier.commandId
        val expectedRoundToken = entry.barrier.observationRoundToken
        entry.graceToken = graceToken
        entry.graceJob = timerScope.launch {
            runIdleGraceTimer(
                commandId = commandId,
                expectedRoundToken = expectedRoundToken,
                graceToken = graceToken,
            )
        }
    }

    private fun cancelGraceLocked(entry: TrackedBarrierEntry) {
        nextGraceToken += 1L
        entry.graceToken = nextGraceToken
        entry.graceJob?.cancel()
        entry.graceJob = null
    }

    private suspend fun runIdleGraceTimer(
        commandId: String,
        expectedRoundToken: Long,
        graceToken: Long,
    ) {
        delay(idleGraceDuration)
        currentCoroutineContext().ensureActive()

        val recheckHook = confirmBeforeGraceExpiry
        if (recheckHook != null) {
            val stillValid = mutex.withLock {
                val entry = barriers[commandId]
                !closedFlag.value &&
                    entry != null &&
                    entry.graceToken == graceToken &&
                    currentState?.observationRoundToken == expectedRoundToken
            }
            if (!stillValid) return
            val refreshedFrame = try {
                recheckHook(agentId, expectedRoundToken)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                driverLogger.debug(failure) {
                    "Pre-expiry A52 atomic recheck failed for $agentId command=$commandId; falling back to current round evaluation."
                }
                null
            }
            if (refreshedFrame != null) {
                onWireInput(expectedRoundToken, AgentDetailWireInput.Frame(refreshedFrame))
            }
        }

        val unknownOutcome = mutex.withLock {
            val entry = barriers[commandId] ?: return@withLock null
            if (closedFlag.value || entry.graceToken != graceToken) return@withLock null
            val finalDecision = evaluateAgentDetailSettlementBarrier(currentState, entry.barrier)
            entry.lastDecision = finalDecision
            when (finalDecision) {
                is AgentDetailBarrierDecision.EligibleForIdleGrace -> {
                    barriers.remove(commandId)
                    entry.graceJob = null
                    publishDemandLocked()
                    // Idle grace expiry ALWAYS resolves to Unknown, never command success (§4.4 step 6).
                    PersonalDetailBarrierUnknown(
                        agentId = agentId,
                        barrier = entry.barrier,
                        decision = finalDecision,
                        reason = PersonalDetailUnknownReason.IdleGraceExpired,
                    )
                }
                is AgentDetailBarrierDecision.ObservationRoundLost -> {
                    barriers.remove(commandId)
                    entry.graceJob = null
                    publishDemandLocked()
                    PersonalDetailBarrierUnknown(
                        agentId = agentId,
                        barrier = entry.barrier,
                        decision = finalDecision,
                        reason = PersonalDetailUnknownReason.ObservationRoundLost,
                    )
                }
                is AgentDetailBarrierDecision.AwaitingFirstFrame,
                is AgentDetailBarrierDecision.BeforeAdmissionBarrier,
                AgentDetailBarrierDecision.CommandStillQueued,
                is AgentDetailBarrierDecision.InternallyBusy,
                -> {
                    entry.graceJob = null
                    null
                }
            }
        }
        if (unknownOutcome != null) {
            onBarrierUnknown(unknownOutcome)
        }
    }

    private fun publishDemandLocked() {
        _shouldObserve.value = !closedFlag.value && (foreground || barriers.isNotEmpty())
    }

    private suspend fun dispatchNotifications(
        decisions: List<Pair<AgentDetailCommandBarrier, AgentDetailBarrierDecision>>,
        unknowns: List<PersonalDetailBarrierUnknown>,
        acpTransition: AgentDetailAcpOptionsTransition?,
        rejection: AgentDetailFrameRejection?,
    ) {
        if (acpTransition != null) {
            onAcpOptionsTransition(acpTransition)
        }
        if (rejection != null) {
            onRoundRejected(rejection)
        }
        for ((barrier, decision) in decisions) {
            onBarrierDecision(barrier, decision)
        }
        for (unknown in unknowns) {
            onBarrierUnknown(unknown)
        }
    }
}
