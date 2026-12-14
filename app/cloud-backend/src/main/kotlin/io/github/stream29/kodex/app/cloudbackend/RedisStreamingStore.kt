package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamAppendResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingContentRetention
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.Limit
import io.lettuce.core.Range
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Redis stream IDs are 1-0 for the header and 1-(offset + 1) for data. Pass canonical
// decimals to Lua, never doubles: Redis stream IDs and the wire cursor both support UInt64.
private val initializeStreaming = RedisLuaScript(
    """
    if redis.call('EXISTS', KEYS[1]) ~= 0 then return 0 end
    redis.call('XADD', KEYS[1], '1-0', 'header', '1')
    redis.call('PEXPIRE', KEYS[1], ARGV[1])
    return 1
    """.trimIndent(),
)

internal interface StreamingLogBackend {
    suspend fun initialize(agentId: AgentId, stream: TurnStream): Boolean

    suspend fun appendBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        startOffset: ULong,
        payloads: List<String>,
    ): RedisTurnStreamAppendResult

    suspend fun renew(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean

    suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean
}

/**
 * One append-only log per published flow, shared by all readers. TurnStore owns which flow is
 * current; Redis retention is not permission to replay an old generation or a replaced flow.
 * In particular, neither a raw Head change nor a provider's moving write CAS is a retirement.
 */
