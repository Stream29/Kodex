package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisConnectionStateAdapter
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
 * Single-connection reference-counted Redis Pub/Sub bus owned by [SharedRedisClient].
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
) {
    internal constructor(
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

    private class Subscriber(
        private val onEvent: (RedisPubSubEvent) -> Unit,
        private val onClose: () -> Unit,
    ) {
        private val closed = AtomicBoolean(false)

        fun deliver(event: RedisPubSubEvent) {
            if (closed.get()) return
            try {
                onEvent(event)
            } catch (error: Exception) {
                pubSubLogger.warn(error) { "RedisPubSubBus subscriber onEvent callback failed." }
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                onClose()
            } catch (error: Exception) {
                pubSubLogger.warn(error) { "RedisPubSubBus subscriber onClose callback failed." }
            }
        }
    }

    private val closed = AtomicBoolean(false)
    private val mutex = Mutex()
    private val generationCounter = AtomicLong(0L)
    private val subscribersByChannel = ConcurrentHashMap<String, CopyOnWriteArraySet<Subscriber>>()
    private val reconnectSignals = Channel<Long>(capacity = Channel.CONFLATED)
    private val supervisor = SupervisorJob()
    private val supervisorScope = CoroutineScope(supervisor + Dispatchers.IO)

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
     *
     * [onEvent] and [onClose] may execute synchronously on Netty event-loop or shutdown threads and
     * must remain strictly non-blocking. Completing [until] closes this subscription's callback
     * stream once without affecting other subscribers.
     */
    public suspend fun <T> withSubscription(
        channelName: String,
        onEvent: (RedisPubSubEvent) -> Unit,
        onClose: () -> Unit = {},
        until: Job? = null,
        block: suspend () -> T,
    ): T {
        checkNotClosed()
        val subscriber = Subscriber(onEvent = onEvent, onClose = onClose)
        val stop = until?.invokeOnCompletion { subscriber.close() }
        return try {
            // Keep wire operations off the collector's dispatcher. Synchronous client shutdown
            // can then wait for the mutex even when called from a single-threaded owner.
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    checkNotClosed()
                    val managed = ensureConnectionLocked()
                    val bucket = subscribersByChannel.computeIfAbsent(channelName) { CopyOnWriteArraySet() }
                    bucket.add(subscriber)
                    if (bucket.size == 1) {
                        try {
                            withTimeout(wireConfirmTimeoutMs) { managed.handle.subscribe(channelName) }
                        } catch (error: Throwable) {
                            subscribersByChannel.remove(channelName, bucket)
                            withContext(NonCancellable) {
                                if (error is TimeoutCancellationException || !managed.handle.isOpen) {
                                    rebuildConnectionLocked(managed.generation)
                                } else {
                                    unsubscribeLocked(channelName)
                                }
                            }
                            throw error
                        }
                    }
                }
            }
            checkNotClosed()
            block()
        } finally {
            stop?.dispose()
            subscriber.close()
            if (!closed.get()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    mutex.withLock {
                        val bucket = subscribersByChannel[channelName]
                        if (bucket != null && bucket.remove(subscriber) && bucket.isEmpty()) {
                            subscribersByChannel.remove(channelName, bucket)
                            unsubscribeLocked(channelName)
                        }
                    }
                }
            }
        }
    }

    /**
     * Subscribes to [channelName] (issuing Redis `SUBSCRIBE` only when refcount transitions 0 -> 1),
     * awaits wire confirmation before invoking [block], and unsubscribes on exit (1 -> 0).
     * Completing [until] ends this local receive channel without affecting other subscribers.
     */
    public suspend fun <T> withSubscription(
        channelName: String,
        capacity: Int = 64,
        onBufferOverflow: BufferOverflow = BufferOverflow.DROP_OLDEST,
        until: Job? = null,
        block: suspend (ReceiveChannel<RedisPubSubEvent>) -> T,
    ): T {
        val localChannel = Channel<RedisPubSubEvent>(capacity = capacity, onBufferOverflow = onBufferOverflow)
        return withSubscription(
            channelName = channelName,
            onEvent = { localChannel.trySend(it) },
            onClose = { localChannel.close() },
            until = until,
        ) {
            block(localChannel)
        }
    }

    private suspend fun unsubscribeLocked(channelName: String) {
        val managed = activeConnection ?: return
        if (closed.get()) return
        try {
            withTimeout(wireConfirmTimeoutMs) { managed.handle.unsubscribe(channelName) }
        } catch (error: Exception) {
            pubSubLogger.warn(error) { "RedisPubSubBus unsubscribe failed for $channelName; rebuilding" }
            rebuildConnectionLocked(managed.generation)
        }
    }

    private suspend fun handleReconnectSignal(signaledGeneration: Long) {
        mutex.withLock {
            if (closed.get()) return
            val managed = activeConnection
            if (managed == null) {
                if (generationCounter.get() == signaledGeneration) rebuildConnectionLocked(signaledGeneration)
                return
            }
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
                    rebuildConnectionLocked(signaledGeneration)
                    return
                }
            }
            notifyAllSubscribersDirty()
        }
    }

    private suspend fun ensureConnectionLocked(): ManagedConnection {
        val current = activeConnection
        if (current != null && current.handle.isOpen) return current
        retireConnectionLocked()
        return openAndInstallConnectionLocked()
    }

    private fun retireConnectionLocked() {
        val current = activeConnection
        generationCounter.incrementAndGet() // Fence callbacks before closing the retired handle.
        activeConnection = null
        current?.handle?.closeAsync()
    }

    private suspend fun rebuildConnectionLocked(failedGeneration: Long) {
        if (closed.get() || generationCounter.get() != failedGeneration) return
        retireConnectionLocked()
        if (subscribersByChannel.isEmpty()) return
        try {
            openAndInstallConnectionLocked()
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            pubSubLogger.warn(e) { "RedisPubSubBus rebuild failed; retrying active subscriptions" }
        }
    }

    private suspend fun openAndInstallConnectionLocked(): ManagedConnection {
        val generation = generationCounter.incrementAndGet()
        var opened: RedisPubSubConnectionHandle? = null
        try {
            // Retain the handle even if the timeout wins after acquisition but before return.
            withTimeout(wireConfirmTimeoutMs) { opened = openConnection() }
            checkNotClosed()
            val handle = checkNotNull(opened)
            installCallbacks(handle, generation)
            val existingChannels = subscribersByChannel.keys.toTypedArray()
            if (existingChannels.isNotEmpty()) {
                withTimeout(wireConfirmTimeoutMs) { handle.subscribe(*existingChannels) }
            }
            checkNotClosed()
            val managed = ManagedConnection(generation, handle)
            activeConnection = managed
            if (existingChannels.isNotEmpty()) notifyAllSubscribersDirty()
            return managed
        } catch (error: Throwable) {
            opened?.closeAsync()
            // A new subscriber can be cancelled during a rebuild. The established subscribers
            // still need their wire subscriptions restored even if no new requests arrive.
            if (subscribersByChannel.isNotEmpty() && !closed.get()) {
                supervisorScope.launch {
                    delay(1_000)
                    if (generation == generationCounter.get()) reconnectSignals.trySend(generation)
                }
            }
            throw error
        }
    }

    private fun installCallbacks(handle: RedisPubSubConnectionHandle, generation: Long) {
        // The new generation can receive messages while its subscriptions are being installed.
        fun acceptsCallbacks(): Boolean = !closed.get() && handle.isOpen && generationCounter.get() == generation

        // Netty callbacks ONLY emit non-blocking signals; never block or suspend on event-loop threads.
        handle.setCallbacks(
            onMessage = { channel, message ->
                val listeners = if (acceptsCallbacks()) subscribersByChannel[channel] else null
                if (listeners != null) {
                    val event = RedisPubSubEvent.Message(message)
                    for (listener in listeners) {
                        listener.deliver(event)
                    }
                }
            },
            onReconnected = {
                if (acceptsCallbacks()) {
                    reconnectSignals.trySend(generation)
                }
            },
        )
    }

    private fun notifyAllSubscribersDirty() {
        for (bucket in subscribersByChannel.values) {
            for (listener in bucket) {
                listener.deliver(RedisPubSubEvent.Reconnected)
            }
        }
    }

    internal fun close() {
        if (!closed.compareAndSet(false, true)) return
        reconnectSignals.close()
        runBlocking {
            supervisor.cancelAndJoin()
            mutex.withLock {
                for (bucket in subscribersByChannel.values) {
                    for (subscriber in bucket) subscriber.close()
                }
                subscribersByChannel.clear()
                retireConnectionLocked()
            }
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
                // This listener was installed after connectPubSubAsync completed.
                onReconnected()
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
        // A disconnected connection may still have a live reconnect watchdog.
        connection.closeAsync()
    }
}
