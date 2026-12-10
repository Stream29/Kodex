package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisConnectionStateAdapter
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val pubSubLogger = KotlinLogging.logger {}

/**
 * Event delivered to subscribers of [RedisPubSubBus].
 *
 * [Reconnected] acts as a dirty-bit signal instructing subscribers to reload canonical state
 * from Redis after a connection rebuild or reconnect.
 */
public sealed interface RedisPubSubEvent {
    public data class Message(public val payload: String) : RedisPubSubEvent
    public data object Reconnected : RedisPubSubEvent
}

/**
 * Abstraction over a single Pub/Sub connection for testability of [RedisPubSubBus] rebuild,
 * timeout, and reconnect semantics without a live Redis server.
 */
public interface RedisPubSubConnectionHandle {
    public val isOpen: Boolean
    public suspend fun subscribe(vararg channels: String)
    public suspend fun unsubscribe(vararg channels: String)
    public fun setCallbacks(
        onMessage: (channel: String, message: String) -> Unit,
        onReconnected: () -> Unit,
    )
    public fun closeAsync()
}

/**
 * Single-connection reference-counted Redis Pub/Sub bus scoped exclusively for `RedisTurnStore`.
 *
 * Guarantees:
 * - Netty callbacks only emit non-blocking signals (`trySend`); no blocking/suspending work runs on I/O threads.
 * - Subscribe-before-read: wire `SUBSCRIBE` confirmation completes before the caller's block executes.
 * - Bounded [wireConfirmTimeoutMs] (default `5s`) on first subscribe, last unsubscribe, and reconnect re-confirm.
 * - Generation-based connection rebuild and active subscription reinstall on timeout or wire failure.
 * - Dirty-bit reload semantics via [RedisPubSubEvent.Reconnected] on reconnect/rebuild.
 */
