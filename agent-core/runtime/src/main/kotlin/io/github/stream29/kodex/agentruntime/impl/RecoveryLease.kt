package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentturn.contract.TurnLease
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private class RecoveryProgress(val source: TimeSource) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecoveryProgress>
    @Volatile var last = source.markNow()
}

internal suspend fun recoveryProgress() {
    val context = currentCoroutineContext()
    context.ensureActive()
    context[RecoveryProgress]?.let { it.last = it.source.markNow() }
}

/** One storage round trip may span several lease periods. Never let a hung read or renewer
 * keep an abandoned turn alive. This does not time out a command or its registered wait. */
internal suspend fun <T> withRecoveryLease(
    lease: TurnLease,
    timeSource: TimeSource,
    renew: suspend () -> TurnLease,
    work: suspend (stop: suspend () -> Unit) -> T,
): T = coroutineScope {
    val progress = RecoveryProgress(timeSource)
    val owner = currentCoroutineContext().job
    val heartbeat = launch(Dispatchers.IO) {
        var ttl = lease.ttlMs
        try {
            while (isActive) {
                delay((ttl / 3).coerceAtLeast(1L))
                ttl = renew().ttlMs
            }
        } catch (failure: Exception) {
            if (isActive) owner.cancel(TurnOwnershipLost().apply { initCause(failure) })
        }
    }
    val deadline = launch(Dispatchers.Default) {
        while (isActive) {
            val remaining = 60.seconds - progress.last.elapsedNow()
            if (remaining.isPositive()) delay(remaining.inWholeMilliseconds.coerceAtLeast(1L))
            else {
                owner.cancel(CancellationException("No progress during turn settlement for 60 seconds."))
                break
            }
        }
    }
    suspend fun stop() {
        heartbeat.cancelAndJoin()
        deadline.cancelAndJoin()
    }
    try {
        withContext(progress) { work(::stop) }
    } finally {
        withContext(NonCancellable) { stop() }
    }
}
