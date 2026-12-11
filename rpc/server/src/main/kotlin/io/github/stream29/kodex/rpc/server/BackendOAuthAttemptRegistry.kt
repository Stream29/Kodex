package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Sanitized terminal outcome; it never retains a callback, authorization URL or credential. */
internal enum class OAuthAttemptOutcome { Committed, Failed, TimedOut, Cancelled, Released, BackendStopped }

internal class OAuthReserveRejected(val code: BusinessErrorCode, message: String) : IllegalStateException(message)

/**
 * Indexes live attempts only. Completion belongs to the operation, not to the registry.
 * A finishing attempt still occupies its target until its worker releases its resources.
 */
internal class BackendOAuthAttemptRegistry(
    private val scope: CoroutineScope,
    private val capacity: Int = 128,
) {
    internal class Attempt internal constructor(
        val id: Long,
        val target: OAuthTarget,
        val ref: AttemptRef? = null,
    ) {
        internal val result = CompletableDeferred<OAuthAttemptOutcome>()
        internal var failure: CredentialDiagnostic? = null
        internal var phase = Phase.Preparing
        internal var worker: Job? = null
        internal var terminal: OAuthAttemptOutcome? = null
        internal var revision: Long = 0L
        internal var phaseDeadlineMs: Long = 0L
        internal var cancelRequested: Boolean = false
        internal var timedOutInProcessing: Boolean = false
        internal var commitConfirmed: Boolean = false
        internal var terminalState: OAuthAttemptState.Terminal? = null
        internal var terminalAtMs: Long? = null
    }

    internal data class CancelDecision(
        val attempt: Attempt,
        val confirmedUncommitted: Boolean,
    )

    internal enum class Phase { Preparing, Waiting, Accepted, Cleaning }

    private val mutex = Mutex()
    private val entries = mutableMapOf<Long, Attempt>()
    private val activeRefs = ConcurrentHashMap<AttemptRef, Attempt>()
    private var closed = false

    init {
        require(capacity > 0)
    }

    suspend fun reserve(target: OAuthTarget): Attempt = reserveInternal(target, withRef = false, phaseDeadlineMs = 0L)

    suspend fun reserveWithRef(target: OAuthTarget, phaseDeadlineMs: Long): Attempt =
        reserveInternal(target, withRef = true, phaseDeadlineMs = phaseDeadlineMs)

    private suspend fun reserveInternal(target: OAuthTarget, withRef: Boolean, phaseDeadlineMs: Long): Attempt =
        mutex.withLock {
            scope.coroutineContext.ensureActive()
            if (closed) throw OAuthReserveRejected(BusinessErrorCode.UNAVAILABLE, "OAuth attempt registry is closed.")
            if (entries.size >= capacity) {
                throw OAuthReserveRejected(BusinessErrorCode.BUSY, "OAuth attempt capacity is exhausted.")
            }
            if (entries.values.any { it.target == target }) {
                throw OAuthReserveRejected(BusinessErrorCode.OAUTH_BUSY, "This target is already authorizing.")
            }
            val ref = if (withRef) generateUniqueRef() else null
            Attempt(allocateOAuthAttemptId(), target, ref).also { attempt ->
                attempt.phaseDeadlineMs = phaseDeadlineMs
                entries[attempt.id] = attempt
                if (ref != null) activeRefs[ref] = attempt
            }
        }

    suspend fun waiting(attempt: Attempt): Boolean = mutex.withLock {
        if (!isCurrent(attempt) || attempt.phase != Phase.Preparing) return@withLock false
        attempt.phase = Phase.Waiting
        true
    }

    suspend fun attachWorker(attempt: Attempt, worker: Job): Boolean = mutex.withLock {
        if (!isCurrent(attempt) || attempt.phase != Phase.Preparing || attempt.worker != null) return@withLock false
        attempt.worker = worker
        true
    }

    suspend fun accept(attempt: Attempt): Boolean = accept(attempt, processingDeadlineMs = 0L)

    suspend fun accept(attempt: Attempt, processingDeadlineMs: Long): Boolean = mutex.withLock {
        if (!isCurrent(attempt) || attempt.phase != Phase.Waiting) return@withLock false
        attempt.phase = Phase.Accepted
        if (processingDeadlineMs > 0L) attempt.phaseDeadlineMs = processingDeadlineMs
        true
    }

    suspend fun nextRevision(attempt: Attempt): Long = mutex.withLock {
        ++attempt.revision
    }

    suspend fun finish(attempt: Attempt, outcome: OAuthAttemptOutcome): Boolean = mutex.withLock {
        require(outcome == OAuthAttemptOutcome.Committed || outcome == OAuthAttemptOutcome.Failed ||
            outcome == OAuthAttemptOutcome.TimedOut) { "Invalid OAuth worker outcome." }
        if (!isCurrent(attempt) || attempt.phase == Phase.Cleaning) return@withLock false
        if (outcome == OAuthAttemptOutcome.Committed && attempt.phase != Phase.Accepted) return@withLock false
        if (outcome == OAuthAttemptOutcome.TimedOut && attempt.phase == Phase.Accepted) return@withLock false
        finishLocked(attempt, outcome)
        true
    }

    suspend fun settleAttempt(
        attempt: Attempt,
        outcome: OAuthAttemptOutcome,
        terminalState: OAuthAttemptState.Terminal,
        terminalAtMs: Long,
    ): Long? = mutex.withLock {
        if (!isCurrent(attempt)) return@withLock null
        if (attempt.terminalState != null) return@withLock null
        attempt.terminalState = terminalState
        attempt.terminalAtMs = terminalAtMs
        if (outcome == OAuthAttemptOutcome.Committed) attempt.commitConfirmed = true
        if (attempt.phase != Phase.Cleaning) {
            finishLocked(attempt, outcome)
        } else {
            attempt.terminal = outcome
        }
        ++attempt.revision
    }

    suspend fun markProcessingTimedOut(attempt: Attempt): Boolean = mutex.withLock {
        if (!isCurrent(attempt) || attempt.phase != Phase.Accepted) return@withLock false
        attempt.timedOutInProcessing = true
        true
    }

    suspend fun snapshotState(attempt: Attempt): AttemptSnapshot = mutex.withLock {
        AttemptSnapshot(
            phase = attempt.phase,
            terminal = attempt.terminal,
            cancelRequested = attempt.cancelRequested,
            timedOutInProcessing = attempt.timedOutInProcessing,
            commitConfirmed = attempt.commitConfirmed,
            terminalState = attempt.terminalState,
            phaseDeadlineMs = attempt.phaseDeadlineMs,
        )
    }

    suspend fun releasePending(attempt: Attempt): Boolean = mutex.withLock {
        if (!isCurrent(attempt) || (attempt.phase != Phase.Preparing && attempt.phase != Phase.Waiting)) {
            return@withLock false
        }
        finishLocked(attempt, OAuthAttemptOutcome.Released)
        true
    }

    suspend fun releasePendingByRef(ref: AttemptRef): Attempt? = mutex.withLock {
        val attempt = activeRefs[ref] ?: return@withLock null
        if (!isCurrent(attempt) || (attempt.phase != Phase.Preparing && attempt.phase != Phase.Waiting)) {
            return@withLock null
        }
        finishLocked(attempt, OAuthAttemptOutcome.Released)
        attempt
    }

    /** Explicit cancellation includes accepted work, but never changes a terminal result. */
    suspend fun cancel(id: Long): Attempt? = mutex.withLock {
        val attempt = entries[id] ?: return@withLock null
        if (attempt.phase == Phase.Cleaning) return@withLock null
        finishLocked(attempt, OAuthAttemptOutcome.Cancelled)
        attempt
    }

    suspend fun requestCancelByRef(ref: AttemptRef): CancelDecision? = mutex.withLock {
        val attempt = activeRefs[ref] ?: return@withLock null
        if (!isCurrent(attempt) || attempt.phase == Phase.Cleaning) return@withLock null
        if (attempt.phase == Phase.Preparing || attempt.phase == Phase.Waiting) {
            finishLocked(attempt, OAuthAttemptOutcome.Cancelled)
            CancelDecision(attempt, confirmedUncommitted = true)
        } else {
            if (attempt.cancelRequested) return@withLock null
            attempt.cancelRequested = true
            CancelDecision(attempt, confirmedUncommitted = false)
        }
    }

    suspend fun cancelTarget(target: OAuthTarget): List<Attempt> = mutex.withLock {
        entries.values.filter { it.target == target && it.phase != Phase.Cleaning }.onEach {
            finishLocked(it, OAuthAttemptOutcome.Cancelled)
        }
    }

    suspend fun requestCancelTarget(target: OAuthTarget): List<CancelDecision> = mutex.withLock {
        entries.values.filter { it.target == target && it.phase != Phase.Cleaning }.mapNotNull { attempt ->
            if (attempt.ref == null || attempt.phase == Phase.Preparing || attempt.phase == Phase.Waiting) {
                finishLocked(attempt, OAuthAttemptOutcome.Cancelled)
                CancelDecision(attempt, confirmedUncommitted = true)
            } else if (!attempt.cancelRequested) {
                attempt.cancelRequested = true
                CancelDecision(attempt, confirmedUncommitted = false)
            } else {
                null
            }
        }
    }

    suspend fun isTargetBusy(target: OAuthTarget): Boolean = mutex.withLock {
        entries.values.any { it.target == target }
    }

    fun isRefActive(ref: AttemptRef): Boolean = activeRefs.containsKey(ref)

    suspend fun explicitlyCancelled(attempt: Attempt): Boolean = mutex.withLock {
        attempt.terminal == OAuthAttemptOutcome.Cancelled || attempt.cancelRequested
    }

    suspend fun retire(attempt: Attempt) {
        mutex.withLock {
            if (isCurrent(attempt)) {
                attempt.result.complete(OAuthAttemptOutcome.BackendStopped)
                entries.remove(attempt.id)
                attempt.ref?.let { activeRefs.remove(it, attempt) }
                attempt.worker = null
            }
        }
    }

    suspend fun close() {
        mutex.withLock {
            closed = true
            entries.values.forEach { it.result.complete(OAuthAttemptOutcome.BackendStopped) }
            entries.clear()
            activeRefs.clear()
        }
    }

    private fun isCurrent(attempt: Attempt): Boolean = entries[attempt.id] === attempt

    private fun finishLocked(attempt: Attempt, outcome: OAuthAttemptOutcome) {
        attempt.phase = Phase.Cleaning
        attempt.terminal = outcome
        attempt.result.complete(outcome)
    }

    private fun generateUniqueRef(): AttemptRef {
        while (true) {
            val candidate = AttemptRef(randomOpaque128())
            if (!activeRefs.containsKey(candidate)) return candidate
        }
    }

    internal data class AttemptSnapshot(
        val phase: Phase,
        val terminal: OAuthAttemptOutcome?,
        val cancelRequested: Boolean,
        val timedOutInProcessing: Boolean,
        val commitConfirmed: Boolean,
        val terminalState: OAuthAttemptState.Terminal?,
        val phaseDeadlineMs: Long,
    )
}

private val opaqueRandom = SecureRandom()
private val opaqueEncoder = Base64.getUrlEncoder().withoutPadding()

internal fun randomOpaque128(): String {
    val bytes = ByteArray(16)
    opaqueRandom.nextBytes(bytes)
    return opaqueEncoder.encodeToString(bytes)
}

// Separate backend graphs may borrow the same process-local StreamService.
@OptIn(ExperimentalAtomicApi::class)
private val lastOAuthAttemptId = AtomicLong(0)

@OptIn(ExperimentalAtomicApi::class)
private fun allocateOAuthAttemptId(): Long {
    while (true) {
        val previous = lastOAuthAttemptId.load()
        check(previous < Long.MAX_VALUE) { "OAuth attempt identities are exhausted." }
        if (lastOAuthAttemptId.compareAndSet(previous, previous + 1)) return previous + 1
    }
}
