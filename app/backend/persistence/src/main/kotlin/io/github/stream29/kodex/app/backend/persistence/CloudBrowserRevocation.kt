package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

private val logger = KotlinLogging.logger {}

public fun authRevocationChannel(namespace: String): String = "kodex:auth:$namespace:revoked"

/** Called after the transaction returns. Redis failure cannot undo a committed revocation. */
public suspend fun authRevocationPublisher(redis: SharedRedisClient, namespace: String): () -> Unit {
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

public suspend fun listenForAuthRevocations(
    bus: RedisPubSubBus,
    namespace: String,
    onRevocation: (AuthRevocationScope) -> Unit,
) {
    while (currentCoroutineContext().isActive) {
        try {
            val subscriptionClosed = CompletableDeferred<Unit>()
            bus.withSubscription(
                channelName = authRevocationChannel(namespace),
                onEvent = { event -> onRevocation(authRevocationScope(event)) },
                onClose = { subscriptionClosed.complete(Unit) },
            ) {
                onRevocation(AuthRevocationScope.All)
                subscriptionClosed.await()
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

private fun authRevocationScope(event: RedisPubSubEvent): AuthRevocationScope =
    if (event is RedisPubSubEvent.Message && event.payload == "cli") {
        AuthRevocationScope.AgentCli
    } else {
        AuthRevocationScope.All
    }
