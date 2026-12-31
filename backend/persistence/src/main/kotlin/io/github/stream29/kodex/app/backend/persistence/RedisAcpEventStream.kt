package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.Json

/**
 * Bounded per-call Redis event stream used ONLY for cross-replica delivery.
 * Same-replica calls deliver chunks directly in memory without touching Redis streams.
 *
 * Guarantees atomic contiguous `chunkSeq` append/dedupe, bounded credit window
 * (`AcpStreamCreditWindowChunks`), cumulative consumer ack with `XDEL` trim,
 * lease-bound TTL renewal, and exact-identity cleanup.
 */
internal class RedisAcpEventStream(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    private val prefix: String,
    private val windowChunks: Int = AcpStreamCreditWindowChunks,
) {
    init {
        require(windowChunks > 0) { "windowChunks must be positive." }
    }

    enum class AppendResult { Ok, Duplicate, Gap, Full, Closed }

    sealed interface ReadResult {
        data class Chunks(val entries: List<Pair<String, EnvironmentControlFrame.AcpLocalEventChunk>>) : ReadResult
        data object Gap : ReadResult
        data object Gone : ReadResult
    }

    data class OwnerAckState(val ackedChunks: Long, val closed: Boolean, val gone: Boolean)

    private fun baseKey(binding: AcpCallBinding): String =
        "$prefix:ev:{${binding.call.agentId.value}}:${binding.call.callId.value}"

    private fun streamKey(binding: AcpCallBinding): String = "${baseKey(binding)}:stream"
    private fun metaKey(binding: AcpCallBinding): String = "${baseKey(binding)}:meta"
    fun notifyChannel(binding: AcpCallBinding): String = "${baseKey(binding)}:notify"
    fun ackChannel(binding: AcpCallBinding): String = "${baseKey(binding)}:ack"

    suspend fun create(owner: EnvironmentOwner, binding: AcpCallBinding, ttlMillis: Long): Boolean {
        require(ttlMillis > 0L)
        val encodedOwner = Json.encodeToString(owner)
        val result = redis.connectStrings().evalLuaScript<String, String, String>(
            createEventStream,
            ScriptOutputType.VALUE,
            arrayOf(metaKey(binding), streamKey(binding)),
            arrayOf(encodedOwner, binding.call.turnLeaseId, binding.attachmentGeneration.toString(), ttlMillis.toString()),
        )
        return result == "ok"
    }

    suspend fun append(
        owner: EnvironmentOwner,
        binding: AcpCallBinding,
        chunk: EnvironmentControlFrame.AcpLocalEventChunk,
        ttlMillis: Long,
    ): AppendResult {
        require(ttlMillis > 0L)
        val encodedOwner = Json.encodeToString(owner)
        val encodedChunk = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), chunk)
        val result = redis.connectStrings().evalLuaScript<String, String, String>(
            appendEventChunk,
            ScriptOutputType.VALUE,
            arrayOf(metaKey(binding), streamKey(binding)),
            arrayOf(
                encodedOwner,
                binding.call.turnLeaseId,
                binding.attachmentGeneration.toString(),
                chunk.chunkSeq.toString(),
                if (chunk.terminal && chunk.isLastChunk) "1" else "0",
                windowChunks.toString(),
                ttlMillis.toString(),
                encodedChunk,
                notifyChannel(binding),
            ),
        )
        return when (result) {
            "ok" -> AppendResult.Ok
            "dup" -> AppendResult.Duplicate
            "gap" -> AppendResult.Gap
            "full" -> AppendResult.Full
            else -> AppendResult.Closed
        }
    }

    suspend fun read(
        binding: AcpCallBinding,
        afterChunkSeq: Long,
        limit: Int = windowChunks,
    ): ReadResult {
        val row = redis.connectStrings().evalLuaScript<String, String, List<String>>(
            readEventChunks,
            ScriptOutputType.MULTI,
            arrayOf(metaKey(binding), streamKey(binding)),
            arrayOf(
                binding.call.turnLeaseId,
                binding.attachmentGeneration.toString(),
                afterChunkSeq.toString(),
                limit.coerceIn(1, windowChunks).toString(),
            ),
        ).orEmpty()
        if (row.isEmpty() || row[0] == "gone") return ReadResult.Gone
        if (row[0] == "gap") return ReadResult.Gap
        if (row[0] != "ok") return ReadResult.Gone
        val parsed = ArrayList<Pair<String, EnvironmentControlFrame.AcpLocalEventChunk>>((row.size - 1) / 2)
        var i = 1
        while (i + 1 < row.size) {
            val entryId = row[i]
            val json = row[i + 1]
            val frame = EnvironmentControlJson.decodeFromString(EnvironmentControlFrame.serializer(), json)
            if (frame !is EnvironmentControlFrame.AcpLocalEventChunk) return ReadResult.Gap
            parsed.add(entryId to frame)
            i += 2
        }
        return ReadResult.Chunks(parsed)
    }

    suspend fun ackAndTrim(
        binding: AcpCallBinding,
        ackedChunks: Long,
        entryIds: List<String>,
        ttlMillis: Long,
    ): Boolean {
        if (ackedChunks <= 0L) return false
        val args = ArrayList<String>(5 + entryIds.size)
        args.add(binding.call.turnLeaseId)
        args.add(binding.attachmentGeneration.toString())
        args.add(ackedChunks.toString())
        args.add(ttlMillis.coerceAtLeast(1L).toString())
        args.add(ackChannel(binding))
        args.addAll(entryIds)
        val result = redis.connectStrings().evalLuaScript<String, String, String>(
            ackEventChunks,
            ScriptOutputType.VALUE,
            arrayOf(metaKey(binding), streamKey(binding)),
            args.toTypedArray(),
        )
        return result == "ok"
    }

    suspend fun readAckAndRenew(
        owner: EnvironmentOwner,
        binding: AcpCallBinding,
        ttlMillis: Long,
    ): OwnerAckState {
        val row = redis.connectStrings().evalLuaScript<String, String, List<String>>(
            readOwnerAckAndRenew,
            ScriptOutputType.MULTI,
            arrayOf(metaKey(binding), streamKey(binding)),
            arrayOf(
                Json.encodeToString(owner),
                binding.call.turnLeaseId,
                binding.attachmentGeneration.toString(),
                ttlMillis.coerceAtLeast(1L).toString(),
            ),
        ).orEmpty()
        if (row.size != 2 || row[0] == "gone") return OwnerAckState(0L, closed = true, gone = true)
        return OwnerAckState(
            ackedChunks = row[1].toLongOrNull() ?: 0L,
            closed = row[0] == "closed",
            gone = false,
        )
    }

    suspend fun cleanup(owner: EnvironmentOwner?, binding: AcpCallBinding, matchAnyAttachment: Boolean = false) {
        redis.connectStrings().evalLuaScript<String, String, String>(
            cleanupEventStream,
            ScriptOutputType.VALUE,
            arrayOf(metaKey(binding), streamKey(binding)),
            arrayOf(
                owner?.let { Json.encodeToString(it) }.orEmpty(),
                binding.call.turnLeaseId,
                if (matchAnyAttachment) "" else binding.attachmentGeneration.toString(),
                notifyChannel(binding),
            ),
        )
    }

    suspend fun <T> withNotifySubscription(
        binding: AcpCallBinding,
        block: suspend (ReceiveChannel<*>) -> T,
    ): T = bus.withSubscription(notifyChannel(binding), capacity = 1, block = block)

    suspend fun <T> withAckSubscription(
        binding: AcpCallBinding,
        block: suspend (ReceiveChannel<*>) -> T,
    ): T = bus.withSubscription(ackChannel(binding), capacity = 1, block = block)
}

