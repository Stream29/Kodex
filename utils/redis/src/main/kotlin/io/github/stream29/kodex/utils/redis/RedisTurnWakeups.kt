package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.Consumer
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.StreamMessage
import io.lettuce.core.XAddArgs
import io.lettuce.core.XAutoClaimArgs
import io.lettuce.core.XGroupCreateArgs
import io.lettuce.core.XReadArgs
import io.lettuce.core.XReadArgs.StreamOffset
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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
) : AutoCloseable {
    init {
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(consumerGroup.isNotBlank()) { "consumerGroup must not be blank." }
        require(consumerName.isNotBlank()) { "consumerName must not be blank." }
        require(blockTimeoutMs > 0L) { "blockTimeoutMs must be positive, got $blockTimeoutMs." }
        require(minIdleTimeForClaimMs > 0L) { "minIdleTimeForClaimMs must be positive, got $minIdleTimeForClaimMs." }
        require(autoclaimIntervalMs > 0L) { "autoclaimIntervalMs must be positive, got $autoclaimIntervalMs." }
    }

    private val closed = AtomicBoolean(false)
    private val readyFlag = AtomicBoolean(false)
    private val commandConnMutex = Mutex()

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
        checkNotClosed()

        val semaphore = if (prefetch > 0) Semaphore(prefetch) else null
        val consumer = Consumer.from(consumerGroup, consumerName)
        var lastAutoclaimMs = 0L

        try {
            coroutineScope {
                while (currentCoroutineContext().isActive && !closed.get()) {
                    try {
                        ensureGroup()
                        val reader = getOrOpenBlockingReader()
                        readyFlag.set(true)

                        // Periodic XAUTOCLAIM recovery for pending unacknowledged entries.
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastAutoclaimMs >= autoclaimIntervalMs) {
                            lastAutoclaimMs = nowMs
                            val reclaimed = reclaimPending(consumer, count = maxOf(1, prefetch))
                            for (msg in reclaimed) {
                                dispatchMessage(msg, semaphore, onWakeup)
                            }
                        }

                        val readCount = maxOf(1, prefetch).toLong()
                        val messages = reader.async().xreadgroup(
                            consumer,
                            XReadArgs.Builder.block(blockTimeoutMs).count(readCount),
                            StreamOffset.lastConsumed(streamKey),
                        ).awaitRedisCancellable(
                            onCancel = { closeBlockingReader(reader) },
                        )

                        if (!messages.isNullOrEmpty()) {
                            for (msg in messages) {
                                dispatchMessage(msg, semaphore, onWakeup)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        readyFlag.set(false)
                        if (closed.get()) break
                        wakeupLogger.warn(e) { "RedisTurnWakeups loop error on $streamKey; retrying after backoff" }
                        blockingReaderConnection?.let { closeBlockingReader(it) }
                        delay(RETRY_BACKOFF_MS)
                    }
                }
            }
        } finally {
            readyFlag.set(false)
            blockingReaderConnection?.let { closeBlockingReader(it) }
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.dispatchMessage(
        message: StreamMessage<String, String>,
        semaphore: Semaphore?,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        val agentIdValue = message.body[FIELD_AGENT_ID]
        if (agentIdValue.isNullOrBlank()) {
            ackSafely(message.id)
            return
        }
        semaphore?.acquire()
        launch {
            try {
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
                if (shouldAck) {
                    ackSafely(message.id)
                }
            } finally {
                semaphore?.release()
            }
        }
    }

    private suspend fun reclaimPending(
        consumer: Consumer<String>,
        count: Int,
    ): List<StreamMessage<String, String>> {
        val conn = getCommandConnection()
        val args = XAutoClaimArgs.Builder.xautoclaim(consumer, minIdleTimeForClaimMs, "0-0")
            .count(count.toLong())
        val claimed = conn.async().xautoclaim(streamKey, args).awaitRedisCancellable()
        return claimed?.messages.orEmpty()
    }

    private suspend fun ackSafely(messageId: String) {
        withContext(NonCancellable) {
            try {
                getCommandConnection().async().xack(streamKey, consumerGroup, messageId).awaitRedisCancellable()
            } catch (e: Throwable) {
                if (!closed.get()) {
                    wakeupLogger.warn(e) { "Failed to XACK wakeup message $messageId on $streamKey" }
                }
            }
        }
    }

    private suspend fun getCommandConnection(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        commandConnection?.takeIf { it.isOpen }?.let { return it }
        return commandConnMutex.withLock {
            checkNotClosed()
            commandConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = sharedClient.connectStrings()
            if (closed.get()) {
                conn.closeAsync()
                throw IllegalStateException("RedisTurnWakeups is closed.")
            }
            commandConnection = conn
            conn
        }
    }

    private suspend fun getOrOpenBlockingReader(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        blockingReaderConnection?.takeIf { it.isOpen }?.let { return it }
        val conn = sharedClient.connectStrings()
        if (closed.get()) {
            conn.closeAsync()
            throw IllegalStateException("RedisTurnWakeups is closed.")
        }
        blockingReaderConnection = conn
        return conn
    }

    private fun closeBlockingReader(conn: StatefulRedisConnection<String, String>) {
        if (blockingReaderConnection === conn) {
            blockingReaderConnection = null
        }
        if (conn.isOpen) {
            runCatching { conn.closeAsync() }
        }
    }

    public override fun close() {
        if (!closed.compareAndSet(false, true)) return
        readyFlag.set(false)
        blockingReaderConnection?.let { closeBlockingReader(it) }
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
        private const val RETRY_BACKOFF_MS: Long = 500L
    }
}
