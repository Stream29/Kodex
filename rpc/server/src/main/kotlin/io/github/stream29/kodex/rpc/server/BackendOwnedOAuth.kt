@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptDeviceCodeWait
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptPrepareAndWait
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthAuthorization
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * Backend-owned callback and observation lifecycle. Provider exchange and persistence remain in
 * the existing backend OAuth engine; this adapter owns only listener resources, sanitized
 * projections, and result handles.
 */
internal class BackendOwnedOAuth(
    scope: CoroutineScope,
    private val candidates: (OAuthTarget) -> List<String>,
    private val begin: suspend (OAuthTarget, String, (Long) -> Unit) -> BackendOAuthPreparation,
    private val waitingState: suspend (Long) -> String,
    private val holdPendingDeadline: suspend (Long) -> Boolean,
    private val complete: suspend (Long, String) -> Unit,
    private val cancelInner: suspend (Long) -> Unit,
    private val releaseInner: suspend (Long) -> Unit,
    private val openListener: suspend (CoroutineScope, List<String>) -> OAuthLoopbackListener = { _, _ ->
        error("OAuth callback listener is not configured.")
    },
    private val openTargetListener: (suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener)? = null,
    private val prepareOpenAiDeviceCode: (suspend (OAuthTarget.OpenAi) -> OpenAiDeviceCodeChallenge)? = null,
    private val pollOpenAiDeviceCode: (suspend (OpenAiDeviceCodeChallenge) -> OpenAiLoginResult<OpenAiDeviceCodePoll>)? = null,
    private val completeOpenAiDeviceCode: (suspend (OAuthTarget.OpenAi, OpenAiDeviceCodeChallenge, OpenAiDeviceCodeAuthorization) -> Unit)? = null,
    private val callbackDeadline: Duration = 10.minutes,
    private val capacity: Int = 128,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val clock: Clock = Clock.System,
    private val timing: OAuthAttemptTiming = OAuthAttemptTiming(prepareAndWait = callbackDeadline),
    private val persistenceTracker: OAuthPersistenceTracker? = null,
) : OAuthAttemptOwner {
    private val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(requireNotNull(scope.coroutineContext[Job])))
    private val attempts = BackendOAuthAttemptRegistry(owner, capacity)
    private val terminalHandoffs = ConcurrentHashMap<AttemptRef, TerminalHandoffEntry>()

    @Volatile
    private var attachedSink: OAuthAttemptProjectionSink? = null

    override val ownerEpoch: String = randomOpaque128()
    override val isActive: Boolean get() = owner.coroutineContext.job.isActive

    init {
        require(callbackDeadline.isPositive() && callbackDeadline.isFinite())
    }

    override fun attachProjectionSink(sink: OAuthAttemptProjectionSink) {
        attachedSink = sink
    }

    fun start(target: OAuthTarget): Flow<OAuthLoginEvent> = flow {
        val slot = attempts.reserve(target)
        val reservedAt = timeSource.markNow()
        val ready = CompletableDeferred<OAuthAuthorization>()
        val worker = owner.launch(start = CoroutineStart.LAZY) {
            runAttempt(slot, ready, null, null, reservedAt.elapsedNow(), sink = null)
        }
        worker.invokeOnCompletion {
            ready.completeExceptionally(IllegalStateException("Authorization could not be prepared."))
        }
        var attached = false
        var failure: Throwable? = null
        try {
            attached = attempts.attachWorker(slot, worker)
            check(attached) { "Authorization could not be prepared." }
            worker.start()
            emit(OAuthLoginEvent.Authorization(ready.await()))
            when (slot.result.await()) {
                OAuthAttemptOutcome.Committed -> emit(OAuthLoginEvent.Committed)
                OAuthAttemptOutcome.Failed -> throw slot.failure ?: IllegalStateException("Authorization failed.")
                OAuthAttemptOutcome.TimedOut -> error("Authorization timed out.")
                OAuthAttemptOutcome.Cancelled -> error("Authorization was cancelled.")
                OAuthAttemptOutcome.Released -> error("Authorization was released.")
                OAuthAttemptOutcome.BackendStopped -> error("Authorization backend stopped.")
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            closeBackendResources(
                failure,
                {
                    if (attempts.releasePending(slot) || !attached) worker.cancelAndJoin()
                    // A lazy worker cancelled before its first instruction has no worker finally.
                    if (worker.isCompleted) attempts.retire(slot)
                },
            )
        }
    }

    private fun prepareWaitBudget(target: OAuthTarget, hasRef: Boolean): Duration {
        val base = if (hasRef) timing.prepareAndWait else callbackDeadline
        return if (target is OAuthTarget.OpenAi && base == OAuthAttemptPrepareAndWait) {
            OAuthAttemptDeviceCodeWait
        } else {
            base
        }
    }

    override suspend fun start(target: OAuthTarget, sink: OAuthAttemptProjectionSink): OAuthAttemptStarted {
        currentCoroutineContext().ensureActive()
        if (!isActive) throw oauthStartRejection(BusinessErrorCode.UNAVAILABLE, CredentialDiagnostic("OAuth backend is stopped."))
        val reservedWallMs = clock.now().toEpochMilliseconds()
        val reservedAt = timeSource.markNow()
        val waitBudget = prepareWaitBudget(target, hasRef = true)
        val slot = try {
            attempts.reserveWithRef(target, reservedWallMs + waitBudget.inWholeMilliseconds)
        } catch (rejected: OAuthReserveRejected) {
            throw oauthStartRejection(rejected.code, CredentialDiagnostic(rejected.message ?: "OAuth target is busy."))
        }
        val ready = CompletableDeferred<OAuthAttemptStarted>()
        val readyDelivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = owner.launch(start = CoroutineStart.LAZY) {
            runAttempt(slot, null, ready, readyDelivered, reservedAt.elapsedNow(), sink = sink)
        }
        worker.invokeOnCompletion { cause ->
            if (!ready.isCompleted) {
                val rejection = (cause as? OAuthPreparationRejection)
                    ?: OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, "Authorization could not be prepared.", cause)
                ready.completeExceptionally(rejection)
            }
        }
        var attached = false
        var started: OAuthAttemptStarted? = null
        try {
            attached = attempts.attachWorker(slot, worker)
            if (!attached) {
                throw oauthStartRejection(BusinessErrorCode.UNAVAILABLE, CredentialDiagnostic("OAuth worker could not be attached."))
            }
            worker.start()
            started = ready.await()
            return started
        } catch (error: Throwable) {
            if (started == null && !readyDelivered.get()) {
                withContext(NonCancellable) {
                    if (attempts.releasePending(slot) || !attached) worker.cancelAndJoin()
                    if (worker.isCompleted) attempts.retire(slot)
                }
            }
            when (error) {
                is CancellationException -> throw error
                is OAuthPreparationRejection -> throw oauthStartRejection(error.code, error.diagnostic)
                else -> throw error
            }
        }
    }

    override suspend fun releasePending(ref: AttemptRef, sink: OAuthAttemptProjectionSink) {
        val released = attempts.releasePendingByRef(ref) ?: return
        val settled = settleAndPublishTerminal(
            slot = released,
            outcome = OAuthAttemptOutcome.Released,
            terminalState = OAuthAttemptState.Cancelled,
            sink = sink,
        )
        released.worker?.cancel()
        if (settled != null && !settled.second && owner.isActive) {
            scheduleTerminalRetry(settled.first, sink)
        }
    }

    override suspend fun cancel(ref: AttemptRef, sink: OAuthAttemptProjectionSink) {
        val decision = attempts.requestCancelByRef(ref) ?: return
        if (decision.confirmedUncommitted) {
            val settled = settleAndPublishTerminal(
                slot = decision.attempt,
                outcome = OAuthAttemptOutcome.Cancelled,
                terminalState = OAuthAttemptState.Cancelled,
                sink = sink,
            )
            decision.attempt.worker?.cancel()
            if (settled != null && !settled.second && owner.isActive) {
                scheduleTerminalRetry(settled.first, sink)
            }
        } else {
            decision.attempt.worker?.cancel()
        }
    }

    override fun lookupLocal(ref: AttemptRef): OAuthAttemptProjection? {
        val entry = terminalHandoffs[ref] ?: return null
        val nowMs = clock.now().toEpochMilliseconds()
        if (nowMs > entry.terminalDeadlineMs) {
            terminalHandoffs.remove(ref, entry)
            return null
        }
        return entry.projection
    }

    override fun isOwnerAndAttemptActive(ref: AttemptRef): Boolean = isActive && attempts.isRefActive(ref)

    suspend fun isTargetBusy(target: OAuthTarget): Boolean = attempts.isTargetBusy(target)

    suspend fun cancel(id: Long) {
        attempts.cancel(id)?.worker?.cancel()
    }

    suspend fun cancelTarget(target: OAuthTarget) {
        val sink = attachedSink
        for (decision in attempts.requestCancelTarget(target)) {
            if (decision.confirmedUncommitted && decision.attempt.ref != null) {
                val settled = settleAndPublishTerminal(
                    slot = decision.attempt,
                    outcome = OAuthAttemptOutcome.Cancelled,
                    terminalState = OAuthAttemptState.Cancelled,
                    sink = sink,
                )
                decision.attempt.worker?.cancel()
                if (settled != null && !settled.second && sink != null && owner.isActive) {
                    scheduleTerminalRetry(settled.first, sink)
                }
            } else {
                decision.attempt.worker?.cancel()
            }
        }
    }

    suspend fun closeAndJoin() = withContext(NonCancellable) {
        owner.cancel()
        attempts.close()
        owner.coroutineContext.job.cancelAndJoin()
    }

    private suspend fun runAttempt(
        slot: BackendOAuthAttemptRegistry.Attempt,
        legacyReady: CompletableDeferred<OAuthAuthorization>?,
        refReady: CompletableDeferred<OAuthAttemptStarted>?,
        readyDelivered: java.util.concurrent.atomic.AtomicBoolean?,
        elapsedBeforeStart: Duration,
        sink: OAuthAttemptProjectionSink?,
    ) {
        var listener: OAuthLoopbackListener? = null
        var listenerClose: Deferred<Unit>? = null
        var innerId: Long? = null
        var innerCleanedUp = false
        var watchdog: Job? = null
        var exchangeJob: Deferred<Unit>? = null
        var exchangeWatchdog: Job? = null
        var trackedCode: String? = null
        var processingPublishJob: Job? = null
        var publishedWaiting = false
        var exchangeSucceeded = false
        var exchangeError: Throwable? = null
        var stage = "OAuth preparation"
        try {
            val waitBudget = prepareWaitBudget(slot.target, hasRef = slot.ref != null)
            val remaining = waitBudget - elapsedBeforeStart
            if (!remaining.isPositive()) {
                if (attempts.finish(slot, OAuthAttemptOutcome.TimedOut) && slot.ref != null) {
                    val settled = settleAndPublishTerminal(slot, OAuthAttemptOutcome.TimedOut, OAuthAttemptState.Expired, sink)
                    if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                }
                return
            }
            val attemptJob = currentCoroutineContext().job
            watchdog = owner.launch(start = CoroutineStart.UNDISPATCHED) {
                timing.awaitDeadline(OAuthDeadlineStage.PrepareAndWait, remaining)
                if (attempts.finish(slot, OAuthAttemptOutcome.TimedOut)) {
                    if (slot.ref != null) {
                        val settled = settleAndPublishTerminal(slot, OAuthAttemptOutcome.TimedOut, OAuthAttemptState.Expired, sink)
                        if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                    }
                    attemptJob.cancel(CancellationException("Authorization deadline elapsed."))
                }
            }
            if (slot.target is OAuthTarget.OpenAi) {
                val prepare = prepareOpenAiDeviceCode
                    ?: throw OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, "OpenAI device code login is not configured.")
                val pollOnce = pollOpenAiDeviceCode
                    ?: throw OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, "OpenAI device code polling is not configured.")
                val completeDeviceCode = completeOpenAiDeviceCode
                    ?: throw OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, "OpenAI device code completion is not configured.")
                val deviceChallenge = try {
                    prepare(slot.target)
                } catch (failure: IllegalArgumentException) {
                    throw classifyPreparationArgumentFailure(failure)
                }
                val challenge = OAuthChallenge.DeviceCode(
                    verificationUrl = deviceChallenge.verificationUrl,
                    userCode = deviceChallenge.userCode,
                )
                check(attempts.waiting(slot)) { "OAuth attempt is no longer pending." }
                val activeSink = sink ?: attachedSink
                if (slot.ref != null && activeSink != null) {
                    val rev = attempts.nextRevision(slot)
                    val waitProjection = OAuthAttemptProjection(
                        ref = slot.ref,
                        ownerEpoch = ownerEpoch,
                        revision = rev,
                        target = slot.target,
                        state = OAuthAttemptState.WaitingForCallback,
                        phaseDeadlineMs = slot.phaseDeadlineMs,
                        terminalDeadlineMs = null,
                    )
                    if (!activeSink.publish(waitProjection)) {
                        throw OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, "OAuth handoff store is unavailable.")
                    }
                    publishedWaiting = true
                }
                withContext(NonCancellable) {
                    legacyReady?.complete(OAuthAuthorization(slot.id, challenge))
                    if (slot.ref != null) {
                        readyDelivered?.set(true)
                        refReady?.complete(OAuthAttemptStarted(slot.ref, challenge))
                    }
                }
                var deviceAuth: OpenAiDeviceCodeAuthorization? = null
                stage = "OAuth device code polling"
                while (deviceAuth == null) {
                    currentCoroutineContext().ensureActive()
                    val pollSnap = attempts.snapshotState(slot)
                    if (pollSnap.cancelRequested || pollSnap.phase == BackendOAuthAttemptRegistry.Phase.Cleaning) {
                        if (slot.ref != null) {
                            val settled = settleAndPublishTerminal(slot, OAuthAttemptOutcome.Cancelled, OAuthAttemptState.Cancelled, sink)
                            if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                        } else {
                            attempts.finish(slot, OAuthAttemptOutcome.Cancelled)
                        }
                        return
                    }
                    when (val pollResult = pollOnce(deviceChallenge)) {
                        is OpenAiResult.Success -> when (val poll = pollResult.value) {
                            OpenAiDeviceCodePoll.Pending -> timing.deviceCodePollWait(deviceChallenge.intervalSeconds)
                            is OpenAiDeviceCodePoll.Authorized -> deviceAuth = poll.authorization
                        }
                        is OpenAiResult.Failure -> {
                            slot.failure = pollResult.error.diagnostic("OAuth device authorization rejected")
                            oauthLogger.warn { slot.failure?.message }
                            watchdog.cancel()
                            if (slot.ref != null) {
                                val settled = settleAndPublishTerminal(
                                    slot = slot,
                                    outcome = OAuthAttemptOutcome.Failed,
                                    terminalState = OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied),
                                    sink = sink,
                                )
                                if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                            } else {
                                attempts.finish(slot, OAuthAttemptOutcome.Failed)
                            }
                            return
                        }
                    }
                }
                val nowMs = clock.now().toEpochMilliseconds()
                val processingDeadlineMs = nowMs + (timing.exchangeAndPersist + timing.cleanupReserve).inWholeMilliseconds
                if (!attempts.accept(slot, processingDeadlineMs)) {
                    return
                }
                watchdog.cancel()

                val preSnap = attempts.snapshotState(slot)
                if (preSnap.cancelRequested) {
                    if (slot.ref != null) {
                        val settled = settleAndPublishTerminal(slot, OAuthAttemptOutcome.Cancelled, OAuthAttemptState.Cancelled, sink)
                        if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                    } else {
                        attempts.finish(slot, OAuthAttemptOutcome.Cancelled)
                    }
                    return
                }

                trackedCode = deviceAuth.authorizationCode.also { persistenceTracker?.beginTracking(it) }
                if (slot.ref != null && activeSink != null) {
                    val rev = attempts.nextRevision(slot)
                    val processingProjection = OAuthAttemptProjection(
                        ref = slot.ref,
                        ownerEpoch = ownerEpoch,
                        revision = rev,
                        target = slot.target,
                        state = OAuthAttemptState.Processing,
                        phaseDeadlineMs = preSnap.phaseDeadlineMs,
                        terminalDeadlineMs = null,
                    )
                    processingPublishJob = owner.launch { publishBestEffort(activeSink, processingProjection) }
                }

                val activeExchange = owner.async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        completeDeviceCode(slot.target, deviceChallenge, deviceAuth)
                        exchangeSucceeded = true
                    } catch (failure: Throwable) {
                        exchangeError = failure
                        throw failure
                    }
                }
                exchangeJob = activeExchange
                stage = "OAuth device authorization exchange and persistence"
                exchangeWatchdog = owner.launch(start = CoroutineStart.UNDISPATCHED) {
                    timing.awaitDeadline(OAuthDeadlineStage.ExchangeAndPersist, timing.exchangeAndPersist)
                    if (attempts.markProcessingTimedOut(slot)) {
                        attemptJob.cancel(CancellationException("OAuth processing deadline elapsed."))
                    }
                }
                activeExchange.await()
                exchangeWatchdog.cancel()
                processingPublishJob?.cancel()

                if (slot.ref != null) {
                    val settled = settleAndPublishTerminal(
                        slot = slot,
                        outcome = OAuthAttemptOutcome.Committed,
                        terminalState = OAuthAttemptState.Committed,
                        sink = sink,
                    )
                    if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                } else {
                    attempts.finish(slot, OAuthAttemptOutcome.Committed)
                }
                return
            }

            val callback = run {
                val targetCandidates = try {
                    candidates(slot.target)
                } catch (failure: IllegalArgumentException) {
                    throw OAuthPreparationRejection(BusinessErrorCode.INVALID_OAUTH_TARGET, "Invalid OAuth target", failure)
                }
                stage = "OAuth callback listener setup"
                val opened = openTargetListener?.invoke(owner, slot.target, targetCandidates)
                    ?: openListener(owner, targetCandidates)
                listener = opened
                stage = "OAuth browser authorization preparation"
                val prepared = try {
                    begin(slot.target, opened.redirectUri) { innerId = it }
                } catch (failure: IllegalArgumentException) {
                    throw classifyPreparationArgumentFailure(failure)
                }
                check(innerId == prepared.id) { "OAuth preparation identity mismatch." }
                val authorization = try {
                    prepared.authorization.await()
                } catch (failure: IllegalArgumentException) {
                    throw classifyPreparationArgumentFailure(failure)
                }
                val browserUrl = (authorization.challenge as? OAuthChallenge.BrowserRedirect)?.url
                    ?: error("Callback flow requires browser redirect challenge.")
                check(authorization.attemptId == prepared.id) { "OAuth preparation identity mismatch." }
                val state = try {
                    authorizationState(browserUrl, opened.redirectUri)
                } catch (failure: IllegalArgumentException) {
                    throw OAuthPreparationRejection(BusinessErrorCode.INVALID_OAUTH_TARGET, "Invalid authorization binding", failure)
                }
                check(state == waitingState(prepared.id)) { "OAuth state binding mismatch." }
                check(attempts.waiting(slot)) { "OAuth attempt is no longer pending." }
                val activeSink = sink ?: attachedSink
                if (slot.ref != null && activeSink != null) {
                    val rev = attempts.nextRevision(slot)
                    val waitProjection = OAuthAttemptProjection(
                        ref = slot.ref,
                        ownerEpoch = ownerEpoch,
                        revision = rev,
                        target = slot.target,
                        state = OAuthAttemptState.WaitingForCallback,
                        phaseDeadlineMs = slot.phaseDeadlineMs,
                        terminalDeadlineMs = null,
                    )
                    if (!activeSink.publish(waitProjection)) {
                        throw OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, "OAuth handoff store is unavailable.")
                    }
                    publishedWaiting = true
                }
                withContext(NonCancellable) {
                    opened.armStateWithAdmission(state) {
                        val nowMs = clock.now().toEpochMilliseconds()
                        val processingDeadlineMs =
                            nowMs + (timing.exchangeAndPersist + timing.cleanupReserve).inWholeMilliseconds
                        holdPendingDeadline(prepared.id) && attempts.accept(slot, processingDeadlineMs)
                    }
                    legacyReady?.complete(OAuthAuthorization(slot.id, OAuthChallenge.BrowserRedirect(browserUrl)))
                    if (slot.ref != null) {
                        readyDelivered?.set(true)
                        refReady?.complete(OAuthAttemptStarted(slot.ref, OAuthChallenge.BrowserRedirect(browserUrl)))
                    }
                }
                stage = "OAuth callback listener wait"
                opened.awaitCallback()
            }
            watchdog.cancel()
            listener?.let { opened ->
                listenerClose = owner.async(start = CoroutineStart.UNDISPATCHED) { opened.closeAndJoin() }
                listener = null
            }

            val denial = callbackDenial(callback)
            if (denial != null) {
                try {
                    complete(requireNotNull(innerId), callback)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    denial.addSuppressed(credentialFailure("Completing denied OAuth callback", failure))
                }
                slot.failure = denial
                oauthLogger.warn(denial) { "OAuth callback denied." }
                if (slot.ref != null) {
                    val settled = settleAndPublishTerminal(
                        slot = slot,
                        outcome = OAuthAttemptOutcome.Failed,
                        terminalState = OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied),
                        sink = sink,
                    )
                    if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                } else {
                    attempts.finish(slot, OAuthAttemptOutcome.Failed)
                }
                return
            }

            val preSnap = attempts.snapshotState(slot)
            if (preSnap.cancelRequested) {
                if (slot.ref != null) {
                    val settled = settleAndPublishTerminal(slot, OAuthAttemptOutcome.Cancelled, OAuthAttemptState.Cancelled, sink)
                    if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                } else {
                    attempts.finish(slot, OAuthAttemptOutcome.Cancelled)
                }
                return
            }

            trackedCode = extractCallbackCode(callback)?.also { persistenceTracker?.beginTracking(it) }

            val activeSink = sink ?: attachedSink
            if (slot.ref != null && activeSink != null) {
                val rev = attempts.nextRevision(slot)
                val processingProjection = OAuthAttemptProjection(
                    ref = slot.ref,
                    ownerEpoch = ownerEpoch,
                    revision = rev,
                    target = slot.target,
                    state = OAuthAttemptState.Processing,
                    phaseDeadlineMs = preSnap.phaseDeadlineMs,
                    terminalDeadlineMs = null,
                )
                processingPublishJob = owner.launch { publishBestEffort(activeSink, processingProjection) }
            }

            val id = requireNotNull(innerId)
            stage = "OAuth callback exchange and persistence"
            val activeExchange = owner.async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    complete(id, callback)
                    exchangeSucceeded = true
                } catch (failure: Throwable) {
                    exchangeError = failure
                    throw failure
                }
            }
            exchangeJob = activeExchange

            exchangeWatchdog = owner.launch(start = CoroutineStart.UNDISPATCHED) {
                timing.awaitDeadline(OAuthDeadlineStage.ExchangeAndPersist, timing.exchangeAndPersist)
                if (attempts.markProcessingTimedOut(slot)) {
                    attemptJob.cancel(CancellationException("OAuth processing deadline elapsed."))
                }
            }

            activeExchange.await()
            exchangeWatchdog.cancel()
            processingPublishJob?.cancel()

            if (slot.ref != null) {
                val settled = settleAndPublishTerminal(
                    slot = slot,
                    outcome = OAuthAttemptOutcome.Committed,
                    terminalState = OAuthAttemptState.Committed,
                    sink = sink,
                )
                if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
            } else {
                attempts.finish(slot, OAuthAttemptOutcome.Committed)
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                exchangeWatchdog?.cancel()
                processingPublishJob?.cancel()
                val currentExchange = exchangeJob
                val snap = attempts.snapshotState(slot)
                if (currentExchange != null && !currentExchange.isCompleted) {
                    if (attempts.explicitlyCancelled(slot) && !innerCleanedUp) {
                        innerCleanedUp = true
                        innerId?.let { id -> owner.launch { cleanup("Cancelling inner OAuth attempt", slot) { cancelInner(id) } } }
                    }
                    currentExchange.cancel(cancelled)
                    if (slot.ref != null && owner.isActive) {
                        awaitWithinCleanupReserve(currentExchange)
                    }
                }
                if (slot.ref != null) {
                    if (snap.terminalState == null) {
                        val (outcome, terminalState) = resolveCancelledProcessingOutcome(
                            exchangeStarted = currentExchange != null,
                            exchangeCompleted = currentExchange?.isCompleted == true,
                            exchangeSucceeded = exchangeSucceeded,
                            exchangeError = exchangeError,
                            snap = snap,
                            persistenceStarted = trackedCode?.let { persistenceTracker?.hasPersistenceStarted(it) } == true,
                            ownerActive = owner.coroutineContext.job.isActive,
                        )
                        if (terminalState != null) {
                            val settled = settleAndPublishTerminal(slot, outcome, terminalState, sink)
                            if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                        }
                    }
                } else if (owner.coroutineContext.job.isActive) {
                    attempts.finish(slot, OAuthAttemptOutcome.Failed)
                }
            }
            throw cancelled
        } catch (failure: Throwable) {
            val diagnostic = if (failure is OAuthPreparationRejection) failure.diagnostic else credentialFailure(stage, failure)
            slot.failure = diagnostic
            oauthLogger.warn(diagnostic) { "OAuth attempt failed." }
            withContext(NonCancellable) {
                exchangeWatchdog?.cancel()
                processingPublishJob?.cancel()
                val snap = attempts.snapshotState(slot)
                if (slot.ref != null) {
                    if (snap.terminalState == null) {
                        val persistenceStarted = trackedCode?.let { persistenceTracker?.hasPersistenceStarted(it) } == true
                        val (outcome, terminalState) = classifyExchangeFailure(
                            failure = failure,
                            snap = snap,
                            publishedWaiting = publishedWaiting,
                            persistenceStarted = persistenceStarted,
                        )
                        if (publishedWaiting || snap.phase != BackendOAuthAttemptRegistry.Phase.Preparing) {
                            val settled = settleAndPublishTerminal(slot, outcome, terminalState, sink)
                            if (settled != null && !settled.second && owner.isActive) scheduleTerminalRetry(settled.first, sink)
                        } else {
                            attempts.finish(slot, OAuthAttemptOutcome.Failed)
                        }
                    }
                    if (refReady != null && !refReady.isCompleted) {
                        val rejection = (failure as? OAuthPreparationRejection)
                            ?: OAuthPreparationRejection(BusinessErrorCode.UNAVAILABLE, diagnostic)
                        refReady.completeExceptionally(rejection)
                    }
                } else {
                    legacyReady?.completeExceptionally(diagnostic)
                    attempts.finish(slot, OAuthAttemptOutcome.Failed)
                }
            }
        } finally {
            watchdog?.cancel()
            exchangeWatchdog?.cancel()
            withContext(NonCancellable) {
                val explicit = attempts.explicitlyCancelled(slot)
                val currentExchange = exchangeJob
                if (currentExchange != null && !currentExchange.isCompleted) {
                    currentExchange.cancel()
                }
                if (!innerCleanedUp) {
                    innerCleanedUp = true
                    innerId?.let { id ->
                        cleanup("Cleaning up inner OAuth attempt", slot) {
                            if (explicit) cancelInner(id) else releaseInner(id)
                        }
                    }
                }
                currentExchange?.join()
                trackedCode?.let { persistenceTracker?.clear(it) }
                try {
                    cleanup("Closing OAuth callback listener", slot) {
                        listener?.closeAndJoin()
                        listenerClose?.await()
                    }
                } finally { attempts.retire(slot) }
            }
        }
    }

    private suspend fun awaitWithinCleanupReserve(exchange: Deferred<Unit>) {
        val timer = owner.launch(start = CoroutineStart.UNDISPATCHED) {
            timing.awaitDeadline(OAuthDeadlineStage.CleanupReserve, timing.cleanupReserve)
        }
        try {
            select {
                exchange.onJoin {}
                timer.onJoin {}
            }
        } finally {
            timer.cancel()
        }
    }

    private fun resolveCancelledProcessingOutcome(
        exchangeStarted: Boolean,
        exchangeCompleted: Boolean,
        exchangeSucceeded: Boolean,
        exchangeError: Throwable?,
        snap: BackendOAuthAttemptRegistry.AttemptSnapshot,
        persistenceStarted: Boolean,
        ownerActive: Boolean,
    ): Pair<OAuthAttemptOutcome, OAuthAttemptState.Terminal?> {
        if (exchangeStarted && exchangeCompleted) {
            if (exchangeSucceeded) {
                return OAuthAttemptOutcome.Committed to OAuthAttemptState.Committed
            }
            if (snap.timedOutInProcessing) {
                return OAuthAttemptOutcome.Failed to OAuthAttemptState.OutcomeUnknown
            }
            if (snap.cancelRequested) {
                val exFailure = exchangeError
                return if (persistenceStarted && exFailure is CancellationException) {
                    OAuthAttemptOutcome.Cancelled to OAuthAttemptState.OutcomeUnknown
                } else if (persistenceStarted && exFailure != null && isPreWritePersistenceRejection(exFailure)) {
                    OAuthAttemptOutcome.Cancelled to OAuthAttemptState.Cancelled
                } else if (!persistenceStarted) {
                    OAuthAttemptOutcome.Cancelled to OAuthAttemptState.Cancelled
                } else {
                    OAuthAttemptOutcome.Cancelled to OAuthAttemptState.OutcomeUnknown
                }
            }
            if (!ownerActive) {
                return OAuthAttemptOutcome.BackendStopped to null
            }
            return OAuthAttemptOutcome.Failed to OAuthAttemptState.OutcomeUnknown
        }
        if (snap.timedOutInProcessing) {
            return OAuthAttemptOutcome.Failed to OAuthAttemptState.OutcomeUnknown
        }
        if (!ownerActive) {
            return OAuthAttemptOutcome.BackendStopped to null
        }
        if (!exchangeStarted && snap.cancelRequested) {
            // Cancelled after admission before complete() was ever invoked.
            return OAuthAttemptOutcome.Cancelled to OAuthAttemptState.Cancelled
        }
        return OAuthAttemptOutcome.Failed to OAuthAttemptState.OutcomeUnknown
    }

    private fun classifyExchangeFailure(
        failure: Throwable,
        snap: BackendOAuthAttemptRegistry.AttemptSnapshot,
        publishedWaiting: Boolean,
        persistenceStarted: Boolean,
    ): Pair<OAuthAttemptOutcome, OAuthAttemptState.Terminal> {
        if (snap.cancelRequested && (!persistenceStarted || isPreWritePersistenceRejection(failure))) {
            return OAuthAttemptOutcome.Cancelled to OAuthAttemptState.Cancelled
        }
        if (!publishedWaiting && snap.phase == BackendOAuthAttemptRegistry.Phase.Preparing) {
            return OAuthAttemptOutcome.Failed to OAuthAttemptState.Failed(OAuthAttemptFailureReason.PreparationFailed)
        }
        return if (persistenceStarted) {
            OAuthAttemptOutcome.Failed to OAuthAttemptState.Failed(OAuthAttemptFailureReason.PersistenceFailed)
        } else {
            OAuthAttemptOutcome.Failed to OAuthAttemptState.Failed(OAuthAttemptFailureReason.ExchangeFailed)
        }
    }

    private suspend fun settleAndPublishTerminal(
        slot: BackendOAuthAttemptRegistry.Attempt,
        outcome: OAuthAttemptOutcome,
        terminalState: OAuthAttemptState.Terminal,
        sink: OAuthAttemptProjectionSink?,
    ): Pair<OAuthAttemptProjection, Boolean>? {
        val ref = slot.ref ?: return null
        val firstTerminalAtMs = clock.now().toEpochMilliseconds()
        val revision = attempts.settleAttempt(slot, outcome, terminalState, firstTerminalAtMs) ?: return null
        val terminalDeadlineMs = firstTerminalAtMs + timing.terminalRetention.inWholeMilliseconds
        val projection = OAuthAttemptProjection(
            ref = ref,
            ownerEpoch = ownerEpoch,
            revision = revision,
            target = slot.target,
            state = terminalState,
            phaseDeadlineMs = slot.phaseDeadlineMs,
            terminalDeadlineMs = terminalDeadlineMs,
        )
        recordTerminalHandoff(projection, published = false, terminalDeadlineMs = terminalDeadlineMs)
        val activeSink = sink ?: attachedSink
        val published = if (activeSink != null) {
            publishBestEffort(activeSink, projection)
        } else {
            false
        }
        if (published) {
            markTerminalPublished(ref)
        }
        return projection to published
    }

    private fun recordTerminalHandoff(
        projection: OAuthAttemptProjection,
        published: Boolean,
        terminalDeadlineMs: Long,
    ) {
        val nowMs = clock.now().toEpochMilliseconds()
        val maxEntries = (capacity * 4).coerceAtLeast(512)
        if (terminalHandoffs.size >= maxEntries) {
            terminalHandoffs.entries.removeIf { nowMs > it.value.terminalDeadlineMs }
            if (terminalHandoffs.size >= maxEntries) {
                terminalHandoffs.entries.minByOrNull { it.value.terminalDeadlineMs }?.key?.let {
                    terminalHandoffs.remove(it)
                }
            }
        }
        terminalHandoffs.putIfAbsent(
            projection.ref,
            TerminalHandoffEntry(projection, published, terminalDeadlineMs),
        )
    }

    private fun markTerminalPublished(ref: AttemptRef) {
        terminalHandoffs.computeIfPresent(ref) { _, existing ->
            existing.copy(published = true)
        }
    }

    private fun scheduleTerminalRetry(projection: OAuthAttemptProjection, explicitSink: OAuthAttemptProjectionSink?) {
        val deadlineMs = projection.terminalDeadlineMs ?: return
        owner.launch {
            var backoffMs = 200L
            while (owner.isActive) {
                val nowMs = clock.now().toEpochMilliseconds()
                if (nowMs >= deadlineMs) break
                val entry = terminalHandoffs[projection.ref]
                if (entry == null || entry.published) break
                delay(backoffMs.coerceAtMost((deadlineMs - nowMs).coerceAtLeast(1L)))
                val sink = explicitSink ?: attachedSink ?: break
                val published = publishBestEffort(sink, projection)
                if (published) {
                    markTerminalPublished(projection.ref)
                    break
                }
                backoffMs = (backoffMs * 2).coerceAtMost(5_000L)
            }
        }
    }

    private data class TerminalHandoffEntry(
        val projection: OAuthAttemptProjection,
        val published: Boolean,
        val terminalDeadlineMs: Long,
    )
}

