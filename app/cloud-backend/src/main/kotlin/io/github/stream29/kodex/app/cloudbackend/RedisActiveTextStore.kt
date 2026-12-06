package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.ActiveTextAbsoluteRetention
import io.github.stream29.kodex.rpc.models.ActiveTextIdleRetention
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFields
import io.github.stream29.kodex.rpc.models.ActiveTextMaxOutputBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxInstanceBytes
import io.github.stream29.kodex.rpc.models.ActiveTextReadFallbackInterval
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.server.ActiveTextAppendResult
import io.github.stream29.kodex.rpc.server.ActiveTextInitResult
import io.github.stream29.kodex.rpc.server.ActiveTextSink
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

private val activeTextLogger = KotlinLogging.logger {}

/**
 * Redis String + UTF-8 byte offset store for active model output fields.
 *
 * Enforces bounded per-field, per-output, and per-instance budgets atomically via Lua scripts,
 * uses [RedisPubSubBus] for non-blocking coalesced wakeups with a bounded fallback poll, and
 * never extends retention TTLs on reads.
 */
internal class RedisActiveTextStore(
    private val sharedClient: SharedRedisClient,
    private val keyPrefix: String = DEFAULT_KEY_PREFIX,
    private val maxFieldBytes: Int = ActiveTextMaxFieldBytes,
    private val maxOutputBytes: Int = ActiveTextMaxOutputBytes,
    private val maxFields: Int = ActiveTextMaxFields,
    private val maxInstanceBytes: Long = ActiveTextMaxInstanceBytes.toLong(),
    private val idleRetention: Duration = ActiveTextIdleRetention,
    private val absoluteRetention: Duration = ActiveTextAbsoluteRetention,
    private val readFallbackInterval: Duration = ActiveTextReadFallbackInterval,
    private val maxChunkBytes: Int = ActiveTextMaxChunkBytes,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    sharedPubSub: RedisPubSubBus? = null,
) : ActiveTextSink, AutoCloseable {
    init {
        require(keyPrefix.trimEnd(':').isNotBlank()) { "keyPrefix must not be blank" }
        require(maxFieldBytes > 0) { "maxFieldBytes must be positive" }
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
        require(maxFields > 0) { "maxFields must be positive" }
        require(maxInstanceBytes > 0L) { "maxInstanceBytes must be positive" }
        require(idleRetention.isPositive()) { "idleRetention must be positive" }
        require(absoluteRetention.isPositive()) { "absoluteRetention must be positive" }
        require(readFallbackInterval.isPositive()) { "readFallbackInterval must be positive" }
        require(maxChunkBytes >= 4) { "maxChunkBytes must accommodate at least one UTF-8 scalar" }
    }

    private val closed = AtomicBoolean(false)
    private val connectionMutex = Mutex()
    @Volatile
    private var bytesConnection: StatefulRedisConnection<ByteArray, ByteArray>? = null
    private val ownedPubSub = if (sharedPubSub == null) RedisPubSubBus(sharedClient) else null
    private val pubSubBus = sharedPubSub ?: checkNotNull(ownedPubSub)

    sealed interface CursorValidation {
        data object Valid : CursorValidation
        data object NotRetained : CursorValidation
        data object OffsetOutOfRange : CursorValidation
        data object OffsetNotUtf8Boundary : CursorValidation
    }

    override suspend fun initPart(
        agentId: AgentId,
        nonce: Long,
        ownerEpoch: Long,
        textKey: TextKey,
        initialUtf8: ByteArray,
    ): ActiveTextInitResult {
        if (closed.get()) return ActiveTextInitResult.Rejected
        val member = memberId(agentId, nonce, textKey)
        val keys = arrayOf(
            bufKey(agentId, nonce, textKey),
            metaKey(agentId, nonce, textKey),
            outKey(agentId, nonce),
            expiriesKey(),
            sizesKey(),
            totalBytesKey(),
        )
        val args = arrayOf(
            ownerEpoch.toString().encodeToByteArray(),
            nowMs().toString().encodeToByteArray(),
            idleRetention.inWholeMilliseconds.toString().encodeToByteArray(),
            absoluteRetention.inWholeMilliseconds.toString().encodeToByteArray(),
            maxFieldBytes.toString().encodeToByteArray(),
            maxOutputBytes.toString().encodeToByteArray(),
            maxFields.toString().encodeToByteArray(),
            maxInstanceBytes.toString().encodeToByteArray(),
            member.encodeToByteArray(),
            initialUtf8,
        )
        return try {
            val code = getBytesConnection().evalLuaScript<ByteArray, ByteArray, Long>(
                LUA_INIT_PART,
                ScriptOutputType.INTEGER,
                keys,
                args,
            ) ?: -2L
            when {
                code >= 0L -> ActiveTextInitResult.Initialized
                code == -1L -> ActiveTextInitResult.Collision
                else -> ActiveTextInitResult.Rejected
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            activeTextLogger.warn(failure) { "ActiveText initPart failed for agent=${agentId.value} nonce=$nonce" }
            ActiveTextInitResult.Rejected
        }
    }

    override suspend fun appendPart(
        agentId: AgentId,
        nonce: Long,
        ownerEpoch: Long,
        textKey: TextKey,
        expectedOffset: Long,
        deltaUtf8: ByteArray,
    ): ActiveTextAppendResult {
        if (closed.get()) return ActiveTextAppendResult.Rejected
        val member = memberId(agentId, nonce, textKey)
        val keys = arrayOf(
            bufKey(agentId, nonce, textKey),
            metaKey(agentId, nonce, textKey),
            outKey(agentId, nonce),
            expiriesKey(),
            sizesKey(),
            totalBytesKey(),
        )
        val args = arrayOf(
            ownerEpoch.toString().encodeToByteArray(),
            nowMs().toString().encodeToByteArray(),
            idleRetention.inWholeMilliseconds.toString().encodeToByteArray(),
            expectedOffset.toString().encodeToByteArray(),
            maxFieldBytes.toString().encodeToByteArray(),
            maxOutputBytes.toString().encodeToByteArray(),
            maxInstanceBytes.toString().encodeToByteArray(),
            member.encodeToByteArray(),
            pubSubChannel(agentId, nonce, textKey).encodeToByteArray(),
            deltaUtf8,
        )
        return try {
            val result = getBytesConnection().evalLuaScript<ByteArray, ByteArray, Long>(
                LUA_APPEND_PART,
                ScriptOutputType.INTEGER,
                keys,
                args,
            ) ?: -1L
            if (result >= 0L) ActiveTextAppendResult.Appended(result) else ActiveTextAppendResult.Rejected
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            activeTextLogger.warn(failure) { "ActiveText appendPart failed for agent=${agentId.value} nonce=$nonce" }
            ActiveTextAppendResult.Rejected
        }
    }

    override suspend fun deactivatePart(
        agentId: AgentId,
        nonce: Long,
        ownerEpoch: Long,
        textKey: TextKey,
    ) {
        if (closed.get()) return
        runCatching {
            val keys = arrayOf(
                metaKey(agentId, nonce, textKey),
                outKey(agentId, nonce),
            )
            val args = arrayOf(ownerEpoch.toString().encodeToByteArray())
            getBytesConnection().evalLuaScript<ByteArray, ByteArray, Long>(
                LUA_DEACTIVATE_PART,
                ScriptOutputType.INTEGER,
                keys,
                args,
            )
        }
    }

    suspend fun validateCursor(
        agentId: AgentId,
        nonce: Long,
        textKey: TextKey,
        offset: UInt,
    ): CursorValidation = when (val read = readRange(agentId, nonce, textKey, offset.toLong(), chunkLimit = 0)) {
        is ReadRangeResult.Chunk -> CursorValidation.Valid
        ReadRangeResult.NotRetained -> CursorValidation.NotRetained
        ReadRangeResult.OffsetOutOfRange -> CursorValidation.OffsetOutOfRange
        ReadRangeResult.OffsetNotUtf8Boundary -> CursorValidation.OffsetNotUtf8Boundary
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun follow(
        agentId: AgentId,
        nonce: Long,
        textKey: TextKey,
        startOffset: UInt,
        detached: CompletableDeferred<Throwable>,
        isStillCurrent: suspend () -> Boolean,
    ): Flow<String> = flow {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        val channelName = pubSubChannel(agentId, nonce, textKey)
        try {
            pubSubBus.withSubscription(
                channelName = channelName,
                capacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            ) { updates ->
                var cursor = startOffset.toLong()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (detached.isCompleted) throw detached.await()

                    // Drain all buffered chunks up to the current tail in bounded UTF-8 slices.
                    while (true) {
                        if (detached.isCompleted) throw detached.await()
                        when (val read = readRange(agentId, nonce, textKey, cursor, maxChunkBytes)) {
                            is ReadRangeResult.Chunk -> {
                                if (read.bytes.isNotEmpty()) {
                                    val text = try {
                                        read.bytes.decodeToString(throwOnInvalidSequence = true)
                                    } catch (_: CharacterCodingException) {
                                        throw BusinessRejected(BusinessErrorCode.OUTPUT_NOT_RETAINED)
                                    }
                                    emit(text)
                                    cursor += read.bytes.size.toLong()
                                }
                                if (cursor >= read.totalLength) break
                            }
                            ReadRangeResult.NotRetained -> {
                                if (detached.isCompleted) throw detached.await()
                                if (!isStillCurrent()) throw BusinessRejected(BusinessErrorCode.OUTPUT_NOT_CURRENT)
                                throw BusinessRejected(BusinessErrorCode.OUTPUT_NOT_RETAINED)
                            }
                            ReadRangeResult.OffsetOutOfRange -> throw BusinessRejected(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
                            ReadRangeResult.OffsetNotUtf8Boundary -> throw BusinessRejected(BusinessErrorCode.OFFSET_NOT_UTF8_BOUNDARY)
                        }
                    }

                    // At current tail: wait for state detachment, Pub/Sub wakeup, or bounded fallback poll.
                    val wakeup = select<Wakeup> {
                        detached.onAwait { Wakeup.Detached(it) }
                        updates.onReceiveCatching { result ->
                            if (result.isClosed) Wakeup.ChannelClosed
                            else Wakeup.Event(result.getOrThrow())
                        }
                        onTimeout(readFallbackInterval.inWholeMilliseconds) { Wakeup.Timeout }
                    }
                    when (wakeup) {
                        is Wakeup.Detached -> throw wakeup.cause
                        Wakeup.ChannelClosed -> throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                        Wakeup.Timeout -> Unit
                        is Wakeup.Event -> when (val ev = wakeup.event) {
                            RedisPubSubEvent.Reconnected -> Unit
                            is RedisPubSubEvent.Message -> {
                                val notifiedOffset = ev.payload.toLongOrNull()
                                if (notifiedOffset != null && notifiedOffset <= cursor) {
                                    // Nothing new beyond cursor; wait again unless fallback checks retention.
                                    continue
                                }
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            throw rejected
        } catch (failure: Throwable) {
            activeTextLogger.warn(failure) { "ActiveText follow failed for agent=${agentId.value} nonce=$nonce" }
            throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        }
    }

    private sealed interface Wakeup {
        data class Detached(val cause: Throwable) : Wakeup
        data object ChannelClosed : Wakeup
        data object Timeout : Wakeup
        data class Event(val event: RedisPubSubEvent) : Wakeup
    }

    private sealed interface ReadRangeResult {
        data class Chunk(val bytes: ByteArray, val totalLength: Long) : ReadRangeResult
        data object NotRetained : ReadRangeResult
        data object OffsetOutOfRange : ReadRangeResult
        data object OffsetNotUtf8Boundary : ReadRangeResult
    }

    private suspend fun readRange(
        agentId: AgentId,
        nonce: Long,
        textKey: TextKey,
        offset: Long,
        chunkLimit: Int,
    ): ReadRangeResult {
        val keys = arrayOf(
            bufKey(agentId, nonce, textKey),
            metaKey(agentId, nonce, textKey),
        )
        val args = arrayOf(
            offset.toString().encodeToByteArray(),
            chunkLimit.toString().encodeToByteArray(),
            nowMs().toString().encodeToByteArray(),
        )
        val raw = try {
            getBytesConnection().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
                LUA_READ_RANGE,
                ScriptOutputType.MULTI,
                keys,
                args,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            activeTextLogger.warn(failure) { "ActiveText readRange failed for agent=${agentId.value} nonce=$nonce" }
            throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        } ?: throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)

        val status = (raw.getOrNull(0) as? Number)?.toLong() ?: -1L
        return when (status) {
            0L -> {
                val totalLen = (raw.getOrNull(1) as? Number)?.toLong() ?: 0L
                val bytes = (raw.getOrNull(2) as? ByteArray) ?: ByteArray(0)
                ReadRangeResult.Chunk(bytes, totalLen)
            }
            -1L -> ReadRangeResult.NotRetained
            -2L -> ReadRangeResult.OffsetOutOfRange
            -3L -> ReadRangeResult.OffsetNotUtf8Boundary
            else -> throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { ownedPubSub?.close() }
        bytesConnection?.let { conn ->
            bytesConnection = null
            runCatching { conn.closeAsync() }
        }
    }

    private suspend fun getBytesConnection(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        bytesConnection?.takeIf { it.isOpen }?.let { return it }
        return connectionMutex.withLock {
            if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
            bytesConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = sharedClient.connectBytes()
            if (closed.get()) {
                conn.closeAsync()
                throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
            }
            bytesConnection = conn
            conn
        }
    }

    private fun normalizedPrefix(): String = keyPrefix.trimEnd(':')
    private fun memberId(agentId: AgentId, nonce: Long, textKey: TextKey): String =
        "${agentId.value}:$nonce:${textKey.value}"
    private fun bufKey(agentId: AgentId, nonce: Long, textKey: TextKey): ByteArray =
        "${normalizedPrefix()}:buf:${agentId.value}:$nonce:${textKey.value}".encodeToByteArray()
    private fun metaKey(agentId: AgentId, nonce: Long, textKey: TextKey): ByteArray =
        "${normalizedPrefix()}:meta:${agentId.value}:$nonce:${textKey.value}".encodeToByteArray()
    private fun outKey(agentId: AgentId, nonce: Long): ByteArray =
        "${normalizedPrefix()}:out:${agentId.value}:$nonce".encodeToByteArray()
    private fun expiriesKey(): ByteArray = "${normalizedPrefix()}:instance:expiries".encodeToByteArray()
    private fun sizesKey(): ByteArray = "${normalizedPrefix()}:instance:sizes".encodeToByteArray()
    private fun totalBytesKey(): ByteArray = "${normalizedPrefix()}:instance:total_bytes".encodeToByteArray()
    private fun pubSubChannel(agentId: AgentId, nonce: Long, textKey: TextKey): String =
        "${normalizedPrefix()}:ch:${agentId.value}:$nonce:${textKey.value}"

    private companion object {
        private const val DEFAULT_KEY_PREFIX = "kodex:active-text"

        // KEYS: 1=buf, 2=meta, 3=out, 4=expiries, 5=sizes, 6=totalBytes
        // ARGV: 1=epoch, 2=nowMs, 3=idleMs, 4=absMs, 5=maxField, 6=maxOut, 7=maxFields, 8=maxInst, 9=member, 10=initBytes
        private val LUA_INIT_PART = RedisLuaScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 1 or redis.call('EXISTS', KEYS[2]) == 1 then
                return -1
            end
            local nowMs = tonumber(ARGV[2])
            local idleMs = tonumber(ARGV[3])
            local absMs = tonumber(ARGV[4])
            local maxField = tonumber(ARGV[5])
            local maxOut = tonumber(ARGV[6])
            local maxFields = tonumber(ARGV[7])
            local maxInst = tonumber(ARGV[8])
            local member = ARGV[9]
            local initBytes = ARGV[10]
            local initLen = #initBytes
            if initLen > maxField then
                return -2
            end
            local expired = redis.call('ZRANGEBYSCORE', KEYS[4], '-inf', ARGV[2], 'LIMIT', 0, 32)
            if #expired > 0 then
                local total = tonumber(redis.call('GET', KEYS[6]) or '0')
                for _, m in ipairs(expired) do
                    local sz = tonumber(redis.call('HGET', KEYS[5], m) or '0')
                    total = math.max(0, total - sz)
                    redis.call('HDEL', KEYS[5], m)
                    redis.call('ZREM', KEYS[4], m)
                end
                redis.call('SET', KEYS[6], tostring(total))
            end
            local outBytes = tonumber(redis.call('HGET', KEYS[3], 'bytes') or '0')
            local outFields = tonumber(redis.call('HGET', KEYS[3], 'active_fields') or '0')
            if outBytes + initLen > maxOut or outFields + 1 > maxFields then
                return -2
            end
            local instBytes = tonumber(redis.call('GET', KEYS[6]) or '0')
            if instBytes + initLen > maxInst then
                return -2
            end
            local ttlMs = math.min(idleMs, absMs)
            if ttlMs <= 0 then
                return -2
            end
            local deadlineMs = nowMs + absMs
            local idleDeadlineMs = nowMs + ttlMs
            redis.call('SET', KEYS[1], initBytes, 'PX', ttlMs)
            redis.call('HSET', KEYS[2], 'epoch', ARGV[1], 'deadlineMs', tostring(deadlineMs), 'idleDeadlineMs', tostring(idleDeadlineMs), 'deactivated', '0')
            redis.call('PEXPIRE', KEYS[2], ttlMs)
            redis.call('HSET', KEYS[3], 'bytes', tostring(outBytes + initLen), 'active_fields', tostring(outFields + 1))
            redis.call('PEXPIRE', KEYS[3], math.max(ttlMs, absMs))
            redis.call('ZADD', KEYS[4], idleDeadlineMs, member)
            redis.call('HSET', KEYS[5], member, tostring(initLen))
            redis.call('SET', KEYS[6], tostring(instBytes + initLen))
            return initLen
            """.trimIndent(),
        )

        // KEYS: 1=buf, 2=meta, 3=out, 4=expiries, 5=sizes, 6=totalBytes
        // ARGV: 1=epoch, 2=nowMs, 3=idleMs, 4=expectedOffset, 5=maxField, 6=maxOut, 7=maxInst, 8=member, 9=channel, 10=deltaBytes
        private val LUA_APPEND_PART = RedisLuaScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('EXISTS', KEYS[2]) == 0 then
                return -1
            end
            local storedEpoch = redis.call('HGET', KEYS[2], 'epoch')
            if storedEpoch ~= ARGV[1] then
                return -2
            end
            if redis.call('HGET', KEYS[2], 'deactivated') == '1' then
                return -2
            end
            local nowMs = tonumber(ARGV[2])
            local idleMs = tonumber(ARGV[3])
            local expectedOffset = tonumber(ARGV[4])
            local maxField = tonumber(ARGV[5])
            local maxOut = tonumber(ARGV[6])
            local maxInst = tonumber(ARGV[7])
            local member = ARGV[8]
            local channel = ARGV[9]
            local deltaBytes = ARGV[10]
            local curLen = redis.call('STRLEN', KEYS[1])
            if curLen ~= expectedOffset then
                return -3
            end
            local deadlineMs = tonumber(redis.call('HGET', KEYS[2], 'deadlineMs') or '0')
            local prevIdle = tonumber(redis.call('HGET', KEYS[2], 'idleDeadlineMs') or '0')
            local remainingAbs = deadlineMs - nowMs
            if remainingAbs <= 0 or nowMs >= prevIdle then
                return -1
            end
            local expired = redis.call('ZRANGEBYSCORE', KEYS[4], '-inf', ARGV[2], 'LIMIT', 0, 32)
            if #expired > 0 then
                local total = tonumber(redis.call('GET', KEYS[6]) or '0')
                for _, m in ipairs(expired) do
                    if m ~= member then
                        local sz = tonumber(redis.call('HGET', KEYS[5], m) or '0')
                        total = math.max(0, total - sz)
                        redis.call('HDEL', KEYS[5], m)
                        redis.call('ZREM', KEYS[4], m)
                    end
                end
                redis.call('SET', KEYS[6], tostring(total))
            end
            local deltaLen = #deltaBytes
            local newLen = curLen + deltaLen
            if newLen > maxField then
                return -4
            end
            local outBytes = tonumber(redis.call('HGET', KEYS[3], 'bytes') or '0')
            if outBytes + deltaLen > maxOut then
                return -4
            end
            local instBytes = tonumber(redis.call('GET', KEYS[6]) or '0')
            if instBytes + deltaLen > maxInst then
                return -4
            end
            local ttlMs = math.min(idleMs, remainingAbs)
            local idleDeadlineMs = nowMs + ttlMs
            if deltaLen > 0 then
                redis.call('APPEND', KEYS[1], deltaBytes)
            end
            redis.call('PEXPIRE', KEYS[1], ttlMs)
            redis.call('HSET', KEYS[2], 'idleDeadlineMs', tostring(idleDeadlineMs))
            redis.call('PEXPIRE', KEYS[2], ttlMs)
            redis.call('HSET', KEYS[3], 'bytes', tostring(outBytes + deltaLen))
            redis.call('PEXPIRE', KEYS[3], math.max(ttlMs, remainingAbs))
            redis.call('ZADD', KEYS[4], idleDeadlineMs, member)
            redis.call('HSET', KEYS[5], member, tostring(newLen))
            if deltaLen > 0 then
                redis.call('SET', KEYS[6], tostring(instBytes + deltaLen))
                redis.call('PUBLISH', channel, tostring(newLen))
            end
            return newLen
            """.trimIndent(),
        )

        // KEYS: 1=meta, 2=out
        // ARGV: 1=epoch
        private val LUA_DEACTIVATE_PART = RedisLuaScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 then
                return 0
            end
            if redis.call('HGET', KEYS[1], 'epoch') ~= ARGV[1] then
                return 0
            end
            if redis.call('HGET', KEYS[1], 'deactivated') == '1' then
                return 0
            end
            redis.call('HSET', KEYS[1], 'deactivated', '1')
            local cur = tonumber(redis.call('HGET', KEYS[2], 'active_fields') or '0')
            if cur > 0 then
                redis.call('HSET', KEYS[2], 'active_fields', tostring(cur - 1))
            end
            return 1
            """.trimIndent(),
        )

        // KEYS: 1=buf, 2=meta
        // ARGV: 1=offset, 2=maxChunkBytes, 3=nowMs
        private val LUA_READ_RANGE = RedisLuaScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('EXISTS', KEYS[2]) == 0 then
                return {-1}
            end
            local nowMs = tonumber(ARGV[3])
            local deadlineMs = tonumber(redis.call('HGET', KEYS[2], 'deadlineMs') or '0')
            local idleDeadlineMs = tonumber(redis.call('HGET', KEYS[2], 'idleDeadlineMs') or '0')
            if nowMs >= deadlineMs or nowMs >= idleDeadlineMs then
                return {-1}
            end
            local len = redis.call('STRLEN', KEYS[1])
            local offset = tonumber(ARGV[1])
            local maxChunk = tonumber(ARGV[2])
            if offset < 0 or offset > len then
                return {-2, len}
            end
            if offset < len then
                local firstByte = string.byte(redis.call('GETRANGE', KEYS[1], offset, offset))
                if firstByte >= 128 and firstByte < 192 then
                    return {-3, len}
                end
            end
            if maxChunk <= 0 or offset == len then
                return {0, len, ''}
            end
            local readEnd = math.min(len - 1, offset + maxChunk - 1)
            local chunk = redis.call('GETRANGE', KEYS[1], offset, readEnd)
            if readEnd < len - 1 then
                local nextByte = string.byte(redis.call('GETRANGE', KEYS[1], readEnd + 1, readEnd + 1))
                while nextByte >= 128 and nextByte < 192 and #chunk > 0 do
                    nextByte = string.byte(chunk, #chunk)
                    chunk = string.sub(chunk, 1, #chunk - 1)
                end
            end
            return {0, len, chunk}
            """.trimIndent(),
        )
    }
}