private val createEventStream = RedisLuaScript(
    """
    local meta, stream = unpack(KEYS)
    local owner, lease, attachment, ttl = unpack(ARGV)
    if redis.call('EXISTS', meta) == 1 then
        if redis.call('HGET', meta, 'owner') == owner
            and redis.call('HGET', meta, 'lease') == lease
            and redis.call('HGET', meta, 'attachment') == attachment then
            redis.call('PEXPIRE', meta, ttl)
            redis.call('PEXPIRE', stream, ttl)
            return 'ok'
        end
        return 'conflict'
    end
    redis.call('HSET', meta, 'owner', owner, 'lease', lease, 'attachment', attachment,
        'lastSeq', '0', 'ackedSeq', '0', 'closed', '0')
    redis.call('PEXPIRE', meta, ttl)
    return 'ok'
    """.trimIndent(),
)

private val appendEventChunk = RedisLuaScript(
    """
    local meta, stream = unpack(KEYS)
    local owner, lease, attachment, seqStr, isTerminal, windowStr, ttl, payload, notify = unpack(ARGV)
    local m = redis.call('HMGET', meta, 'owner', 'lease', 'attachment', 'lastSeq', 'ackedSeq', 'closed')
    if not m[1] or m[1] ~= owner or m[2] ~= lease or m[3] ~= attachment or m[6] == '1' then
        return 'closed'
    end
    local seq = tonumber(seqStr)
    local lastSeq = tonumber(m[4] or '0')
    local ackedSeq = tonumber(m[5] or '0')
    local window = tonumber(windowStr)
    if seq <= lastSeq then return 'dup' end
    if seq ~= lastSeq + 1 then return 'gap' end
    if lastSeq - ackedSeq >= window then return 'full' end
    redis.call('XADD', stream, '*', 'seq', seqStr, 'payload', payload)
    redis.call('HSET', meta, 'lastSeq', seqStr)
    if isTerminal == '1' then
        redis.call('HSET', meta, 'terminalSeq', seqStr, 'closed', '1')
    end
    redis.call('PEXPIRE', meta, ttl)
    redis.call('PEXPIRE', stream, ttl)
    redis.call('PUBLISH', notify, '1')
    return 'ok'
    """.trimIndent(),
)

