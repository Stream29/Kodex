package io.github.stream29.kodex.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.credentialFailure
import java.util.concurrent.atomic.AtomicReference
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

public enum class AuthRevocationScope {
    AgentCli,
    All,
}

/** Slow SSE readers and Redis reconnects must never stall the daemon recheck deadline. */
public suspend fun monitorAuthRevocations(
    listen: suspend (onRevocation: (AuthRevocationScope) -> Unit, wakeSockets: () -> Unit) -> Unit,
    authReverifyIntervalMs: Long,
    reverifyConnections: suspend () -> Unit,
    reverifySubscriptions: suspend (AuthRevocationScope) -> Unit,
): Unit = coroutineScope {
    val sockets = Channel<Unit>(Channel.CONFLATED)
    val subscriptions = Channel<Unit>(Channel.CONFLATED)
    val pendingSubscriptions = AtomicReference<AuthRevocationScope?>(null)
    val interval = authReverifyIntervalMs.milliseconds
    // The deadline includes the verification itself, not just the time until its next start.
    val verificationBudget = 3.seconds
    launch {
        sockets.recheckEvery(interval.coerceAtMost(5.seconds - verificationBudget)) {
            withTimeout(verificationBudget) { reverifyConnections() }
        }
    }
    launch {
        subscriptions.recheckSubscriptionsEvery(
            fullInterval = interval.coerceAtMost(15.seconds - verificationBudget),
            pendingSubscriptions = pendingSubscriptions,
            verify = reverifySubscriptions,
        )
    }
    val wakeSockets: () -> Unit = { sockets.trySend(Unit) }
    listen(
        { scope ->
            if (scope == AuthRevocationScope.All) {
                wakeSockets()
            }
            pendingSubscriptions.updateAndGet { current ->
                if (current == AuthRevocationScope.All || scope == AuthRevocationScope.All) {
                    AuthRevocationScope.All
                } else {
                    AuthRevocationScope.AgentCli
                }
            }
            subscriptions.trySend(Unit)
        },
        wakeSockets,
    )
}

private suspend fun Channel<Unit>.recheckEvery(interval: Duration, verify: suspend () -> Unit) {
    val minBackoff = minOf(interval, 500.milliseconds)
    var remaining = interval
    while (currentCoroutineContext().isActive) {
        withTimeoutOrNull(remaining) { receive() }
        val started = TimeSource.Monotonic.markNow()
        var failed = false
        try {
            verify()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failed = true
            logger.warn(credentialFailure("Reverifying active credentials", failure)) {
                "Active credential verification failed; will retry."
            }
        }
        val elapsed = started.elapsedNow()
        remaining = if (!failed && elapsed < interval) {
            interval - elapsed
        } else {
            (interval - elapsed).coerceAtLeast(minBackoff)
        }
    }
}

private suspend fun Channel<Unit>.recheckSubscriptionsEvery(
    fullInterval: Duration,
    pendingSubscriptions: AtomicReference<AuthRevocationScope?>,
    verify: suspend (AuthRevocationScope) -> Unit,
) {
    val minBackoff = minOf(fullInterval, 500.milliseconds)
    var nextFullDeadline = TimeSource.Monotonic.markNow() + fullInterval
    while (currentCoroutineContext().isActive) {
        var timedOut = false
        val remaining = -nextFullDeadline.elapsedNow()
        if (remaining > Duration.ZERO && pendingSubscriptions.get() == null) {
            timedOut = withTimeoutOrNull(remaining) { receive() } == null
        }
        val dueForFull = timedOut || remaining <= Duration.ZERO || nextFullDeadline.hasPassedNow()
        val pending = pendingSubscriptions.getAndSet(null)
        val scope = if (dueForFull) AuthRevocationScope.All else pending ?: continue
        val started = TimeSource.Monotonic.markNow()
        var failed = false
        try {
            verify(scope)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failed = true
            logger.warn(credentialFailure("Reverifying active credentials", failure)) {
                "Active credential verification failed; will retry."
            }
        }
        if (scope == AuthRevocationScope.All) {
            val elapsed = started.elapsedNow()
            nextFullDeadline = if (!failed && elapsed < fullInterval) {
                started + fullInterval
            } else {
                maxOf(started + fullInterval, TimeSource.Monotonic.markNow() + minBackoff)
            }
        }
    }
}
