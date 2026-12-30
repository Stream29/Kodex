package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentruntime.contract.observeTurnWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Cooperative cancellation signal raised when a valid preempting control wins a local sampling gate. */
internal class SamplingPreemptedCancellation(message: String) : CancellationException(message)

internal fun Throwable.hasSamplingPreemptedCancellation(): Boolean {
    var cursor: Throwable? = this
    var depth = 0
    while (cursor != null && depth < 16) {
        if (cursor is SamplingPreemptedCancellation) return true
        cursor = cursor.cause
        depth++
    }
    return false
}

/**
 * Single-winner gate serializing local preemption against closed-batch commit for Responses and
 * Gemini sampling operations. Never used to cancel an in-flight ACP prompt coroutine locally.
 */
internal class SamplingPreemptionGate(private val label: String) {
    private enum class PreemptionWinner {
        Preempted,
        Committing,
    }

    private val gateLock = Any()
    private var winner: PreemptionWinner? = null
    private var cancellableWork: Job? = null

    val isPreempted: Boolean
        get() = synchronized(gateLock) { winner == PreemptionWinner.Preempted }

    val hasWinner: Boolean
        get() = synchronized(gateLock) { winner != null }

    fun tryWinCommit(): Boolean = synchronized(gateLock) {
        if (winner != null) {
            false
        } else {
            winner = PreemptionWinner.Committing
            true
        }
    }

    fun tryPreempt(): Job? = synchronized(gateLock) {
        if (winner != null) {
            null
        } else {
            winner = PreemptionWinner.Preempted
            cancellableWork
        }
    }

    suspend fun <T> runPreemptable(block: suspend () -> T): T {
        if (isPreempted) throw SamplingPreemptedCancellation("$label sampling preempted.")
        return coroutineScope {
            val child = async { block() }
            var cancelImmediately = false
            synchronized(gateLock) {
                if (winner == PreemptionWinner.Preempted) {
                    cancelImmediately = true
                } else {
                    cancellableWork = child
                }
            }
            if (cancelImmediately) child.cancel(SamplingPreemptedCancellation("$label sampling preempted."))
            try {
                child.await()
            } finally {
                synchronized(gateLock) {
                    if (cancellableWork === child) cancellableWork = null
                }
            }
        }
    }
}

/**
 * Runs [block] under a single-winner [SamplingPreemptionGate] driven by [host]'s preemption signal.
 * The observer starts undispatched so controls arriving immediately after the initial check are
 * not missed, and exits as soon as either preemption or commit wins.
 */
internal suspend fun <T> withSamplingPreemptionGate(
    host: RequestControl,
    label: String,
    observeWork: Boolean = true,
    beforePreemptCheck: suspend () -> Unit = {},
    onInitialPreempted: suspend () -> T,
    block: suspend (SamplingPreemptionGate) -> T,
): T {
    beforePreemptCheck()
    if (host.hasValidPreemptingControl()) return onInitialPreempted()
    return coroutineScope {
        val gate = SamplingPreemptionGate(label)
        val preemptingObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            host.observePreemptingControl().first {
                if (gate.hasWinner) return@first true
                val valid = try {
                    beforePreemptCheck()
                    host.hasValidPreemptingControl()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@first false
                }
                if (!valid) return@first false
                val jobToCancel = gate.tryPreempt()
                jobToCancel?.cancel(SamplingPreemptedCancellation("$label sampling preempted."))
                true
            }
        }
        val inFlight = async {
            if (observeWork) observeTurnWork { block(gate) } else block(gate)
        }
        try {
            inFlight.await()
        } finally {
            withContext(NonCancellable) { preemptingObserver.cancelAndJoin() }
        }
    }
}
