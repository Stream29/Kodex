package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.pubsub.RedisPubSubAdapter
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Catalog invalidation signals, not catalog data. Production shares a Redis client across storage
 * components. With no client, signals stay within this instance for legacy repository callers.
 */
public class SessionGroupNonces(private val redis: SharedRedisClient? = null) : SessionCatalogNotifier {
    private val localRevision = if (redis == null) MutableStateFlow(0L) else null

    /** Call after the catalog mutation commits. Redis Pub/Sub does not persist the signal. */
    public override suspend fun publishChange() {
        if (redis == null) {
            checkNotNull(localRevision).update { it + 1 }
            return
        }
        withTimeoutOrNull(WIRE_CONFIRM_TIMEOUT_MS) {
            val connection = redis.connectStrings()
            try {
                connection.async().publish(SessionCatalogNotifier.Channel, "").awaitRedisCancellable()
            } finally {
                connection.closeAsync()
            }
        } ?: throw RedisCommandTimeoutException("Timed out publishing catalog invalidation.")
    }

    /**
     * Reload the authoritative snapshot on each signal and suppress equal snapshots downstream.
     * Each Redis collector gets an initial signal only after subscribing and another after
     * resubscribing, so the reload also covers writes missed while disconnected.
     */
    public override fun subscribeChanges(): Flow<Unit> {
        val client = redis ?: return checkNotNull(localRevision).transform { emit(Unit) }
        return callbackFlow {
            val connection = client.connectPubSubStrings()
            val listener = object : RedisPubSubAdapter<String, String>() {
                override fun subscribed(channel: String, count: Long) {
                    // Lettuce automatically resubscribes; Redis's ACK is the read barrier both times.
                    if (channel == SessionCatalogNotifier.Channel) trySend(Unit)
                }

                override fun message(channel: String, message: String) {
                    if (channel == SessionCatalogNotifier.Channel) trySend(Unit)
                }
            }
            try {
                connection.addListener(listener)
                withTimeoutOrNull(WIRE_CONFIRM_TIMEOUT_MS) {
                    connection.async().subscribe(SessionCatalogNotifier.Channel).awaitRedisCancellable()
                    true
                } ?: throw RedisCommandTimeoutException("Timed out subscribing to catalog invalidations.")
                awaitClose()
            } finally {
                connection.removeListener(listener)
                connection.closeAsync()
            }
        }.buffer(Channel.CONFLATED).retryWhen { cause, attempt ->
            // Lettuce handles an established subscription's reconnect; retry transient setup failures.
            if (client.isClosed || (cause !is RedisConnectionException && cause !is RedisCommandTimeoutException)) {
                false
            } else {
                delay(minOf(attempt + 1, 5) * 1_000)
                true
            }
        }
    }

}

private const val WIRE_CONFIRM_TIMEOUT_MS = 5_000L