internal class RedisStreamingStore(
    private val sharedRedis: SharedRedisClient,
    private val turnStore: RedisTurnStoreHandle,
    keyPrefix: String = "kodex:streaming:v1",
    private val retention: Duration = StreamingContentRetention,
    private val readFallbackInterval: Duration = 1.seconds,
) : StreamingLogBackend, AutoCloseable {
    private val keyPrefix = keyPrefix.trimEnd(':')
    private val closed = AtomicBoolean()
    private val connectionLock = Mutex()
    private val bus = RedisPubSubBus(sharedRedis)
    @Volatile private var connection: StatefulRedisConnection<String, String>? = null

    init {
        require(this.keyPrefix.isNotBlank() && retention.inWholeMilliseconds > 0 && readFallbackInterval.isPositive())
    }

    /** Allocate before publishing RequestLlm(stream). Never reuse a flow ID, including on retry. */
    override suspend fun initialize(agentId: AgentId, stream: TurnStream): Boolean {
        val key = key(agentId, stream.streamingCursor())
        return connection().evalLuaScript<String, String, Long>(
            initializeStreaming, ScriptOutputType.INTEGER, arrayOf(key), arrayOf(retention.inWholeMilliseconds.toString()),
        ) == 1L
    }

    /**
     * Atomically appends an ordered batch of pre-encoded delta payloads in a single 64-bit-safe
     * Redis Lua RTT fenced by `(agentId, leaseId, flowId)`.
     */
    override suspend fun appendBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        startOffset: ULong,
        payloads: List<String>,
    ): RedisTurnStreamAppendResult {
        val key = key(agentId, stream.streamingCursor(startOffset))
        return turnStore.appendTurnStreamBatch(
            agentId = agentId,
            leaseId = leaseId,
            flowId = stream.flowId,
            streamKey = key,
            wakeupChannel = wakeup(key),
            startOffset = startOffset,
            payloads = payloads,
            retentionMs = retention.inWholeMilliseconds,
        )
    }

    /**
     * The producer retains [cursor] until success. Exact duplicates are idempotent; gaps,
     * conflicts, and lease/flow fencing are returned explicitly in a single Redis Lua RTT.
     */
    suspend fun append(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        cursor: StreamingCursor,
        delta: StreamingDelta,
    ): RedisTurnStreamAppendResult {
        val key = key(agentId, cursor)
        return turnStore.appendTurnStreamBatch(
            agentId = agentId,
            leaseId = leaseId,
            flowId = cursor.flowId,
            streamKey = key,
            wakeupChannel = wakeup(key),
            startOffset = cursor.offset,
            payloads = listOf(BusinessJson.encode(StreamingDelta.serializer(), delta)),
            retentionMs = retention.inWholeMilliseconds,
        )
    }

    /** The owning Turn calls this during its heartbeat, even if the provider is silent. */
    override suspend fun renew(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean =
        turnStore.renewTurnStream(
            agentId = agentId,
            leaseId = leaseId,
            flowId = stream.flowId,
            streamKey = key(agentId, stream.streamingCursor()),
            retentionMs = retention.inWholeMilliseconds,
        )

    /** Lease-fenced close wakeup so live readers immediately observe stream retirement. */
    override suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean {
        val key = key(agentId, stream.streamingCursor())
        return turnStore.closeTurnStream(
            agentId = agentId,
            leaseId = leaseId,
            flowId = stream.flowId,
            streamKey = key,
            wakeupChannel = wakeup(key),
        )
    }

    fun follow(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> = flow {
        val key = key(agentId, cursor)
        bus.withSubscription(wakeup(key), capacity = Channel.CONFLATED, onBufferOverflow = BufferOverflow.SUSPEND) { notifications ->
            // Subscribe before the high-water read; notifications carry no content or cursor.
            requireCurrent(agentId, cursor)
            val async = connection().async()
            val tail = async.xrevrange(key, Range.unbounded(), Limit.from(1)).awaitRedisCancellable().firstOrNull()
                ?: rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
            val highWater = sequence(tail.id)
            requireCurrent(agentId, cursor)
            if (cursor.offset > highWater) rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
            emit(StreamingContentFrame.Snapshot(cursor, highWater))
            var next = cursor.offset
            while (!closed.get()) {
                requireCurrent(agentId, cursor)
                val batch = if (next == ULong.MAX_VALUE) emptyList() else async.xrange(
                    key, Range.create(id(next + 1uL), "+"), Limit.from(64),
                ).awaitRedisCancellable()
                if (batch.isNotEmpty()) {
                    requireCurrent(agentId, cursor)
                    for (row in batch) {
                        if (sequence(row.id) != next + 1uL) rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                        val delta = BusinessJson.decode(StreamingDelta.serializer(), row.body.getValue("delta"))
                        emit(StreamingContentFrame.Delta(cursor.copy(offset = next), delta))
                        next++
                    }
                } else {
                    if (next < highWater || async.exists(key).awaitRedisCancellable() == 0L) {
                        requireCurrent(agentId, cursor)
                        rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                    }
                    // Lost pub/sub messages and changes to TurnState are repaired even with no
                    // subsequent append. Readers never refresh retention.
                    val notification = withTimeoutOrNull(readFallbackInterval) { notifications.receiveCatching() }
                    if (notification?.isClosed == true) break
                }
            }
        }
    }

    private suspend fun requireCurrent(agentId: AgentId, cursor: StreamingCursor) {
        if (!isCurrent(agentId, cursor)) rejectBusiness(BusinessErrorCode.STREAM_NOT_CURRENT)
    }

    private suspend fun isCurrent(agentId: AgentId, cursor: StreamingCursor): Boolean {
        val active = turnStore.getTurnState(agentId) as? TurnState.Active ?: return false
        val stream = (active.phase as? TurnPhase.RequestLlm)?.stream ?: return false
        return stream.streamingCursor(cursor.offset) == cursor
    }

    // flowId is the last segment, so no escaping is needed to separate identities.
    private fun key(agentId: AgentId, cursor: StreamingCursor): String =
        "$keyPrefix:${agentId.value}:${cursor.epoch.value}:${cursor.turnClock.value}:${cursor.flowId}"

    private fun wakeup(key: String): String = "$key:wakeup"
    private fun id(sequence: ULong): String = "1-$sequence"
    private fun sequence(id: String): ULong = id.substringAfter("1-").toULong()

    private suspend fun connection(): StatefulRedisConnection<String, String> = connectionLock.withLock {
        check(!closed.get()) { "Streaming store is closed." }
        connection?.takeIf { it.isOpen } ?: sharedRedis.connectStrings().also {
            connection = it
            if (closed.get()) {
                it.closeAsync()
                error("Streaming store is closed.")
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        bus.close()
        connection?.closeAsync()
    }
}
