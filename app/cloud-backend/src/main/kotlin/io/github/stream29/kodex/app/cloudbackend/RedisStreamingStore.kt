package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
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

private val appendStreaming = RedisLuaScript(
    """
    local key = KEYS[1]
    local tail = redis.call('XREVRANGE', key, '+', '-', 'COUNT', 1)[1]
    if not tail then return 0 end
    if tail[1] ~= ARGV[1] then
        local previous = redis.call('XRANGE', key, ARGV[2], ARGV[2], 'COUNT', 1)[1]
        if previous and previous[2][2] == ARGV[3] then return 1 end
        return 0
    end
    redis.call('XADD', key, ARGV[2], 'delta', ARGV[3])
    redis.call('PEXPIRE', key, ARGV[4])
    redis.call('PUBLISH', KEYS[2], '')
    return 1
    """.trimIndent(),
)

/**
 * One append-only log per published flow, shared by all readers. TurnStore owns which flow is
 * current; Redis retention is not permission to replay an old generation or a replaced flow.
 * In particular, neither a raw Head change nor a provider's moving write CAS is a retirement.
 */
internal class RedisStreamingStore(
    private val sharedRedis: SharedRedisClient,
    private val turnStore: TurnStore,
    keyPrefix: String = "kodex:streaming:v1",
    private val retention: Duration = StreamingContentRetention,
    private val readFallbackInterval: Duration = 1.seconds,
) : AutoCloseable {
    private val keyPrefix = keyPrefix.trimEnd(':')
    private val closed = AtomicBoolean()
    private val connectionLock = Mutex()
    private val bus = RedisPubSubBus(sharedRedis)
    @Volatile private var connection: StatefulRedisConnection<String, String>? = null

    init {
        require(this.keyPrefix.isNotBlank() && retention.inWholeMilliseconds > 0 && readFallbackInterval.isPositive())
    }

    val renewalInterval: Duration get() = retention / 3

    /** Allocate before publishing RequestLlm(stream). Never reuse a flow ID, including on retry. */
    suspend fun initialize(agentId: AgentId, stream: TurnStream): Boolean {
        val key = key(agentId, stream.streamingCursor())
        return connection().evalLuaScript<String, String, Long>(
            initializeStreaming, ScriptOutputType.INTEGER, arrayOf(key), arrayOf(retention.inWholeMilliseconds.toString()),
        ) == 1L
    }

    /**
     * The producer retains [cursor] until success. An exact duplicate is safe; holes and
     * conflicting duplicates are rejected. Losing retention never recreates an active log.
     */
    suspend fun append(agentId: AgentId, cursor: StreamingCursor, delta: StreamingDelta): Boolean {
        if (cursor.offset == ULong.MAX_VALUE || !isCurrent(agentId, cursor)) return false
        val key = key(agentId, cursor)
        return connection().evalLuaScript<String, String, Long>(
            appendStreaming, ScriptOutputType.INTEGER, arrayOf(key, wakeup(key)),
            arrayOf(
                id(cursor.offset), id(cursor.offset + 1uL), BusinessJson.encode(StreamingDelta.serializer(), delta),
                retention.inWholeMilliseconds.toString(),
            ),
        ) == 1L
    }

    /** The owning Turn calls this during its heartbeat, even if the provider is silent. */
    suspend fun renew(agentId: AgentId, stream: TurnStream): Boolean {
        val cursor = stream.streamingCursor()
        if (!isCurrent(agentId, cursor)) return false
        return connection().async().pexpire(key(agentId, cursor), retention.inWholeMilliseconds).awaitRedisCancellable()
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