private val oauthLogger = KotlinLogging.logger {}

private fun oauthStartRejection(code: BusinessErrorCode, diagnostic: CredentialDiagnostic): IllegalArgumentException =
    globalRejection(code, requireNotNull(diagnostic.message)).also { it.addSuppressed(diagnostic) }

private suspend fun publishBestEffort(sink: OAuthAttemptProjectionSink, projection: OAuthAttemptProjection): Boolean = try {
    sink.publish(projection)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    oauthLogger.warn(credentialFailure("Publishing OAuth handoff revision ${projection.revision}", failure)) {
        "Redis OAuth handoff write not confirmed."
    }
    false
}

private inline fun cleanup(stage: String, slot: BackendOAuthAttemptRegistry.Attempt, action: () -> Unit) {
    try {
        action()
    } catch (failure: Throwable) {
        val diagnostic = credentialFailure(stage, failure)
        slot.failure?.addSuppressed(diagnostic)
        oauthLogger.warn(diagnostic) { stage }
    }
}

private class OAuthPreparationRejection(
    val code: BusinessErrorCode,
    val diagnostic: CredentialDiagnostic,
) : IllegalStateException(diagnostic.message, diagnostic) {
    override val message: String get() = requireNotNull(diagnostic.message)
    constructor(code: BusinessErrorCode, message: String, failure: Throwable? = null) :
        this(code, failure?.let { credentialFailure(message, it) } ?: CredentialDiagnostic(message))
}

