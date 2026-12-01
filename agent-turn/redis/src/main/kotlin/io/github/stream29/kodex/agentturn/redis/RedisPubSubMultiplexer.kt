package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.utils.stream.redis.SharedRedisClient
import io.github.stream29.kodex.utils.stream.redis.awaitRedisCancellable
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

internal interface MultiplexedRedisTurnStore {
    val activePubSubConnectionCount: Int
    val activeSubscribedChannelCount: Int
    val activeLocalSubscriberCount: Int
}

/**
 * Multiplexes all local coroutine Pub/Sub listeners onto a single shared Lettuce
 * [StatefulRedisPubSubConnection], reference-counting Redis `SUBSCRIBE` and `UNSUBSCRIBE`
 * commands per channel name.
 */
internal class RedisPubSubMultiplexer(
    private val sharedClient: SharedRedisClient,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val mutex = Mutex()
    private val subscribersByChannel = ConcurrentHashMap<String, CopyOnWriteArraySet<Channel<String>>>()

    @Volatile
    private var pubSubConnection: StatefulRedisPubSubConnection<String, String>? = null

    private val pubSubListener = object : RedisPubSubAdapter<String, String>() {
        override fun message(channel: String, message: String) {
            val listeners = subscribersByChannel[channel] ?: return
            for (listener in listeners) {
                listener.trySend(message)
            }
        }
    }

    val activeConnectionCount: Int
        get() = if (pubSubConnection?.isOpen == true) 1 else 0

    val activeChannelCount: Int
        get() = subscribersByChannel.size

    val activeSubscriberCount: Int
        get() = subscribersByChannel.values.sumOf { it.size }

    suspend fun <T> withSubscription(
        channelName: String,
        capacity: Int = 64,
        onBufferOverflow: BufferOverflow = BufferOverflow.DROP_OLDEST,
        block: suspend (ReceiveChannel<String>) -> T,
    ): T {
        checkNotClosed()
        val localChannel = Channel<String>(capacity = capacity, onBufferOverflow = onBufferOverflow)
        mutex.withLock {
            checkNotClosed()
            val conn = ensureConnectionLocked()
            val bucket = subscribersByChannel.computeIfAbsent(channelName) { CopyOnWriteArraySet() }
            val wasEmpty = bucket.isEmpty()
            bucket.add(localChannel)
            if (wasEmpty) {
                try {
                    conn.async().subscribe(channelName).awaitRedisCancellable()
                } catch (error: Throwable) {
                    withContext(NonCancellable) {
                        bucket.remove(localChannel)
                        localChannel.close()
                        if (bucket.isEmpty()) {
                            subscribersByChannel.remove(channelName, bucket)
                            if (conn.isOpen && !closed.get()) {
                                runCatching { conn.async().unsubscribe(channelName).awaitRedisCancellable() }
                            }
                        }
                    }
                    throw error
                }
            }
        }

        return try {
            block(localChannel)
        } finally {
            localChannel.close()
            if (!closed.get()) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (!closed.get()) {
                            val bucket = subscribersByChannel[channelName]
                            if (bucket != null) {
                                bucket.remove(localChannel)
                                if (bucket.isEmpty()) {
                                    subscribersByChannel.remove(channelName, bucket)
                                    val conn = pubSubConnection
                                    if (conn != null && conn.isOpen) {
                                        runCatching { conn.async().unsubscribe(channelName).awaitRedisCancellable() }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureConnectionLocked(): StatefulRedisPubSubConnection<String, String> {
        pubSubConnection?.takeIf { it.isOpen }?.let { return it }
        val fresh = sharedClient.connectPubSubStrings()
        if (closed.get()) {
            fresh.closeAsync()
            throw IllegalStateException("RedisTurnStore is closed.")
        }
        fresh.addListener(pubSubListener)
        val existingChannels = subscribersByChannel.keys.toTypedArray()
        if (existingChannels.isNotEmpty()) {
            try {
                fresh.async().subscribe(*existingChannels).awaitRedisCancellable()
            } catch (error: Throwable) {
                runCatching { fresh.removeListener(pubSubListener) }
                runCatching { fresh.closeAsync() }
                throw error
            }
        }
        pubSubConnection = fresh
        return fresh
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val allBuckets = subscribersByChannel.values.toList()
        subscribersByChannel.clear()
        for (bucket in allBuckets) {
            for (channel in bucket) {
                channel.close()
            }
            bucket.clear()
        }
        val conn = pubSubConnection
        pubSubConnection = null
        if (conn != null) {
            runCatching { conn.removeListener(pubSubListener) }
            if (conn.isOpen) {
                runCatching { conn.closeAsync() }
            }
        }
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisTurnStore is closed." }
    }
}
