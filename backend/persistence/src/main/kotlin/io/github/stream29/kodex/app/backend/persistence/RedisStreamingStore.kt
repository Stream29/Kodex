package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentruntime.contract.TurnStreamInitializationUnavailable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.TurnStreamRenewalResult
import io.github.stream29.kodex.agentturn.contract.TurnStreamSealResult
import io.github.stream29.kodex.agentturn.redis.DefaultTurnExecutionKeyPrefix
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamAppendResult
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamBatch
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingContentRetention
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.identity.currentUser
import kotlin.io.encoding.Base64
import io.lettuce.core.RedisBusyException
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.RedisConnectionStateListener
import io.lettuce.core.RedisException
import io.lettuce.core.RedisFuture
import io.lettuce.core.RedisLoadingException
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

public interface StreamingLogBackend {
    public val renewalIntervalMs: Long?
        get() = null

    public suspend fun initialize(agentId: AgentId, stream: TurnStream): Boolean

    public suspend fun appendBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        startOffset: ULong,
        payloads: List<String>,
    ): RedisTurnStreamAppendResult

    public suspend fun renew(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): TurnStreamRenewalResult

    public suspend fun sealStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        expectedState: TurnState.Active,
        nextState: TurnState.Active,
        commitIndex: Long,
        sealedThrough: Long,
        confirmedOffset: ULong,
    ): TurnStreamSealResult

    public suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean
}

/** Canonical v0.24.0 Redis streaming/preview cache root under [DefaultTurnExecutionKeyPrefix]. */
public const val DefaultTurnStreamingKeyPrefix: String = "$DefaultTurnExecutionKeyPrefix:streaming"

/** Derives the streaming/preview cache prefix under [turnKeyPrefix] (strictly fixed to v0.24.0 execution root). */
public fun turnStreamingKeyPrefix(turnKeyPrefix: String): String {
    val normalized = turnKeyPrefix.trimEnd(':')
    require(normalized == DefaultTurnExecutionKeyPrefix) {
        "v0.24.0 Redis turnKeyPrefix is fixed to '$DefaultTurnExecutionKeyPrefix' " +
            "(refusing legacy or custom prefix '$normalized')."
    }
    return DefaultTurnStreamingKeyPrefix
}

/**
 * One append-only log per published flow, shared by all readers. TurnStore owns which flow is
 * current; Redis retention is not permission to replay an old generation or a replaced flow.
 * In particular, neither a raw Head change nor a provider's moving write CAS is a retirement.
 */
