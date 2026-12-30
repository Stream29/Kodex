package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.validUserId
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

private val logger = KotlinLogging.logger {}

public fun authRevocationChannel(namespace: String): String = "kodex:auth:$namespace:revoked"

private suspend fun authHintPublisher(
    redis: SharedRedisClient,
    namespace: String,
    operation: String,
): (String) -> Unit {
    val commands = redis.connectStrings().async()
    val channel = authRevocationChannel(namespace)
    fun report(failure: Throwable) {
        logger.warn(credentialFailure(operation, failure)) {
            "Revocation committed; other replicas will reverify on their next scheduled check."
        }
    }
    return { payload ->
        try {
            commands.publish(channel, payload).whenComplete { _, failure -> if (failure != null) report(failure) }
        } catch (failure: Exception) {
            report(failure)
        }
    }
}

/** Called after the transaction returns. Redis failure cannot undo a committed revocation. */
public suspend fun authRevocationPublisher(redis: SharedRedisClient, namespace: String): (UserId) -> Unit {
    val publish = authHintPublisher(redis, namespace, "Publishing auth revocation")
    return { user -> publish("user:${user.value}") }
}

/** Publishes an `all` revocation hint so every replica runs `AuthRevocationScope.All` including WS re-verification. */
public suspend fun authRevocationAllPublisher(redis: SharedRedisClient, namespace: String): () -> Unit {
    val publish = authHintPublisher(redis, namespace, "Publishing global auth revocation")
    return { publish("all") }
}

/** Publishes a `remove:<id>` hint so every replica wakes WS checks and reverifies only that user's SSE groups. */
public suspend fun authRemovalPublisher(redis: SharedRedisClient, namespace: String): (UserId) -> Unit {
    val publish = authHintPublisher(redis, namespace, "Publishing user removal revocation")
    return { user -> publish("remove:${user.value}") }
}

public suspend fun listenForAuthRevocations(
    bus: RedisPubSubBus,
    namespace: String,
    onRevocation: (AuthRevocationScope) -> Unit,
    wakeSockets: () -> Unit,
    reverifyUser: suspend (UserId) -> Unit,
) {
    val channel = authRevocationChannel(namespace)
    while (currentCoroutineContext().isActive) {
        try {
            val users = Channel<UserId>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            bus.withSubscription(
                channelName = channel,
                onEvent = { event -> dispatchAuthRevocation(event, onRevocation, wakeSockets) { users.trySend(it) } },
                onClose = { users.close() },
            ) {
                onRevocation(AuthRevocationScope.All)
                for (user in users) {
                    reverifyUser(user)
                }
            }
            currentCoroutineContext().ensureActive()
            delay(1.seconds)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn(credentialFailure("Listening for auth revocations", failure)) {
                "Auth revocation subscription interrupted; periodic verification remains active."
            }
            delay(1.seconds)
        }
    }
}

private fun dispatchAuthRevocation(
    event: RedisPubSubEvent,
    onRevocation: (AuthRevocationScope) -> Unit,
    wakeSockets: () -> Unit,
    onUser: (UserId) -> Unit,
) {
    val payload = (event as? RedisPubSubEvent.Message)?.payload
    when {
        payload == null -> onRevocation(AuthRevocationScope.All)
        payload == "cli" -> onRevocation(AuthRevocationScope.AgentCli)
        else -> {
            val isRemoval = payload.startsWith("remove:")
            val rawUser = when {
                isRemoval -> payload.removePrefix("remove:")
                payload.startsWith("user:") -> payload.removePrefix("user:")
                else -> null
            }
            if (rawUser != null && validUserId(rawUser)) {
                if (isRemoval) wakeSockets()
                onUser(UserId(rawUser))
            } else {
                onRevocation(AuthRevocationScope.All)
            }
        }
    }
}