public class RedisPubSubBus internal constructor(
    private val openConnection: suspend () -> RedisPubSubConnectionHandle,
    private val wireConfirmTimeoutMs: Long = DEFAULT_WIRE_CONFIRM_TIMEOUT_MS,
) : AutoCloseable {
    public constructor(
        sharedClient: SharedRedisClient,
        wireConfirmTimeoutMs: Long = DEFAULT_WIRE_CONFIRM_TIMEOUT_MS,
    ) : this(
        openConnection = { LettucePubSubConnectionHandle(sharedClient.connectPubSubStrings()) },
        wireConfirmTimeoutMs = wireConfirmTimeoutMs,
    )

    init {
        require(wireConfirmTimeoutMs > 0L) { "wireConfirmTimeoutMs must be positive, got $wireConfirmTimeoutMs." }
    }

    private data class ManagedConnection(
        val generation: Long,
        val handle: RedisPubSubConnectionHandle,
    )

    private val closed = AtomicBoolean(false)
    private val mutex = Mutex()
    private val generationCounter = AtomicLong(0L)
    private val subscribersByChannel = ConcurrentHashMap<String, CopyOnWriteArraySet<Channel<RedisPubSubEvent>>>()
    private val reconnectSignals = Channel<Long>(capacity = Channel.CONFLATED)
    private val supervisorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeConnection: ManagedConnection? = null

    init {
        supervisorScope.launch {
            for (signaledGeneration in reconnectSignals) {
                if (closed.get()) break
                try {
                    handleReconnectSignal(signaledGeneration)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (!closed.get()) {
                        pubSubLogger.warn(e) { "RedisPubSubBus reconnect handling failed for gen=$signaledGeneration" }
                    }
                }
            }
        }
    }

    public val activeConnectionCount: Int
        get() = if (activeConnection?.handle?.isOpen == true) 1 else 0

    public val activeChannelCount: Int
        get() = subscribersByChannel.size

    public val activeSubscriberCount: Int
        get() = subscribersByChannel.values.sumOf { it.size }

    public val currentGeneration: Long
        get() = activeConnection?.generation ?: 0L

    /**
     * Subscribes to [channelName] (issuing Redis `SUBSCRIBE` only when refcount transitions 0 -> 1),
     * awaits wire confirmation before invoking [block], and unsubscribes on exit (1 -> 0).
     */
    public suspend fun <T> withSubscription(
        channelName: String,
        capacity: Int = 64,
        onBufferOverflow: BufferOverflow = BufferOverflow.DROP_OLDEST,
        block: suspend (ReceiveChannel<RedisPubSubEvent>) -> T,
    ): T {
        checkNotClosed()
        val localChannel = Channel<RedisPubSubEvent>(capacity = capacity, onBufferOverflow = onBufferOverflow)
        mutex.withLock {
            checkNotClosed()
            val managed = ensureConnectionLocked()
            val bucket = subscribersByChannel.computeIfAbsent(channelName) { CopyOnWriteArraySet() }
            val wasEmpty = bucket.isEmpty()
            bucket.add(localChannel)
            if (wasEmpty) {
                try {
                    withTimeout(wireConfirmTimeoutMs) {
                        managed.handle.subscribe(channelName)
                    }
                } catch (error: Throwable) {
                    withContext(NonCancellable) {
                        bucket.remove(localChannel)
                        localChannel.close()
                        if (bucket.isEmpty()) {
                            subscribersByChannel.remove(channelName, bucket)
                        }
                        if (error is TimeoutCancellationException || !managed.handle.isOpen) {
                            rebuildConnectionLocked(failedGeneration = managed.generation, notifyDirty = true)
                        } else if (bucket.isEmpty() && managed.handle.isOpen && !closed.get()) {
                            runCatching {
                                withTimeout(wireConfirmTimeoutMs) {
                                    managed.handle.unsubscribe(channelName)
                                }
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
                                    val managed = activeConnection
                                    if (managed != null && managed.handle.isOpen) {
                                        val unsubResult = runCatching {
                                            withTimeout(wireConfirmTimeoutMs) {
                                                managed.handle.unsubscribe(channelName)
                                            }
                                        }
                                        if (unsubResult.isFailure) {
                                            pubSubLogger.warn(unsubResult.exceptionOrNull()) {
                                                "RedisPubSubBus unsubscribe failed/timed out for $channelName; rebuilding"
                                            }
                                            rebuildConnectionLocked(
                                                failedGeneration = managed.generation,
                                                notifyDirty = true,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleReconnectSignal(signaledGeneration: Long) {
        mutex.withLock {
            if (closed.get()) return
            val managed = activeConnection ?: return
            if (managed.generation != signaledGeneration) return
            val channels = subscribersByChannel.keys.toTypedArray()
            if (channels.isNotEmpty()) {
                val reconfirmResult = runCatching {
                    withTimeout(wireConfirmTimeoutMs) {
                        managed.handle.subscribe(*channels)
                    }
                }
                if (reconfirmResult.isFailure) {
                    pubSubLogger.warn(reconfirmResult.exceptionOrNull()) {
                        "RedisPubSubBus reconnect re-confirm failed/timed out on gen=$signaledGeneration; rebuilding"
                    }
                    rebuildConnectionLocked(failedGeneration = signaledGeneration, notifyDirty = true)
                    return
                }
            }
            notifyAllSubscribersDirty()
        }
    }

    private suspend fun ensureConnectionLocked(): ManagedConnection {
        activeConnection?.takeIf { it.handle.isOpen }?.let { return it }
        return openAndInstallConnectionLocked()
    }

    private suspend fun rebuildConnectionLocked(
        failedGeneration: Long,
        notifyDirty: Boolean,
    ) {
        if (closed.get()) return
        val current = activeConnection
        if (current != null && current.generation != failedGeneration) {
            return
        }
        generationCounter.incrementAndGet() // Fence callbacks before closing the retired handle.
        activeConnection = null
        current?.handle?.let { old -> runCatching { old.closeAsync() } }
        if (subscribersByChannel.isEmpty()) return
        try {
            openAndInstallConnectionLocked()
            if (notifyDirty) {
                notifyAllSubscribersDirty()
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            pubSubLogger.warn(e) { "RedisPubSubBus rebuild failed; will retry on next subscription or signal" }
            if (notifyDirty) {
                notifyAllSubscribersDirty()
            }
        }
    }

    private suspend fun openAndInstallConnectionLocked(): ManagedConnection {
        val generation = generationCounter.incrementAndGet()
        val handle = withTimeout(wireConfirmTimeoutMs) { openConnection() }
        if (closed.get()) {
            runCatching { handle.closeAsync() }
            throw IllegalStateException("RedisPubSubBus is closed.")
        }
        // The new generation can receive messages while its subscriptions are being installed.
        fun acceptsCallbacks(): Boolean = !closed.get() && handle.isOpen && generationCounter.get() == generation

        // Netty callbacks ONLY emit non-blocking signals; never block or suspend on event-loop threads.
        handle.setCallbacks(
            onMessage = { channel, message ->
                val listeners = if (acceptsCallbacks()) subscribersByChannel[channel] else null
                if (listeners != null) {
                    val event = RedisPubSubEvent.Message(message)
                    for (listener in listeners) {
                        listener.trySend(event)
                    }
                }
            },
            onReconnected = {
                if (acceptsCallbacks()) {
                    reconnectSignals.trySend(generation)
                }
            },
        )
        val existingChannels = subscribersByChannel.keys.toTypedArray()
        if (existingChannels.isNotEmpty()) {
            try {
                withTimeout(wireConfirmTimeoutMs) {
                    handle.subscribe(*existingChannels)
                }
            } catch (error: Throwable) {
                runCatching { handle.closeAsync() }
                throw error
            }
        }
        val managed = ManagedConnection(generation = generation, handle = handle)
        activeConnection = managed
        return managed
    }

    private fun notifyAllSubscribersDirty() {
        for (bucket in subscribersByChannel.values) {
            for (listener in bucket) {
                listener.trySend(RedisPubSubEvent.Reconnected)
            }
        }
    }

    public override fun close() {
        if (!closed.compareAndSet(false, true)) return
        reconnectSignals.close()
        supervisorScope.cancel()
        val allBuckets = subscribersByChannel.values.toList()
        subscribersByChannel.clear()
        for (bucket in allBuckets) {
            for (channel in bucket) {
                channel.close()
            }
            bucket.clear()
        }
        val managed = activeConnection
        activeConnection = null
        if (managed != null) {
            runCatching { managed.handle.closeAsync() }
        }
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisPubSubBus is closed." }
    }

    public companion object {
        public const val DEFAULT_WIRE_CONFIRM_TIMEOUT_MS: Long = 5_000L
    }
}

private class LettucePubSubConnectionHandle(
    private val connection: StatefulRedisPubSubConnection<String, String>,
) : RedisPubSubConnectionHandle {
    @Volatile
    private var messageListener: RedisPubSubAdapter<String, String>? = null

    @Volatile
    private var stateListener: RedisConnectionStateAdapter? = null

    private val hasConnectedOnce = AtomicBoolean(false)

    override val isOpen: Boolean
        get() = connection.isOpen

    override suspend fun subscribe(vararg channels: String) {
        if (channels.isEmpty()) return
        connection.async().subscribe(*channels).awaitRedisCancellable()
    }

    override suspend fun unsubscribe(vararg channels: String) {
        if (channels.isEmpty()) return
        connection.async().unsubscribe(*channels).awaitRedisCancellable()
    }

    override fun setCallbacks(
        onMessage: (channel: String, message: String) -> Unit,
        onReconnected: () -> Unit,
    ) {
        val msgAdapter = object : RedisPubSubAdapter<String, String>() {
            override fun message(channel: String, message: String) {
                onMessage(channel, message)
            }
        }
        val connAdapter = object : RedisConnectionStateAdapter() {
            override fun onRedisConnected(connection: RedisChannelHandler<*, *>, socketAddress: SocketAddress) {
                // First connect happens during initial handshake; only subsequent connects are reconnects.
                if (!hasConnectedOnce.compareAndSet(false, true)) {
                    onReconnected()
                }
            }
        }
        messageListener = msgAdapter
        stateListener = connAdapter
        connection.addListener(msgAdapter)
        connection.addListener(connAdapter)
    }

    override fun closeAsync() {
        messageListener?.let { runCatching { connection.removeListener(it) } }
        stateListener?.let { runCatching { connection.removeListener(it) } }
        if (connection.isOpen) {
            runCatching { connection.closeAsync() }
        }
    }
}