public class RedisStreamingStore(
    private val redis: SharedRedisClient,
    private val turnStore: RedisTurnStoreHandle,
    keyPrefix: String = DefaultTurnStreamingKeyPrefix,
    private val retention: Duration = StreamingContentRetention,
    private val readFallbackInterval: Duration = 1.seconds,
    private val bus: RedisPubSubBus = redis.bus,
) : StreamingLogBackend, AutoCloseable {
    private val keyPrefix = keyPrefix.trimEnd(':')
    private val retentionMs: Long = retention.inWholeMilliseconds
    private val closed = CompletableDeferred<Unit>()

    override val renewalIntervalMs: Long = (retentionMs / 3L).coerceAtLeast(1L)

    init {
        require(this.keyPrefix == DefaultTurnStreamingKeyPrefix) {
            "v0.24.0 RedisStreamingStore keyPrefix is fixed to '$DefaultTurnStreamingKeyPrefix' " +
                "(refusing legacy or custom prefix '${this.keyPrefix}')."
        }
        require(retentionMs > 0 && readFallbackInterval.isPositive())
    }

    /**
     * Allocate the preview log header before publishing RequestLlm(stream). Never reuse a flow ID,
     * including on retry. Transient connection or command failures before registration surface as
     * [TurnStreamInitializationUnavailable]. The owner must recheck its lease and request phase.
     */
    override suspend fun initialize(agentId: AgentId, stream: TurnStream): Boolean {
        val key = key(agentId, stream.streamingCursor())
        val keys = arrayOf(key)
        val args = arrayOf(retentionMs.toString())
        return try {
            val conn = connection()
            val disconnected = AtomicBoolean(false)
            val inFlight = AtomicReference<RedisFuture<Long>?>(null)
            val listener = object : RedisConnectionStateListener {
                override fun onRedisDisconnected(connection: RedisChannelHandler<*, *>) {
                    disconnected.set(true)
                    inFlight.get()?.cancel(false)
                }
            }
            conn.addListener(listener)
            try {
                suspend fun evalOnce(invoke: () -> RedisFuture<Long>): Long? {
                    if (disconnected.get()) throw ClosedChannelException()
                    val future = invoke()
                    inFlight.set(future)
                    if (disconnected.get()) {
                        future.cancel(false)
                        throw ClosedChannelException()
                    }
                    return try {
                        future.awaitRedisCancellable()
                    } finally {
                        inFlight.compareAndSet(future, null)
                    }
                }
                val result = try {
                    evalOnce { conn.async().evalsha(initializeStreaming.sha1, ScriptOutputType.INTEGER, keys, *args) }
                } catch (_: RedisNoScriptException) {
                    evalOnce { conn.async().eval(initializeStreaming.source, ScriptOutputType.INTEGER, keys, *args) }
                }
                if (result != 1L && disconnected.get()) throw ClosedChannelException()
                result == 1L
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (disconnected.get()) throw ClosedChannelException()
                throw cancelled
            } finally {
                conn.removeListener(listener)
            }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (!Thread.currentThread().isInterrupted &&
                !closed.isCompleted && !redis.isClosed &&
                failure.isTransientInitializationFailure()
            ) {
                throw TurnStreamInitializationUnavailable(cause = failure)
            }
            throw failure
        }
    }

    /**
     * Appends an already bounded, frozen batch unchanged in one 64-bit-safe Lua RTT, fenced by
     * `(agentId, leaseId, flowId)`. Never split or re-encode a retry.
     */
    override suspend fun appendBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        startOffset: ULong,
        payloads: List<String>,
    ): RedisTurnStreamAppendResult {
        return appendEncoded(agentId, leaseId, stream.streamingCursor(startOffset), payloads)
    }

    private suspend fun appendEncoded(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        cursor: StreamingCursor,
        payloads: List<String>,
    ): RedisTurnStreamAppendResult {
        currentCoroutineContext().ensureActive()
        val key = key(agentId, cursor)
        return turnStore.appendTurnStreamBatch(
            agentId = agentId,
            leaseId = leaseId,
            flowId = cursor.flowId,
            streamKey = key,
            wakeupChannel = wakeup(key),
            startOffset = cursor.offset,
            payloads = payloads,
            retentionMs = retentionMs,
        )
    }

    /** Renews the active segment independently of the turn lease heartbeat, even while silent. */
    override suspend fun renew(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
    ): TurnStreamRenewalResult =
        turnStore.renewTurnStream(
            agentId = agentId,
            leaseId = leaseId,
            flowId = stream.flowId,
            streamKey = key(agentId, stream.streamingCursor()),
            retentionMs = retentionMs,
        )

    /** Atomically transitions the active writable segment to a sealed read-only tail segment. */
    override suspend fun sealStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        expectedState: TurnState.Active,
        nextState: TurnState.Active,
        commitIndex: Long,
        sealedThrough: Long,
        confirmedOffset: ULong,
    ): TurnStreamSealResult {
        val key = key(agentId, stream.streamingCursor())
        return turnStore.sealTurnStream(
            agentId = agentId,
            leaseId = leaseId,
            stream = stream,
            streamKey = key,
            wakeupChannel = wakeup(key),
            expectedState = expectedState,
            nextState = nextState,
            commitIndex = commitIndex,
            sealedThrough = sealedThrough,
            confirmedOffset = confirmedOffset,
        )
    }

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

    /** Resume at [cursor] and drain the retained deltas before emitting the sealed stream's final frame. */
    public fun follow(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> = flow {
        val key = key(agentId, cursor)
        bus.withSubscription(wakeup(key), Channel.CONFLATED, BufferOverflow.SUSPEND, until = closed) { notifications ->
            // Subscribe before the atomic eligibility and high-water read; notifications carry no content or cursor.
            suspend fun readAtomicOrNull(offset: ULong): RedisTurnStreamBatch? {
                currentCoroutineContext().ensureActive()
                if (closed.isCompleted) return null
                val read = turnStore.readTurnStreamBatch(agentId, key, cursor.flowId, offset)
                currentCoroutineContext().ensureActive()
                if (closed.isCompleted) return null
                if (read == null) rejectBusiness(BusinessErrorCode.STREAM_NOT_CURRENT)
                requireCurrent(read.stream, cursor)
                if (read.tailOffset == null) rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                return read
            }
            val initial = readAtomicOrNull(ULong.MAX_VALUE) ?: return@withSubscription
            var highWater = checkNotNull(initial.tailOffset)
            if (cursor.offset > highWater) rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
            emit(StreamingContentFrame.Snapshot(cursor))
            var next = cursor.offset
            while (!closed.isCompleted) {
                val read = readAtomicOrNull(next) ?: break
                val observedTail = checkNotNull(read.tailOffset)
                val sealed = read.sealed
                if (sealed != null && (next > sealed.finalOffset || observedTail != sealed.finalOffset)) {
                    rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                }
                if (observedTail > highWater) highWater = observedTail
                val batch = read.rows ?: rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                if (batch.isNotEmpty()) {
                    var end = next
                    val deltas = batch.map { row ->
                        currentCoroutineContext().ensureActive()
                        val sequence = sequence(row.id)
                        if (end == ULong.MAX_VALUE || sequence != end + 1uL) {
                            rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                        }
                        if (sealed != null && sequence > sealed.finalOffset) {
                            rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                        }
                        end = sequence
                        BusinessJson.decode(StreamingDelta.serializer(), row.delta)
                    }
                    var sent = 0
                    while (sent < deltas.size) {
                        val frame = nextStreamingFrame(cursor.copy(offset = next), deltas.subList(sent, deltas.size))
                        // A previous emit may have suspended. At the maximum offset the same read
                        // checks eligibility and retention without fetching the page again.
                        if (sent != 0) {
                            val check = readAtomicOrNull(ULong.MAX_VALUE) ?: return@withSubscription
                            if (check.rows == null) rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                        }
                        currentCoroutineContext().ensureActive()
                        if (closed.isCompleted) return@withSubscription
                        if (frame == null) throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT)
                        emit(frame)
                        sent += frame.deltas.size
                        next += frame.deltas.size.toULong()
                    }
                } else {
                    if (sealed != null) {
                        if (next < sealed.finalOffset) rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                        currentCoroutineContext().ensureActive()
                        if (closed.isCompleted) return@withSubscription
                        emit(
                            StreamingContentFrame.Finished(
                                cursor = cursor.copy(offset = sealed.finalOffset),
                                commitIndex = sealed.commitIndex,
                                sealedThrough = sealed.sealedThrough,
                            ),
                        )
                        break
                    }
                    if (next < highWater) rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED)
                    // Lost pub/sub messages and changes to TurnState are repaired even with no
                    // subsequent append. Readers never refresh retention.
                    val notification = withTimeoutOrNull(readFallbackInterval) { notifications.receiveCatching() }
                    if (notification?.isClosed == true) break
                }
            }
        }
    }.catch { failure ->
        currentCoroutineContext().ensureActive()
        if (!closed.isCompleted && !redis.isClosed &&
            (failure is TimeoutCancellationException || failure.isTransientReadFailure())
        ) {
            throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, cause = failure)
        }
        throw failure
    }

    private fun Throwable.isTransientReadFailure(): Boolean {
        if (hasTransientReadFailureType()) return true
        if (this !is RedisConnectionException) return false
        return connectionFailureCause()?.hasTransientReadFailureType() == true
    }

    private fun Throwable.hasTransientReadFailureType(): Boolean =
        hasTransientTransportFailureType() || this is RedisBusyException || this is RedisLoadingException

    private fun Throwable.hasTransientTransportFailureType(): Boolean = when (this) {
        is RedisCommandTimeoutException,
        is ClosedChannelException -> true
        is SocketException -> this !is BindException
        else -> false
    }

    private fun Throwable.connectionFailureCause(): Throwable? {
        val cause = this.cause ?: return null
        return if (cause is CompletionException) cause.cause else cause
    }

    private fun Throwable.isTransientInitializationFailure(): Boolean {
        val seen = HashSet<Throwable>()
        var current: Throwable? = this
        while (current != null && seen.add(current)) {
            val failure = current
            if (failure is ClosedByInterruptException) return false
            if (failure.hasTransientTransportFailureType() || failure is SocketTimeoutException) return true
            current = when (failure) {
                is RedisConnectionException -> failure.connectionFailureCause()
                is CompletionException, is ExecutionException -> failure.cause
                is RedisException -> if (failure::class == RedisException::class) failure.cause else null
                else -> null
            }
        }
        return false
    }

    private fun requireCurrent(stream: TurnStream?, cursor: StreamingCursor) {
        if (stream?.streamingCursor(cursor.offset) != cursor) rejectBusiness(BusinessErrorCode.STREAM_NOT_CURRENT)
    }

    // Explicit same-tenant subscriptions are allowed; the wakeup address derives from this same key.
    private fun key(agentId: AgentId, cursor: StreamingCursor): String {
        val tenant = Base64.UrlSafe.encode(currentUser().tenantId.value.encodeToByteArray())
        return "$keyPrefix:tenant:$tenant:${agentId.value}:${cursor.revertClock.value}:${cursor.turnClock.value}:${cursor.flowId}"
    }

    private fun wakeup(key: String): String = "$key:wakeup"
    private fun sequence(id: String): ULong {
        val value = id.removePrefix("1-").toULong()
        check(id == "1-$value") { "Invalid streaming log ID: $id" }
        return value
    }

    private suspend fun connection(): StatefulRedisConnection<String, String> {
        check(!closed.isCompleted) { "Streaming store is closed." }
        return redis.connectStrings()
    }

    override fun close() {
        closed.complete(Unit)
    }
}
