package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.Consumer
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.StreamMessage
import io.lettuce.core.XAddArgs
import io.lettuce.core.XAutoClaimArgs
import io.lettuce.core.XGroupCreateArgs
import io.lettuce.core.XReadArgs
import io.lettuce.core.XReadArgs.StreamOffset
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.models.stream.ClaimedMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private val wakeupLogger = KotlinLogging.logger {}

/**
 * Redis Stream consumer-group wakeup channel replacing external RabbitMQ for `kodex.turn.wakeups`.
 *
 * Uses:
 * - A dedicated blocking Lettuce connection for `XREADGROUP`.
 * - A separate non-blocking connection for `XGROUP CREATE`, `XADD`, `XACK`, and `XAUTOCLAIM`.
 * - `XAUTOCLAIM` periodic recovery for unacknowledged entries after transient failures or crashes.
 * - Real worker readiness flag [isReady] for `/readyz`.
 */
public class RedisTurnWakeups(
    private val sharedClient: SharedRedisClient,
    public val streamKey: String = DEFAULT_STREAM_KEY,
    public val consumerGroup: String = DEFAULT_CONSUMER_GROUP,
    public val consumerName: String = "kodex-worker-${UUID.randomUUID()}",
    private val blockTimeoutMs: Long = DEFAULT_BLOCK_TIMEOUT_MS,
    private val minIdleTimeForClaimMs: Long = DEFAULT_MIN_IDLE_CLAIM_MS,
    private val autoclaimIntervalMs: Long = DEFAULT_AUTOCLAIM_INTERVAL_MS,
    private val maxStreamLength: Long = DEFAULT_MAX_STREAM_LENGTH,
    private val staleConsumerIdleMs: Long = DEFAULT_STALE_CONSUMER_IDLE_MS,
    private val staleConsumerSweepIntervalMs: Long = DEFAULT_STALE_CONSUMER_SWEEP_INTERVAL_MS,
) : AutoCloseable {
    init {
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(consumerGroup.isNotBlank()) { "consumerGroup must not be blank." }
        require(consumerName.isNotBlank()) { "consumerName must not be blank." }
        require(blockTimeoutMs > 0L) { "blockTimeoutMs must be positive, got $blockTimeoutMs." }
        require(minIdleTimeForClaimMs > 0L) { "minIdleTimeForClaimMs must be positive, got $minIdleTimeForClaimMs." }
        require(autoclaimIntervalMs > 0L) { "autoclaimIntervalMs must be positive, got $autoclaimIntervalMs." }
        require(staleConsumerIdleMs > 0L) { "staleConsumerIdleMs must be positive, got $staleConsumerIdleMs." }
        require(staleConsumerSweepIntervalMs > 0L) {
            "staleConsumerSweepIntervalMs must be positive, got $staleConsumerSweepIntervalMs."
        }
    }

    private val closed = AtomicBoolean(false)
    private val readyFlag = AtomicBoolean(false)
    private val commandConnMutex = Mutex()
    private val lifecycleLock = Any()
    private var consumerRunning = false
    private val inFlightMessageIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var commandConnection: StatefulRedisConnection<String, String>? = null

    @Volatile
    private var blockingReaderConnection: StatefulRedisConnection<String, String>? = null

    /** Real readiness state of the wakeup worker loop (true only when group is ready and loop is active). */
    public val isReady: Boolean
        get() = readyFlag.get() && !closed.get()

    /** Ensures the Redis Stream and consumer group exist (`MKSTREAM`, ignoring `BUSYGROUP`). */
    public suspend fun ensureGroup() {
        checkNotClosed()
        val conn = getCommandConnection()
        try {
            conn.async().xgroupCreate(
                StreamOffset.from(streamKey, "0-0"),
                consumerGroup,
                XGroupCreateArgs.Builder.mkstream(true),
            ).awaitRedisCancellable()
        } catch (ex: RedisCommandExecutionException) {
            if (ex.message?.contains("BUSYGROUP", ignoreCase = true) != true) {
                throw ex
            }
        }
    }

    /** Appends a wakeup entry for [agentIdValue] to [streamKey] with approximate trimming. */
    public suspend fun publish(agentIdValue: String): String {
        checkNotClosed()
        val conn = getCommandConnection()
        return conn.async().xadd(
            streamKey,
            XAddArgs.Builder.maxlen(maxStreamLength).approximateTrimming(true),
            mapOf(FIELD_AGENT_ID to agentIdValue),
        ).awaitRedisCancellable()
    }

    /**
     * Runs the blocking `XREADGROUP` consumer loop plus periodic `XAUTOCLAIM` recovery until cancelled.
     *
     * [onWakeup] must return `true` if the entry should be `XACK`ed (durable handoff, business Stop,
     * already running, or terminal rejection) and `false` (or throw a non-cancellation exception) if it
     * should remain pending for `XAUTOCLAIM` recovery.
     */
    public suspend fun runConsumer(
        prefetch: Int = 8,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        require(prefetch >= 0) { "prefetch must be non-negative, got $prefetch." }
        synchronized(lifecycleLock) {
            checkNotClosed()
            check(!consumerRunning) { "RedisTurnWakeups consumer is already running." }
            consumerRunning = true
        }

        val semaphore = if (prefetch > 0) Semaphore(prefetch) else null
        val consumer = Consumer.from(consumerGroup, consumerName)

        try {
            coroutineScope {
                val staleConsumerSweep = launch {
                    while (isActive) {
                        delay(staleConsumerSweepIntervalMs)
                        if (closed.get()) break
                        if (isReady) cleanupConsumers(currentOnly = false)
                    }
                }
                try {
                    readLoop(consumer, semaphore, onWakeup)
                } finally {
                    staleConsumerSweep.cancel()
                }
            }
        } finally {
            readyFlag.set(false)
            try {
                blockingReaderConnection?.let(::closeBlockingReader)
                withContext(NonCancellable) { cleanupConsumers(currentOnly = true) }
            } finally {
                synchronized(lifecycleLock) {
                    consumerRunning = false
                    if (closed.get()) closeCommandConnection()
                }
            }
        }
    }

    private suspend fun CoroutineScope.readLoop(
        consumer: Consumer<String>,
        semaphore: Semaphore?,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        var nextAutoclaim = TimeSource.Monotonic.markNow()
        var claimCursor = "0-0"
        var ensuredReader: StatefulRedisConnection<String, String>? = null
        while (currentCoroutineContext().isActive && !closed.get()) {
            try {
                val reader = getOrOpenBlockingReader()
                if (ensuredReader !== reader) {
                    val previousReader = ensuredReader
                    ensuredReader = null
                    readyFlag.set(false)
                    previousReader?.let { runCatching { it.closeAsync() } }
                    ensureGroup()
                    val becameReady = synchronized(lifecycleLock) {
                        if (closed.get()) {
                            false
                        } else {
                            readyFlag.set(true)
                            true
                        }
                    }
                    if (!becameReady) break
                    ensuredReader = reader
                }

                val readCapacity = awaitReadCapacity(semaphore)
                if (closed.get()) break
                if (nextAutoclaim.hasPassedNow()) {
                    nextAutoclaim = TimeSource.Monotonic.markNow() + autoclaimIntervalMs.milliseconds
                    // A handler may finish between the Redis claim and receipt of its reply.
                    val alreadyInFlight = HashSet(inFlightMessageIds)
                    reclaimPending(consumer, claimCursor, count = readCapacity)?.let { claimed ->
                        claimCursor = claimed.id
                        for (message in claimed.messages) {
                            if (message.id !in alreadyInFlight) dispatchMessage(message, semaphore, onWakeup)
                        }
                    }
                }

                val readCount = awaitReadCapacity(semaphore).toLong()
                if (closed.get()) break
                val messages = reader.async().xreadgroup(
                    consumer,
                    XReadArgs.Builder.block(blockTimeoutMs).count(readCount),
                    StreamOffset.lastConsumed(streamKey),
                ).awaitRedisCancellable(onCancel = { closeBlockingReader(reader) })
                for (message in messages.orEmpty()) {
                    dispatchMessage(message, semaphore, onWakeup)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                readyFlag.set(false)
                ensuredReader = null
                if (closed.get()) break
                if (isNoGroupError(e)) {
                    claimCursor = "0-0"
                    wakeupLogger.warn(e) {
                        "RedisTurnWakeups group $consumerGroup missing on $streamKey; recreating after backoff"
                    }
                } else {
                    wakeupLogger.warn(e) { "RedisTurnWakeups loop error on $streamKey; retrying after backoff" }
                }
                blockingReaderConnection?.let(::closeBlockingReader)
                delay(RETRY_BACKOFF_MS)
            }
        }
    }

    private fun isNoGroupError(error: Throwable): Boolean =
        error is RedisCommandExecutionException &&
            error.message?.startsWith("NOGROUP", ignoreCase = true) == true

    private suspend fun awaitReadCapacity(semaphore: Semaphore?): Int {
        if (semaphore == null) return 1
        // This loop is the only permit acquirer. Handlers can only increase capacity during the fetch.
        semaphore.acquire()
        semaphore.release()
        return maxOf(1, semaphore.availablePermits)
    }

    private suspend fun CoroutineScope.dispatchMessage(
        message: StreamMessage<String, String>,
        semaphore: Semaphore?,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        val agentIdValue = message.body[FIELD_AGENT_ID]
        if (agentIdValue.isNullOrBlank()) {
            ackSafely(message.id)
            return
        }
        check(semaphore == null || semaphore.tryAcquire()) { "Wakeup fetch exceeded available permits." }
        if (!inFlightMessageIds.add(message.id)) {
            semaphore?.release()
            return
        }
        launch {
            val shouldAck = try {
                onWakeup(agentIdValue)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                wakeupLogger.warn(e) {
                    "Turn wakeup handler failed for agent=$agentIdValue (msg=${message.id}); leaving pending for XAUTOCLAIM"
                }
                false
            }
            if (shouldAck) ackSafely(message.id)
        }.invokeOnCompletion {
            // Also runs if cancellation prevents the launched coroutine from starting.
            inFlightMessageIds.remove(message.id)
            semaphore?.release()
        }
    }

    private suspend fun reclaimPending(
        consumer: Consumer<String>,
        cursor: String,
        count: Int,
    ): ClaimedMessages<String, String>? {
        val conn = getCommandConnection()
        val args = XAutoClaimArgs.Builder.xautoclaim(consumer, minIdleTimeForClaimMs, cursor)
            .count(count.toLong())
        return conn.async().xautoclaim(streamKey, args).awaitRedisCancellable()
    }

    private suspend fun ackSafely(messageId: String) {
        withContext(NonCancellable) {
            try {
                val conn = commandConnection?.takeIf { it.isOpen } ?: getCommandConnection()
                conn.async().xack(streamKey, consumerGroup, messageId).awaitRedisCancellable()
            } catch (e: Throwable) {
                if (!closed.get()) {
                    wakeupLogger.warn(e) { "Failed to XACK wakeup message $messageId on $streamKey" }
                }
            }
        }
    }

    private suspend fun cleanupConsumers(currentOnly: Boolean) {
        val conn = commandConnection?.takeIf { it.isOpen } ?: return
        try {
            withTimeoutOrNull(CONSUMER_CLEANUP_TIMEOUT_MS) {
                conn.evalLuaScript<String, String, Long>(
                    DELETE_EMPTY_CONSUMERS,
                    ScriptOutputType.INTEGER,
                    arrayOf(streamKey),
                    arrayOf(consumerGroup, consumerName, if (currentOnly) "" else staleConsumerIdleMs.toString()),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wakeupLogger.warn(e) { "Failed to clean up Redis consumers in $consumerGroup on $streamKey" }
        }
    }

    private suspend fun getCommandConnection(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        commandConnection?.takeIf { it.isOpen }?.let { return it }
        return commandConnMutex.withLock {
            checkNotClosed()
            commandConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = sharedClient.connectStrings()
            synchronized(lifecycleLock) {
                if (closed.get()) {
                    conn.closeAsync()
                    throw IllegalStateException("RedisTurnWakeups is closed.")
                }
                commandConnection = conn
            }
            conn
        }
    }

    private suspend fun getOrOpenBlockingReader(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        blockingReaderConnection?.takeIf { it.isOpen }?.let { return it }
        val conn = sharedClient.connectStrings()
        synchronized(lifecycleLock) {
            if (closed.get()) {
                conn.closeAsync()
                throw IllegalStateException("RedisTurnWakeups is closed.")
            }
            blockingReaderConnection = conn
        }
        return conn
    }

    private fun closeBlockingReader(conn: StatefulRedisConnection<String, String>) {
        val shouldClose = synchronized(lifecycleLock) {
            if (blockingReaderConnection === conn) {
                blockingReaderConnection = null
                true
            } else {
                false
            }
        }
        if (shouldClose) {
            runCatching { conn.closeAsync() }
        }
    }

    public override fun close() {
        synchronized(lifecycleLock) {
            if (!closed.compareAndSet(false, true)) return
            readyFlag.set(false)
            blockingReaderConnection?.let(::closeBlockingReader)
            // The consumer retains its command connection until handlers finish acking and cleanup runs.
            if (!consumerRunning) closeCommandConnection()
        }
    }

    private fun closeCommandConnection() {
        commandConnection?.let { conn ->
            commandConnection = null
            if (conn.isOpen) runCatching { conn.closeAsync() }
        }
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisTurnWakeups is closed." }
    }

    public companion object {
        public const val DEFAULT_STREAM_KEY: String = "kodex:turn:wakeups"
        public const val DEFAULT_CONSUMER_GROUP: String = "kodex-turn-workers"
        public const val FIELD_AGENT_ID: String = "agent_id"
        public const val DEFAULT_BLOCK_TIMEOUT_MS: Long = 1_000L
        public const val DEFAULT_MIN_IDLE_CLAIM_MS: Long = 10_000L
        public const val DEFAULT_AUTOCLAIM_INTERVAL_MS: Long = 5_000L
        public const val DEFAULT_MAX_STREAM_LENGTH: Long = 10_000L
        public const val DEFAULT_STALE_CONSUMER_IDLE_MS: Long = 3_600_000L
        public const val DEFAULT_STALE_CONSUMER_SWEEP_INTERVAL_MS: Long = 60_000L
        private const val RETRY_BACKOFF_MS: Long = 500L
        private const val CONSUMER_CLEANUP_TIMEOUT_MS: Long = 1_000L

        // DELCONSUMER discards pending entries. Check and delete atomically so a concurrent
        // XREADGROUP or XAUTOCLAIM cannot assign entries to the consumer between the two commands.
        private val DELETE_EMPTY_CONSUMERS = RedisLuaScript(
            """
            local group, current, minIdleMs = ARGV[1], ARGV[2], tonumber(ARGV[3])
            local removed = 0
            for _, info in ipairs(redis.call('XINFO', 'CONSUMERS', KEYS[1], group)) do
              local consumer = {}
              for i = 1, #info, 2 do consumer[info[i]] = info[i + 1] end
              if consumer.pending == 0 and (
                  (not minIdleMs and consumer.name == current) or
                  (minIdleMs and consumer.name ~= current and consumer.idle >= minIdleMs)) then
                redis.call('XGROUP', 'DELCONSUMER', KEYS[1], group, consumer.name)
                removed = removed + 1
              end
            end
            return removed
            """.trimIndent(),
        )
    }
}