private fun classifyPreparationArgumentFailure(failure: IllegalArgumentException): OAuthPreparationRejection {
    val root = generateSequence<Throwable>(failure) { it.cause }.take(32).lastOrNull { it is GlobalOperationRejected }
    if (root is GlobalOperationRejected) {
        return OAuthPreparationRejection(root.code, "OAuth target rejected: ${root.code}", failure)
    }
    val msg = failure.message.orEmpty()
    return if ("already authorizing" in msg) {
        OAuthPreparationRejection(BusinessErrorCode.OAUTH_BUSY, "This target is already authorizing.", failure)
    } else {
        OAuthPreparationRejection(BusinessErrorCode.INVALID_OAUTH_TARGET, "Invalid OAuth target.", failure)
    }
}

private fun isPreWritePersistenceRejection(failure: Throwable): Boolean =
    failure is IllegalStateException && (
        failure.message == "The credential login is no longer current." ||
            failure.message == "The target credential no longer exists." ||
            failure.message?.contains("changed during authorization") == true
        )

private fun callbackDenial(rawCallbackUrl: String): CredentialDiagnostic? {
    val parameters = Url(rawCallbackUrl).parameters
    val error = parameters["error"] ?: return null
    return providerDenial("OAuth provider denied the callback", null, error, parameters["error_description"])
}

private fun extractCallbackCode(rawCallbackUrl: String): String? =
    runCatching { Url(rawCallbackUrl).parameters.getAll("code")?.singleOrNull() }.getOrNull()

private fun authorizationState(raw: String, redirectUri: String): String {
    require(raw.length <= 16_384 && raw.encodeToByteArray().size <= 16_384) {
        "Invalid authorization binding."
    }
    val url = try { Url(raw) } catch (failure: Exception) {
        throw IllegalArgumentException("Invalid authorization binding.", credentialFailure("Parsing authorization URL", failure))
    }
    val state = url.parameters.getAll("state")?.singleOrNull()
    require(
        raw.startsWith("${url.protocol.name}://") && raw.none { it <= ' ' || it == '\u007f' } &&
            url.protocol.name in setOf("http", "https") && url.host.isNotBlank() &&
            url.user == null && url.password == null && '#' !in raw && !state.isNullOrBlank() &&
            state.length <= 1024 && state.encodeToByteArray().size <= 1024 &&
            url.parameters.getAll("redirect_uri") == listOf(redirectUri),
    ) { "Invalid authorization binding." }
    return state
}
