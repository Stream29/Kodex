package io.github.stream29.kodex.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.credentialFailure
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private val logger = KotlinLogging.logger {}

/** Slow SSE readers and Redis reconnects must never stall the daemon recheck deadline. */
public suspend fun monitorAuthRevocations(
    listen: suspend (suspend () -> Unit) -> Unit,
    authReverifyIntervalMs: Long,
    reverifyConnections: suspend () -> Unit,
    reverifySubscriptions: suspend () -> Unit,
): Unit = coroutineScope {
    val sockets = Channel<Unit>(Channel.CONFLATED)
    val subscriptions = Channel<Unit>(Channel.CONFLATED)
    val interval = authReverifyIntervalMs.milliseconds
    // The deadline includes the verification itself, not just the time until its next start.
    val verificationBudget = 3.seconds
    launch {
        sockets.recheckEvery(interval.coerceAtMost(5.seconds - verificationBudget)) {
            withTimeout(verificationBudget) { reverifyConnections() }
        }
    }
    launch { subscriptions.recheckEvery(interval.coerceAtMost(15.seconds - verificationBudget), reverifySubscriptions) }
    listen {
        sockets.trySend(Unit)
        subscriptions.trySend(Unit)
    }
}

private suspend fun Channel<Unit>.recheckEvery(interval: Duration, verify: suspend () -> Unit) {
    var remaining = interval
    while (currentCoroutineContext().isActive) {
        withTimeoutOrNull(remaining) { receive() }
        val started = TimeSource.Monotonic.markNow()
        try {
            verify()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn(credentialFailure("Reverifying active credentials", failure)) {
                "Active credential verification failed; will retry."
            }
        }
        remaining = interval - started.elapsedNow()
    }
}
