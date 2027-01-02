package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.Consumer
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.StreamMessage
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
import kotlinx.coroutines.sync.Semaphore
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
 * - The shared non-blocking connection for `XGROUP CREATE`, `XACK`, and `XAUTOCLAIM`.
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
    private val staleConsumerIdleMs: Long = DEFAULT_STALE_CONSUMER_IDLE_MS,
    private val staleConsumerSweepIntervalMs: Long = DEFAULT_STALE_CONSUMER_SWEEP_INTERVAL_MS,
    /**
     * Shared enablement fact from `KODEX_TURN_MANAGED_RETENTION`. When `true`, group setup,
     * producer `XADD`, and periodic consumer sweeps refresh the 7-day stream TTL; when `false`,
     * stream keys are left without TTL.
     */
    public val managedRetention: Boolean = false,
) : AutoCloseable {
    init {
        require(streamKey == DEFAULT_STREAM_KEY) {
            "v0.24.0 RedisTurnWakeups streamKey is fixed to '$DEFAULT_STREAM_KEY' " +
                "(refusing legacy or custom stream '$streamKey')."
        }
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
    private val lifecycleLock = Any()
    private var consumerRunning = false
    private val inFlightMessageIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var blockingReaderConnection: StatefulRedisConnection<String, String>? = null

    /** Real readiness state of the wakeup worker loop (true only when group is ready and loop is active). */
    public val isReady: Boolean
        get() = readyFlag.get() && !closed.get()

    /**
     * Ensures the Redis Stream and consumer group exist (`MKSTREAM`, ignoring `BUSYGROUP`).
     * In managed-retention mode, group creation (from `0-0`) and 7-day `PEXPIRE` run in one Lua
     * script and only succeed when `PEXPIRE` applies to the stream key.
     */
    public suspend fun ensureGroup() {
        checkNotClosed()
        val conn = sharedClient.connectStrings()
        if (managedRetention) {
            val result = conn.evalLuaScript<String, String, Long>(
                ENSURE_GROUP_WITH_RETENTION,
                ScriptOutputType.INTEGER,
                arrayOf(streamKey),
                arrayOf(consumerGroup, DEFAULT_STREAM_RETENTION_MS.toString()),
            )
            check(result == 1L) {
                "Failed to ensure managed turn wakeup group $consumerGroup on $streamKey (result=$result)."
            }
            return
        }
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

    /**
     * Runs the blocking `XREADGROUP` consumer loop plus periodic `XAUTOCLAIM` recovery until cancelled.
     *
     * [onWakeup] must return `true` if the entry should be `XACK`ed (durable handoff, business Stop,
     * or already running) and `false` (or throw a non-cancellation exception) if it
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
        var readerReadyVerified = false
        try {
            while (currentCoroutineContext().isActive && !closed.get()) {
                try {
                    val reader = getOrOpenBlockingReader()
                    if (ensuredReader !== reader) {
                        val previousReader = ensuredReader
                        ensuredReader = null
                        readerReadyVerified = false
                        readyFlag.set(false)
                        previousReader?.let { runCatching { it.closeAsync() } }
                        ensureGroup()
                        claimCursor = "0-0"
                        nextAutoclaim = TimeSource.Monotonic.markNow()
                        ensuredReader = reader
                    }

                    val readCapacity = awaitReadCapacity(semaphore)
                    if (closed.get()) break
                    if (!readerReadyVerified || nextAutoclaim.hasPassedNow()) {
                        // A handler may finish between the Redis claim and receipt of its reply.
                        val alreadyInFlight = HashSet(inFlightMessageIds)
                        val claimed = reclaimPending(consumer, claimCursor, count = readCapacity)
                        nextAutoclaim = TimeSource.Monotonic.markNow() + autoclaimIntervalMs.milliseconds
                        claimCursor = claimed.id
                        for (message in claimed.messages) {
                            currentCoroutineContext().ensureActive()
                            if (message.id !in alreadyInFlight) dispatchMessage(message, semaphore, onWakeup)
                        }
                    }

                    val readCount = awaitReadCapacity(semaphore).toLong()
                    if (closed.get()) break
                    val messages = reader.async().xreadgroup(
                        consumer,
                        XReadArgs.Builder.block(blockTimeoutMs).count(readCount),
                        StreamOffset.lastConsumed(streamKey),
                    ).awaitRedisCancellable(onCancel = { closeBlockingReader(reader) })
                    currentCoroutineContext().ensureActive()
                    if (!readerReadyVerified) {
                        val becameReady = synchronized(lifecycleLock) {
                            if (closed.get() || blockingReaderConnection !== reader) {
                                false
                            } else {
                                readyFlag.set(true)
                                true
                            }
                        }
                        if (!becameReady) break
                        readerReadyVerified = true
                    }
                    for (message in messages.orEmpty()) {
                        currentCoroutineContext().ensureActive()
                        dispatchMessage(message, semaphore, onWakeup)
                    }
                } catch (e: CancellationException) {
                    readyFlag.set(false)
                    throw e
                } catch (e: Throwable) {
                    readyFlag.set(false)
                    ensuredReader = null
                    readerReadyVerified = false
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
        } finally {
            readyFlag.set(false)
            blockingReaderConnection?.let(::closeBlockingReader)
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
            currentCoroutineContext().ensureActive()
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
    ): ClaimedMessages<String, String> {
        val conn = sharedClient.connectStrings()
        val args = XAutoClaimArgs.Builder.xautoclaim(consumer, minIdleTimeForClaimMs, cursor)
            .count(count.toLong())
        return requireNotNull(conn.async().xautoclaim(streamKey, args).awaitRedisCancellable()) {
            "XAUTOCLAIM returned null for group $consumerGroup on $streamKey."
        }
    }

    private suspend fun ackSafely(messageId: String) {
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(CONSUMER_CLEANUP_TIMEOUT_MS) {
                    sharedClient.connectStrings().async().xack(streamKey, consumerGroup, messageId).awaitRedisCancellable()
                } ?: wakeupLogger.warn { "Timed out acknowledging wakeup $messageId on $streamKey" }
            } catch (e: Throwable) {
                if (!closed.get()) {
                    wakeupLogger.warn(e) { "Failed to XACK wakeup message $messageId on $streamKey" }
                }
            }
        }
    }

    private suspend fun cleanupConsumers(currentOnly: Boolean) {
        try {
            val retentionArg = if (!currentOnly && managedRetention) {
                DEFAULT_STREAM_RETENTION_MS.toString()
            } else {
                ""
            }
            withTimeoutOrNull(CONSUMER_CLEANUP_TIMEOUT_MS) {
                sharedClient.connectStrings().evalLuaScript<String, String, Long>(
                    DELETE_EMPTY_CONSUMERS,
                    ScriptOutputType.INTEGER,
                    arrayOf(streamKey),
                    arrayOf(
                        consumerGroup,
                        consumerName,
                        if (currentOnly) "" else staleConsumerIdleMs.toString(),
                        retentionArg,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wakeupLogger.warn(e) { "Failed to clean up Redis consumers in $consumerGroup on $streamKey" }
        }
    }

    private suspend fun getOrOpenBlockingReader(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        blockingReaderConnection?.takeIf { it.isOpen }?.let { return it }
        synchronized(lifecycleLock) {
            blockingReaderConnection?.takeIf { it.isOpen }?.let { return it }
            blockingReaderConnection = null
            readyFlag.set(false)
        }
        val conn = sharedClient.connectDedicatedStrings()
        synchronized(lifecycleLock) {
            if (closed.get()) {
                conn.closeAsync()
                throw IllegalStateException("RedisTurnWakeups is closed.")
            }
            readyFlag.set(false)
            blockingReaderConnection = conn
        }
        return conn
    }

    private fun closeBlockingReader(conn: StatefulRedisConnection<String, String>) {
        val shouldClose = synchronized(lifecycleLock) {
            if (blockingReaderConnection === conn) {
                blockingReaderConnection = null
                readyFlag.set(false)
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
        }
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisTurnWakeups is closed." }
    }

    public companion object {
        /** Canonical v0.24.0 Redis Turn execution root separating leases, controls, Watchdog, wakeups, streaming, and events. */
        public const val DEFAULT_TURN_KEY_PREFIX: String = "v24:kodex:turn"
        public const val DEFAULT_STREAM_KEY: String = "$DEFAULT_TURN_KEY_PREFIX:wakeups"
        public const val DEFAULT_CONSUMER_GROUP: String = "kodex-turn-workers"

        /** Derives the single wakeup stream key under [turnKeyPrefix] (strictly fixed to v0.24.0 execution root). */
        public fun streamKeyFor(turnKeyPrefix: String): String {
            val normalized = turnKeyPrefix.trimEnd(':')
            require(normalized == DEFAULT_TURN_KEY_PREFIX) {
                "v0.24.0 Redis turnKeyPrefix is fixed to '$DEFAULT_TURN_KEY_PREFIX' " +
                    "(refusing legacy or custom prefix '$normalized')."
            }
            return DEFAULT_STREAM_KEY
        }
        public const val FIELD_AGENT_ID: String = "agent_id"
        public const val DEFAULT_BLOCK_TIMEOUT_MS: Long = 1_000L
        public const val DEFAULT_MIN_IDLE_CLAIM_MS: Long = 10_000L
        public const val DEFAULT_AUTOCLAIM_INTERVAL_MS: Long = 5_000L
        public const val DEFAULT_MAX_STREAM_LENGTH: Long = 10_000L
        public const val DEFAULT_STALE_CONSUMER_IDLE_MS: Long = 3_600_000L
        public const val DEFAULT_STALE_CONSUMER_SWEEP_INTERVAL_MS: Long = 60_000L
        /** Shared 7-day retention TTL (ms) for managed turn wakeup streams. */
        public const val DEFAULT_STREAM_RETENTION_MS: Long = 7L * 24L * 60L * 60L * 1_000L
        private const val RETRY_BACKOFF_MS: Long = 500L
        private const val CONSUMER_CLEANUP_TIMEOUT_MS: Long = 1_000L

        // Single-RTT managed group bootstrap: only tolerate BUSYGROUP and require PEXPIRE to succeed.
        private val ENSURE_GROUP_WITH_RETENTION = RedisLuaScript(
            """
            local res = redis.pcall('XGROUP', 'CREATE', KEYS[1], ARGV[1], '0-0', 'MKSTREAM')
            if type(res) == 'table' and res.err ~= nil then
              local msg = tostring(res.err)
              if not string.find(string.upper(msg), 'BUSYGROUP', 1, true) then
                return redis.error_reply(msg)
              end
            end
            local renewed = redis.call('PEXPIRE', KEYS[1], ARGV[2])
            if renewed ~= 1 then
              return redis.error_reply('ERR Failed to set PEXPIRE on turn wakeup stream')
            end
            return 1
            """.trimIndent(),
        )

        // DELCONSUMER discards pending entries. Check and delete atomically so a concurrent
        // XREADGROUP or XAUTOCLAIM cannot assign entries to the consumer between the two commands.
        // In managed periodic sweeps (ARGV[4] non-empty), refresh TTL only if the stream already exists.
        private val DELETE_EMPTY_CONSUMERS = RedisLuaScript(
            """
            local group, current, minIdleMs, retentionMs = ARGV[1], ARGV[2], tonumber(ARGV[3]), ARGV[4]
            if retentionMs and retentionMs ~= '' then
              if redis.call('PEXPIRE', KEYS[1], retentionMs) == 0 then
                return 0
              end
            end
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