private val readEventChunks = RedisLuaScript(
    """
    local meta, stream = unpack(KEYS)
    local lease, attachment, afterStr, limitStr = unpack(ARGV)
    local m = redis.call('HMGET', meta, 'lease', 'attachment', 'ackedSeq')
    if not m[1] or m[1] ~= lease or m[2] ~= attachment then
        return {'gone'}
    end
    local afterSeq = tonumber(afterStr)
    local limit = tonumber(limitStr)
    local entries = redis.call('XRANGE', stream, '-', '+', 'COUNT', limit)
    local out = {'ok'}
    local expected = afterSeq + 1
    local firstChecked = false
    for i = 1, #entries do
        local id = entries[i][1]
        local fields = {}
        for j = 1, #entries[i][2], 2 do fields[entries[i][2][j]] = entries[i][2][j + 1] end
        local seq = tonumber(fields.seq or '-1')
        if seq > afterSeq then
            if not firstChecked then
                if seq > expected then return {'gap'} end
                firstChecked = true
            elseif seq ~= expected then
                return {'gap'}
            end
            table.insert(out, id)
            table.insert(out, fields.payload)
            expected = seq + 1
        end
    end
    return out
    """.trimIndent(),
)

private val ackEventChunks = RedisLuaScript(
    """
    local meta, stream = unpack(KEYS)
    local lease, attachment, ackStr, ttl, ackChan = unpack(ARGV)
    local m = redis.call('HMGET', meta, 'lease', 'attachment', 'ackedSeq', 'lastSeq')
    if not m[1] or m[1] ~= lease or m[2] ~= attachment then
        return 'gone'
    end
    local newAck = tonumber(ackStr)
    local curAck = tonumber(m[3] or '0')
    local lastSeq = tonumber(m[4] or '0')
    if newAck > lastSeq then newAck = lastSeq end
    if newAck > curAck then
        redis.call('HSET', meta, 'ackedSeq', string.format('%.0f', newAck))
        for i = 6, #ARGV do
            redis.call('XDEL', stream, ARGV[i])
        end
        redis.call('PEXPIRE', meta, ttl)
        redis.call('PEXPIRE', stream, ttl)
        redis.call('PUBLISH', ackChan, string.format('%.0f', newAck))
    end
    return 'ok'
    """.trimIndent(),
)

private val readOwnerAckAndRenew = RedisLuaScript(
    """
    local meta, stream = unpack(KEYS)
    local owner, lease, attachment, ttl = unpack(ARGV)
    local m = redis.call('HMGET', meta, 'owner', 'lease', 'attachment', 'ackedSeq', 'closed')
    if not m[1] or m[1] ~= owner or m[2] ~= lease or m[3] ~= attachment then
        return {'gone', '0'}
    end
    redis.call('PEXPIRE', meta, ttl)
    redis.call('PEXPIRE', stream, ttl)
    return {m[5] == '1' and 'closed' or 'open', m[4] or '0'}
    """.trimIndent(),
)

private val cleanupEventStream = RedisLuaScript(
    """
    local meta, stream = unpack(KEYS)
    local owner, lease, attachment, notify = unpack(ARGV)
    local m = redis.call('HMGET', meta, 'owner', 'lease', 'attachment')
    if not m[1] or m[2] ~= lease or (attachment ~= '' and m[3] ~= attachment) then
        return 'skip'
    end
    if owner ~= '' and m[1] ~= owner then
        return 'skip'
    end
    redis.call('DEL', meta, stream)
    if notify and notify ~= '' then
        redis.call('PUBLISH', notify, '1')
    end
    return 'ok'
    """.trimIndent(),
)
