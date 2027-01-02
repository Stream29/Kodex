package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.RedisConnectionStateAdapter
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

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
 * Each channel confirms independently before first read. A lost connection is replaced,
 * never reused for confirmations; established readers reload on [RedisPubSubEvent.Reconnected].
 * [wireConfirmTimeoutMs] bounds each open or wire command, not the caller's entire wait.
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

    private class ManagedConnection(val generation: Long, val handle: RedisPubSubConnectionHandle) {
        val invalid = AtomicBoolean(false)
        var retryAfterFailure = false

        fun usable(): Boolean = handle.isOpen && !invalid.get()

        fun retire() {
            invalid.set(true)
            runCatching { handle.closeAsync() }.onFailure {
                pubSubLogger.warn(it) { "RedisPubSubBus failed to close generation $generation." }
            }
        }
    }

    private class Subscriber(
        private val onEvent: (RedisPubSubEvent) -> Unit,
        private val onClose: () -> Unit,
        private val onDisconnected: (() -> Unit)? = null,
    ) {
        private val closed = AtomicBoolean(false)
        private val lifecycleLock = Any()
        // Monotonic per-connection-generation order:
        // generation * 2L     -> confirmed / reconnected on `generation`
        // generation * 2L + 1 -> disconnected from `generation`
        private var appliedLifecycleOrder = 0L
        private var pendingLifecycleOrder = 0L
        private var currentlyConfirmed = false
        private var drainingLifecycle = false
        var admitted = false
        var confirmedGeneration = 0L
        var failure: Throwable? = null

        val hasDisconnectCallback: Boolean
            get() = onDisconnected != null

        fun markAdmitted(generation: Long) {
            admitted = true
            confirmedGeneration = generation
            val order = confirmedOrder(generation)
            synchronized(lifecycleLock) {
                if (order > appliedLifecycleOrder) {
                    appliedLifecycleOrder = order
                    currentlyConfirmed = true
                }
            }
        }

        fun deliverMessage(event: RedisPubSubEvent.Message) {
            if (closed.get()) return
            try {
                onEvent(event)
            } catch (error: Exception) {
                pubSubLogger.warn(error) { "RedisPubSubBus subscriber onEvent callback failed." }
            }
        }

        fun deliverReconnected(generation: Long) {
            if (closed.get()) return
            enqueueLifecycle(confirmedOrder(generation))
        }

        fun deliverDisconnected(generation: Long) {
            if (onDisconnected == null || closed.get()) return
            enqueueLifecycle(disconnectedOrder(generation))
        }

        private fun enqueueLifecycle(order: Long) {
            val shouldDrain = synchronized(lifecycleLock) {
                if (closed.get() || order <= appliedLifecycleOrder || order <= pendingLifecycleOrder) {
                    return
                }
                pendingLifecycleOrder = order
                if (drainingLifecycle) {
                    false
                } else {
                    drainingLifecycle = true
                    true
                }
            }
            if (!shouldDrain) return
            try {
                while (true) {
                    val action = synchronized(lifecycleLock) {
                        val nextOrder = pendingLifecycleOrder
                        if (closed.get() || nextOrder <= appliedLifecycleOrder) {
                            pendingLifecycleOrder = 0L
                            drainingLifecycle = false
                            return
                        }
                        pendingLifecycleOrder = 0L
                        appliedLifecycleOrder = nextOrder
                        val isDisconnect = (nextOrder and 1L) != 0L
                        if (isDisconnect) {
                            if (currentlyConfirmed) {
                                currentlyConfirmed = false
                                LifecycleAction.Disconnected
                            } else {
                                LifecycleAction.Skip
                            }
                        } else {
                            currentlyConfirmed = true
                            LifecycleAction.Reconnected
                        }
                    }
                    when (action) {
                        LifecycleAction.Skip -> continue
                        LifecycleAction.Reconnected -> {
                            try {
                                onEvent(RedisPubSubEvent.Reconnected)
                            } catch (error: Exception) {
                                pubSubLogger.warn(error) { "RedisPubSubBus subscriber onEvent callback failed." }
                            }
                        }
                        LifecycleAction.Disconnected -> {
                            try {
                                onDisconnected?.invoke()
                            } catch (error: Exception) {
                                pubSubLogger.warn(error) { "RedisPubSubBus subscriber onDisconnected callback failed." }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                synchronized(lifecycleLock) {
                    pendingLifecycleOrder = 0L
                    drainingLifecycle = false
                }
                throw error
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

        private enum class LifecycleAction { Skip, Reconnected, Disconnected }

        private companion object {
            fun confirmedOrder(generation: Long): Long = generation * 2L
            fun disconnectedOrder(generation: Long): Long = generation * 2L + 1L
        }
    }

    private enum class Phase { IDLE, SUBSCRIBING, READY, UNSUBSCRIBING }

    private class Slot(val name: String) {
        val members = CopyOnWriteArraySet<Subscriber>()
        var phase = Phase.IDLE
        // A waiter always rechecks membership and generation. This token also identifies
        // the in-flight command, so a late result cannot settle a newer transition.
        var changed = CompletableDeferred<Unit>()

        fun reset(next: Phase): CompletableDeferred<Unit> {
            phase = next
            val previous = changed
            changed = CompletableDeferred()
            return previous
        }

        fun failPending(error: Throwable) {
            members.removeIf { member ->
                if (!member.admitted) member.failure = error
                !member.admitted
            }
        }
    }

    private val lock = Any()
    private var closed = false
    private val slots = ConcurrentHashMap<String, Slot>()
    private val reconnectSignals = Channel<Unit>(Channel.CONFLATED)
    private val supervisor = SupervisorJob()
    private val supervisorScope = CoroutineScope(supervisor + Dispatchers.IO)

    @Volatile
    private var activeConnection: ManagedConnection? = null

    init {
        // This sole opener also retires the old watchdog before starting a new handshake.
        supervisorScope.launch {
            var generation = 0L
            for (signal in reconnectSignals) {
                var disconnectNotify = emptyList<Subscriber>()
                val retired = synchronized(lock) {
                    val current = activeConnection
                    if (closed || current?.usable() == true) return@synchronized null
                    if (current != null) {
                        current.invalid.set(true)
                        activeConnection = null
                        disconnectNotify = collectConfirmedDisconnectListenersLocked(current.generation)
                    }
                    current
                }
                if (retired != null) {
                    retired.retire()
                    resetSlots()
                    disconnectNotify.forEach { it.deliverDisconnected(retired.generation) }
                    if (retired.retryAfterFailure && slots.isNotEmpty()) delay(1_000)
                }
                if (synchronized(lock) { !closed && activeConnection == null && slots.isNotEmpty() }) {
                    openAndInstall(++generation)
                }
            }
        }
    }

    public val activeConnectionCount: Int
        get() = if (activeConnection?.usable() == true) 1 else 0

    public val activeChannelCount: Int
        get() = slots.values.count { it.members.isNotEmpty() }

    public val activeSubscriberCount: Int
        get() = slots.values.sumOf { it.members.size }

    public val currentGeneration: Long
        get() = activeConnection?.generation ?: 0L

    /**
     * Subscribes to [channelName] (issuing Redis `SUBSCRIBE` only when refcount transitions 0 -> 1),
     * awaits wire confirmation before invoking [block], and unsubscribes on exit (1 -> 0).
     *
     * [onEvent], [onDisconnected], and [onClose] may execute synchronously on Netty event-loop,
     * bus-supervisor, or shutdown threads and must remain strictly non-blocking. When provided,
     * [onDisconnected] fires once when an admitted connection generation is lost (before reconnect
     * completes); subsequent recovery delivers [RedisPubSubEvent.Reconnected] on [onEvent].
     * Completing [until] closes this subscription's callback stream once without affecting other
     * subscribers.
     */
    public suspend fun <T> withSubscription(
        channelName: String,
        onEvent: (RedisPubSubEvent) -> Unit,
        onClose: () -> Unit = {},
        until: Job? = null,
        onDisconnected: (() -> Unit)? = null,
        block: suspend () -> T,
    ): T {
        synchronized(lock) { checkNotClosed() }
        val subscriber = Subscriber(onEvent = onEvent, onClose = onClose, onDisconnected = onDisconnected)
        val stop = until?.invokeOnCompletion { subscriber.close() }
        return try {
            admit(channelName, subscriber)
            block()
        } finally {
            stop?.dispose()
            subscriber.close()
            withContext(NonCancellable) { leave(channelName, subscriber) }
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

    private suspend fun admit(name: String, member: Subscriber) {
        val caller = currentCoroutineContext()
        var registered: Slot? = null
        while (true) {
            var start: (() -> Unit)? = null
            val wait = synchronized(lock) {
                caller.ensureActive()
                member.failure?.let { throw it }
                checkNotClosed()
                val slot = slots.computeIfAbsent(name) { Slot(it) }
                if (slot.phase != Phase.UNSUBSCRIBING) {
                    if (registered == null) {
                        slot.members.add(member)
                        registered = slot
                    } else {
                        check(registered === slot && member in slot.members)
                    }
                    val connection = activeConnection
                    if (connection == null || !connection.usable()) {
                        connection?.invalid?.set(true)
                        start = { reconnectSignals.trySend(Unit) }
                    } else if (slot.phase == Phase.READY) {
                        caller.ensureActive()
                        member.markAdmitted(connection.generation)
                        return
                    } else if (slot.phase == Phase.IDLE) {
                        start = reserve(connection, slot, Phase.SUBSCRIBING)
                    }
                }
                slot.changed
            }
            start?.invoke()
            wait.await()
        }
    }

    private suspend fun leave(name: String, member: Subscriber) {
        var start: (() -> Unit)? = null
        val slot = synchronized(lock) {
            val slot = slots[name] ?: return
            if (!slot.members.remove(member) || slot.members.isNotEmpty()) return
            if (slot.phase == Phase.IDLE) {
                slots.remove(name, slot)
                return
            }
            val connection = activeConnection
            if (connection == null || !connection.usable()) {
                connection?.invalid?.set(true)
                start = { reconnectSignals.trySend(Unit) }
            } else if (slot.phase == Phase.READY) {
                start = reserve(connection, slot, Phase.UNSUBSCRIBING)
            }
            slot
        }
        start?.invoke()
        while (true) {
            val wait = synchronized(lock) {
                if (slots[name] !== slot || slot.members.isNotEmpty()) return
                slot.changed
            }
            wait.await()
        }
    }

    // Reserve under lock, then dispatch outside it. Only the bus owns wire operations.
    private fun reserve(connection: ManagedConnection, slot: Slot, phase: Phase): () -> Unit {
        slot.phase = phase
        val token = slot.changed
        val restoring = phase == Phase.SUBSCRIBING && slot.members.any { it.admitted }
        return {
            supervisorScope.launch {
                if (!connection.usable()) {
                    invalidate(connection)
                    return@launch
                }
                val error = runCatching {
                    withTimeout(wireConfirmTimeoutMs) {
                        if (phase == Phase.SUBSCRIBING) connection.handle.subscribe(slot.name)
                        else connection.handle.unsubscribe(slot.name)
                    }
                }.exceptionOrNull()
                settle(connection, slot, token, restoring, error)
            }
        }
    }

    private fun settle(
        connection: ManagedConnection,
        slot: Slot,
        token: CompletableDeferred<Unit>,
        restoring: Boolean,
        error: Throwable?,
    ) {
        var notify = emptyList<Subscriber>()
        var next: (() -> Unit)? = null
        val settled = synchronized(lock) {
            if (activeConnection !== connection || slots[slot.name] !== slot || slot.changed !== token) return
            if (!connection.usable()) {
                // Retirement owns this token. Do not wake anyone onto an unchanged slot.
                connection.invalid.set(true)
                return@synchronized false
            }
            if (error != null) {
                slot.failPending(error)
                if (slot.phase == Phase.UNSUBSCRIBING || restoring || error !is RedisCommandExecutionException) {
                    connection.invalid.set(true)
                    connection.retryAfterFailure = restoring
                }
                slot.reset(Phase.IDLE)
            } else if (slot.phase == Phase.UNSUBSCRIBING) {
                slot.reset(Phase.IDLE)
            } else {
                slot.reset(Phase.READY)
                if (slot.members.isEmpty()) next = reserve(connection, slot, Phase.UNSUBSCRIBING)
                else if (restoring) {
                    notify = slot.members.filter { it.admitted }
                    notify.forEach { it.confirmedGeneration = connection.generation }
                }
            }
            if (slot.phase == Phase.IDLE && slot.members.isEmpty()) slots.remove(slot.name, slot)
            true
        }
        if (connection.invalid.get()) reconnectSignals.trySend(Unit)
        if (!settled) return
        next?.invoke()
        token.complete(Unit)
        if (connection.usable()) notify.forEach { it.deliverReconnected(connection.generation) }
    }

    private fun collectConfirmedDisconnectListenersLocked(generation: Long): List<Subscriber> {
        var targets: ArrayList<Subscriber>? = null
        for (slot in slots.values) {
            for (member in slot.members) {
                if (member.admitted && member.confirmedGeneration == generation) {
                    member.confirmedGeneration = 0L
                    if (member.hasDisconnectCallback) {
                        if (targets == null) targets = ArrayList()
                        targets.add(member)
                    }
                }
            }
        }
        return targets ?: emptyList()
    }

    private fun resetSlots(openFailure: Throwable? = null) {
        val wake = synchronized(lock) {
            slots.values.map { slot ->
                if (openFailure != null) slot.failPending(openFailure)
                if (slot.members.isEmpty()) slots.remove(slot.name, slot)
                slot.reset(Phase.IDLE)
            }
        }
        wake.forEach { it.complete(Unit) }
    }

    private suspend fun openAndInstall(generation: Long) {
        var opened: ManagedConnection? = null
        val connection = try {
            withTimeout(wireConfirmTimeoutMs) { opened = ManagedConnection(generation, openConnection()) }
            checkNotNull(opened).also {
                installCallbacks(it)
                if (!it.handle.isOpen && !it.invalid.get()) {
                    throw RedisConnectionException("Pub/Sub connection closed during setup.")
                }
            }
        } catch (error: Throwable) {
            opened?.retire()
            resetSlots(error)
            if (slots.isNotEmpty()) {
                delay(1_000)
                reconnectSignals.trySend(Unit)
            }
            return
        }
        val starts = synchronized(lock) {
            if (closed || slots.isEmpty() || !connection.usable()) null else {
                activeConnection = connection
                slots.values.map { reserve(connection, it, Phase.SUBSCRIBING) }
            }
        }
        if (starts == null) {
            connection.retire()
            if (slots.isNotEmpty()) {
                delay(1_000)
                reconnectSignals.trySend(Unit)
            }
        } else {
            starts.forEach { it() }
        }
    }

    private fun invalidate(connection: ManagedConnection) {
        if (connection.invalid.compareAndSet(false, true)) reconnectSignals.trySend(Unit)
    }

    private fun installCallbacks(connection: ManagedConnection) {
        connection.handle.setCallbacks(
            onMessage = { channel, message ->
                val listeners = slots[channel]?.members?.iterator()
                if (listeners != null && activeConnection === connection && connection.usable()) {
                    val event = RedisPubSubEvent.Message(message)
                    for (listener in listeners) listener.deliverMessage(event)
                }
            },
            onReconnected = { invalidate(connection) },
        )
    }

    internal fun close() {
        val connection: ManagedConnection?
        val detached: List<Slot>
        synchronized(lock) {
            if (closed) return
            closed = true
            connection = activeConnection
            connection?.invalid?.set(true)
            activeConnection = null
            detached = slots.values.toList()
            slots.clear()
        }
        reconnectSignals.close()
        connection?.retire()
        detached.forEach { it.changed.complete(Unit) }
        detached.forEach { slot -> slot.members.forEach { it.close() } }
        runBlocking { supervisor.cancelAndJoin() }
    }

    private fun checkNotClosed() {
        check(!closed) { "RedisPubSubBus is closed." }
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
            override fun onRedisDisconnected(connection: RedisChannelHandler<*, *>) {
                onReconnected()
            }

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
