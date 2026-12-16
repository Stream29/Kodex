package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/** One ordered writer and one reader per direction. The creator retires the pair with [Endpoint.cancel]. */
internal class RedisBoundedByteStream(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    private val namespace: String,
    private val replicaId: String,
) {
    sealed interface Claim {
        data class Accepted(val endpoint: Endpoint) : Claim
        data object Forbidden : Claim
        data object WrongDirection : Claim
        data object Gone : Claim
    }

    suspend fun create(
        id: String,
        owner: String,
        direction: String,
        generation: Long,
        creatorWrites: Boolean,
        ttl: Duration,
        metadata: String = "",
    ): Endpoint {
        require(id.isNotBlank() && owner.isNotBlank() && direction.isNotBlank())
        return acquire(id, generation) { token ->
            val result = invoke(
                id, token, generation, "create", owner.bytes(), direction.bytes(),
                (if (creatorWrites) "creator" else "peer").bytes(), ttl.leaseMillis(),
                metadata.bytes(),
            )
            check(result.status == "ok") { "Byte stream already exists." }
            Endpoint(id, generation, metadata, token)
        }
    }

    suspend fun claim(id: String, owner: String, direction: String, generation: Long? = null): Claim =
        acquire(id, generation) { token ->
            val result = invoke(id, token, generation, "claim", owner.bytes(), direction.bytes())
            when (result.status) {
                "ok" -> Claim.Accepted(Endpoint(id, result[1].decodeToString().toLong(), result[2].decodeToString(), token))
                "forbidden" -> Claim.Forbidden
                "direction" -> Claim.WrongDirection
                "gone" -> Claim.Gone
                else -> throw IOException("Unexpected byte stream claim response.")
            }
        }

    // Each acquisition has its own fence, even for a retry on the same replica and generation.
    private suspend fun <T> acquire(id: String, generation: Long?, block: suspend (String) -> T): T {
        val token = "$replicaId:${UUID.randomUUID()}"
        return try {
            block(token)
        } catch (failure: Throwable) {
            // The command may have reached Redis even when the caller never received its reply.
            runCatching { retire(id, token, generation) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private suspend fun retire(id: String, token: String, generation: Long?) {
        withContext(NonCancellable) { invoke(id, token, generation, "cancel") }
    }

    inner class Endpoint internal constructor(
        val id: String,
        val generation: Long,
        val metadata: String,
        private val token: String,
    ) {
        private val writeLock = Mutex()
        private val consuming = AtomicBoolean()
        private var nextSequence = 1L

        suspend fun awaitClaimed() {
            waitFor("state") { command("claimed") }
        }

        suspend fun isClaimed(): Boolean = command("claimed").status == "ok"

        /** Only the creating endpoint may extend a live stream's lease. */
        suspend fun renew(ttl: Duration) {
            command("renew", ttl.leaseMillis())
        }

        suspend fun send(bytes: ByteArray) = writeLock.withLock {
            require(bytes.isNotEmpty())
            for (offset in bytes.indices step ChunkBytes) {
                val chunk = if (bytes.size <= ChunkBytes) bytes
                else bytes.copyOfRange(offset, offset + minOf(ChunkBytes, bytes.size - offset))
                val sequence = nextSequence.toString().bytes()
                // The common case needs no subscription. Recheck after subscribe if blocked.
                if (command("push", sequence, chunk).status == "wait") {
                    waitFor("space") { command("push", sequence, chunk) }
                }
                nextSequence++
            }
        }

        suspend fun finish(receipt: String = "") = end("eof", receipt)

        suspend fun fail(reason: String) = end("err", reason)

        private suspend fun end(kind: String, receipt: String) {
            writeLock.withLock { command(kind, receipt.bytes()) }
        }

        /** The accepted chunk is acknowledged in the same round trip that fetches the next head. */
        suspend fun consume(sink: suspend (ByteArray) -> Unit): String {
            check(consuming.compareAndSet(false, true)) { "Byte stream already consumed." }
            return bus.withSubscription(channel("data"), capacity = 1) { events ->
                var accepted = byteArrayOf()
                var result = command("read", accepted)
                while (result.status != "eof") {
                    when (result.status) {
                        "data" -> {
                            sink(result[2])
                            accepted = result[1]
                        }
                        "wait" -> events.awaitChange(result)
                        "err" -> throw IOException(result[1].decodeToString())
                        else -> throw IOException("Unexpected byte stream read response.")
                    }
                    result = command("read", accepted)
                }
                result[1].decodeToString()
            }
        }

        /** Optional reader receipt, after downstream verification (e.g. HTTP flush and digest). */
        suspend fun complete(receipt: String) {
            command("complete", receipt.bytes())
        }

        suspend fun awaitCompletion(): String = waitFor("state") { command("receipt") }[1].decodeToString()

        suspend fun cancel() = retire(id, token, generation)

        suspend fun awaitCancellation(): Nothing {
            waitFor("state") { command("watch") }
            throw IOException("Byte stream closed.")
        }

        private fun channel(signal: String) = "$namespace:bytes:$id:$signal"

        private suspend fun command(op: String, vararg args: ByteArray): List<ByteArray> {
            val result = invoke(id, token, generation, op, *args)
            return when (result.status) {
                "ok", "data", "wait", "eof", "err" -> result
                "gone" -> throw IOException("Byte stream cancelled, expired or replaced.")
                else -> throw IOException("Byte stream rejected $op: ${result.status}.")
            }
        }

        private suspend fun waitFor(signal: String, read: suspend () -> List<ByteArray>) =
            bus.withSubscription(channel(signal), capacity = 1) { events ->
                var result = read()
                while (result.status == "wait") {
                    events.awaitChange(result)
                    result = read()
                }
                result
            }
    }

    private suspend fun ReceiveChannel<RedisPubSubEvent>.awaitChange(wait: List<ByteArray>) {
        // Lost or coalesced hints and key expiry must never leave a peer parked indefinitely.
        withTimeoutOrNull(minOf(1_000L, wait[1].decodeToString().toLong())) { receive() }
    }

    private suspend fun invoke(
        id: String,
        token: String,
        generation: Long?,
        op: String,
        vararg args: ByteArray,
    ): List<ByteArray> = redis.connectBytes().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
        streamCommand, ScriptOutputType.MULTI,
        arrayOf("$namespace:bytes:$id".bytes(), "$namespace:chunks:$id".bytes()),
        arrayOf(op.bytes(), token.bytes(), (generation?.toString() ?: "").bytes(), *args),
    ) ?: throw IOException("Missing byte stream response.")

    private val List<ByteArray>.status get() = first().decodeToString()
    private fun String.bytes() = encodeToByteArray()
    private fun Duration.leaseMillis(): ByteArray {
        require(isFinite() && inWholeMilliseconds > 0)
        return inWholeMilliseconds.toString().bytes()
    }

    companion object {
        const val WindowBytes = 4 * 1024 * 1024
        const val ChunkBytes = 64 * 1024
        const val MaxChunks = WindowBytes / ChunkBytes

        private val streamCommand = RedisLuaScript(
            """
            local m, q = KEYS[1], KEYS[2]
            local op, token, gen = ARGV[1], ARGV[2], ARGV[3]
            local function signal(name) redis.call('PUBLISH', m .. ':' .. name, '1') end
            local function get(field) return redis.call('HGET', m, field) end
            if op == 'create' then
                if redis.call('EXISTS', m) == 1 then return {'busy'} end
                redis.call('DEL', q)
                redis.call('HSET', m, 'creator', token, 'gen', gen, 'owner', ARGV[4], 'dir', ARGV[5],
                    'writer', ARGV[6], 'meta', ARGV[8], 'bytes', '0', 'seq', '0')
                redis.call('PEXPIRE', m, ARGV[7])
                return {'ok'}
            end
            local ttl = redis.call('PTTL', m)
            if ttl <= 0 or (gen ~= '' and gen ~= get('gen')) then return {'gone'} end
            local peer = get('peer')
            if op == 'claim' then
                if get('owner') ~= ARGV[4] then return {'forbidden'} end
                if get('dir') ~= ARGV[5] then return {'direction'} end
                if peer then return {'gone'} end
                redis.call('HSET', m, 'peer', token)
                signal('state')
                signal('space')
                return {'ok', get('gen'), get('meta')}
            end
            local role = token == get('creator') and 'creator' or token == peer and 'peer'
            if not role then return {'gone'} end
            if op == 'cancel' then
                redis.call('DEL', m, q)
                signal('state')
                signal('space')
                signal('data')
                return {'ok'}
            end
            local wait = {'wait', tostring(ttl)}
            if op == 'watch' then return wait end
            if op == 'claimed' then return peer and {'ok'} or wait end
            local ending = get('end')
            if op == 'renew' then
                if role ~= 'creator' then return {'wrong-role'} end
                if ending then return {'closed'} end
                redis.call('PEXPIRE', m, ARGV[4])
                redis.call('PEXPIRE', q, ARGV[4])
                return {'ok'}
            end
            if get('writer') == role then
                if op == 'receipt' then
                    local receipt = get('receipt')
                    return receipt and {'ok', receipt} or wait
                end
                if ending then return {'closed'} end
                if op == 'eof' or op == 'err' then
                    -- One out-of-credit terminal marker. It becomes visible only after the last XDEL.
                    redis.call('HSET', m, 'end', op, 'result', ARGV[4])
                    signal('data')
                    return {'ok'}
                end
                if op ~= 'push' then return {'wrong-role'} end
                local sequence, chunk = ARGV[4], ARGV[5]
                if tonumber(sequence) ~= tonumber(get('seq')) + 1 then return {'out-of-order'} end
                if not peer or redis.call('XLEN', q) >= $MaxChunks or
                    tonumber(get('bytes')) + #chunk > $WindowBytes then return wait end
                redis.call('XADD', q, sequence .. '-0', 'b', chunk)
                redis.call('PEXPIRE', q, ttl)
                redis.call('HSET', m, 'seq', sequence)
                redis.call('HINCRBY', m, 'bytes', #chunk)
                signal('data')
                return {'ok'}
            end
            if op == 'complete' then
                if ending ~= 'eof' or not get('drained') or get('receipt') then return {'closed'} end
                redis.call('HSET', m, 'receipt', ARGV[4])
                signal('state')
                return {'ok'}
            end
            if op ~= 'read' then return {'wrong-role'} end
            local head = redis.call('XRANGE', q, '-', '+', 'COUNT', 1)[1]
            if head and head[1] == ARGV[4] and redis.call('XDEL', q, head[1]) == 1 then
                redis.call('HINCRBY', m, 'bytes', -#head[2][2])
                signal('space')
                head = redis.call('XRANGE', q, '-', '+', 'COUNT', 1)[1]
            end
            if head then return {'data', head[1], head[2][2]} end
            if get('bytes') ~= '0' then return {'missing-data'} end
            if not ending then return wait end
            redis.call('HSET', m, 'drained', '1')
            return {ending, get('result')}
            """.trimIndent(),
        )
    }
}
