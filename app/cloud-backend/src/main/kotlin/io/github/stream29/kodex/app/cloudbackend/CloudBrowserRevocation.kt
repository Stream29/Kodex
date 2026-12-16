package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.rpc.server.credentialFailure
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

internal fun authRevocationChannel(namespace: String): String = "kodex:auth:$namespace:revoked"

/** Called after the transaction returns. Redis failure cannot undo a committed revocation. */
internal suspend fun authRevocationPublisher(redis: SharedRedisClient, namespace: String): () -> Unit {
    val commands = redis.connectStrings().async()
    val channel = authRevocationChannel(namespace)
    fun report(failure: Throwable) {
        logger.warn(credentialFailure("Publishing auth revocation", failure)) {
            "Revocation committed; other replicas will reverify on their next scheduled check."
        }
    }
    return {
        try {
            commands.publish(channel, "1").whenComplete { _, failure -> if (failure != null) report(failure) }
        } catch (failure: Exception) {
            report(failure)
        }
    }
}

internal suspend fun listenForAuthRevocations(bus: RedisPubSubBus, namespace: String, reverify: suspend () -> Unit) {
    while (currentCoroutineContext().isActive) {
        try {
            bus.withSubscription(authRevocationChannel(namespace), capacity = 1) { events ->
                reverify()
                // Messages and reconnects both invalidate the entire local snapshot.
                for (event in events) reverify()
            }
            return
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn(credentialFailure("Listening for auth revocations", failure)) {
                "Auth revocation subscription interrupted; periodic verification remains active."
            }
            delay(1.seconds)
        }
    }
}

/** Slow SSE readers and Redis reconnects must never stall the daemon recheck deadline. */
internal suspend fun monitorCloudAuthRevocations(
    bus: RedisPubSubBus,
    namespace: String,
    authReverifyIntervalMs: Long,
    reverifyConnections: suspend () -> Unit,
    reverifySubscriptions: suspend () -> Unit,
) = coroutineScope {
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
    listenForAuthRevocations(bus, namespace) {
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
