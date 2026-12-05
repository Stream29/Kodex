@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalAwaitState
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRetention
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.lettuce.core.Range
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val terminalStoreLogger = KotlinLogging.logger {}
private val TerminalKeepalive: Duration = 20.seconds
private val SecureRefRandom = SecureRandom()

internal data class EnvironmentTerminalRegistration(
    val environmentId: EnvironmentId,
    val environmentName: String,
    val generation: ConnectionGeneration,
    val agentId: AgentId? = null,
    val sessionId: Int,
    val agentSessionId: Int? = null,
    val registrationNonce: String,
    val name: String = "",
    val command: String,
    val cwd: String,
    val shell: String? = null,
    val initialBytes: ByteArray = byteArrayOf(),
    val initialTotalByteCount: ULong = initialBytes.size.toULong(),
    val ttlSeconds: Long? = null,
)

internal sealed interface ReadTerminalResult {
    data object NotFound : ReadTerminalResult
    data object NotRetained : ReadTerminalResult
    data class OffsetOutOfRange(val totalByteCount: ULong) : ReadTerminalResult
    data class Chunk(val slice: StdoutSlice) : ReadTerminalResult
}

internal data class SessionLookupKey(
    val environmentId: EnvironmentId,
    val generation: ConnectionGeneration,
    val sessionId: Int,
    val registrationNonce: String,
)

internal fun utf8CompletePrefixLength(bytes: ByteArray): Int {
    if (bytes.isEmpty()) return 0
    val start = (bytes.size - 4).coerceAtLeast(0)
    var i = bytes.size - 1
    while (i >= start) {
        val b = bytes[i].toInt() and 0xFF
        when {
            b < 0x80 -> return bytes.size
            (b and 0xC0) == 0x80 -> i--
            else -> {
                val expected = when {
                    (b and 0xE0) == 0xC0 -> 2
                    (b and 0xF0) == 0xE0 -> 3
                    (b and 0xF8) == 0xF0 -> 4
                    else -> return bytes.size
                }
                return if (bytes.size - i < expected) i else bytes.size
            }
        }
    }
    return bytes.size
}

private fun nextTerminalRef(): EnvironmentTerminalRef {
    val bytes = ByteArray(16)
    SecureRefRandom.nextBytes(bytes)
    return EnvironmentTerminalRef(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
}

/**
 * Single Redis-backed store for environment terminal lifecycles, bounded 1 MiB output buffers,
 * and Pub/Sub change/output wakeups (isomorphic to [RedisActiveTextStore]).
 */
internal class EnvironmentTerminalStore(
    private val sharedClient: SharedRedisClient,
    private val keyPrefix: String = "kodex:env-terminal:v1",
    private val postTerminalRetention: Duration = EnvironmentTerminalRetention,
    private val maxRetainedBytes: Int = EnvironmentTerminalMaxRetainedBytes,
    private val clock: Clock = Clock.System,
) : AutoCloseable {
    private val pubSub = RedisPubSubBus(sharedClient)
    private val closed = AtomicBoolean(false)
    private val connMutex = Mutex()
    @Volatile
    private var bytesConn: StatefulRedisConnection<ByteArray, ByteArray>? = null
    private val stagedLock = Any()
    private val stagedEarlyOutputs = ConcurrentHashMap<SessionLookupKey, MutableList<Pair<ULong, ByteArray>>>()

    private fun prefix(): String = keyPrefix.trimEnd(':')
    private fun metaKey(ref: EnvironmentTerminalRef) = "${prefix()}:meta:${ref.value}".encodeToByteArray()
    private fun bufKey(ref: EnvironmentTerminalRef) = "${prefix()}:buf:${ref.value}".encodeToByteArray()
    private fun sessKey(k: SessionLookupKey) =
        "${prefix()}:idx:${k.environmentId.value}:${k.generation.value}:${k.sessionId}:${k.registrationNonce}".encodeToByteArray()
    private fun refsKey() = "${prefix()}:refs".encodeToByteArray()
    private fun envGenKey(envId: EnvironmentId, gen: ConnectionGeneration) =
        "${prefix()}:envgen:${envId.value}:${gen.value}".encodeToByteArray()
    private fun leasesKey() = "${prefix()}:leases".encodeToByteArray()
    private fun channel(ref: EnvironmentTerminalRef) = "${prefix()}:ch:${ref.value}"
    private fun changesChannel() = "${prefix()}:changes"

    private suspend fun conn(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        bytesConn?.takeIf { it.isOpen }?.let { return it }
        return connMutex.withLock {
            if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
            bytesConn?.takeIf { it.isOpen }?.let { return@withLock it }
            sharedClient.connectBytes().also { bytesConn = it }
        }
    }

    suspend fun register(reg: EnvironmentTerminalRegistration): EnvironmentTerminalSummary {
        val now = clock.now()
        val ref = nextTerminalRef()
        val total = maxOf(reg.initialTotalByteCount, reg.initialBytes.size.toULong())
        val rawStart = total - reg.initialBytes.size.toULong()
        val (buf, retainedStart) = if (reg.initialBytes.size <= maxRetainedBytes) {
            reg.initialBytes to rawStart
        } else {
            val drop = reg.initialBytes.size - maxRetainedBytes
            reg.initialBytes.copyOfRange(drop, reg.initialBytes.size) to (rawStart + drop.toULong())
        }
        val leaseDeadline = reg.ttlSeconds?.let { now + it.seconds }
        val resolvedName = reg.name.ifBlank { reg.command }
        val summary = EnvironmentTerminalSummary(
            ref = ref,
            environmentId = reg.environmentId.value,
            environmentName = reg.environmentName,
            agentId = reg.agentId,
            sessionId = reg.sessionId,
            agentSessionId = reg.agentSessionId,
            registrationNonce = reg.registrationNonce,
            name = resolvedName,
            command = reg.command,
            cwd = reg.cwd,
            shell = reg.shell,
            status = EnvironmentTerminalStatus.Running,
            exitCode = null,
            totalByteCount = total,
            retainedStartOffset = retainedStart,
            createdAt = now,
            updatedAt = now,
            expiresAt = leaseDeadline,
        )
        val sk = if (reg.sessionId > 0 && reg.registrationNonce.isNotEmpty()) {
            sessKey(SessionLookupKey(reg.environmentId, reg.generation, reg.sessionId, reg.registrationNonce))
        } else {
            byteArrayOf()
        }
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_REGISTER,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), bufKey(ref), sk, refsKey(), envGenKey(reg.environmentId, reg.generation), leasesKey()),
            arrayOf(
                ref.value.encodeToByteArray(),
                summary.environmentId.encodeToByteArray(),
                summary.environmentName.encodeToByteArray(),
                reg.generation.value.toString().encodeToByteArray(),
                (reg.agentId?.value?.toString() ?: "").encodeToByteArray(),
                reg.sessionId.toString().encodeToByteArray(),
                reg.registrationNonce.encodeToByteArray(),
                reg.command.encodeToByteArray(),
                reg.cwd.encodeToByteArray(),
                total.toString().encodeToByteArray(),
                retainedStart.toString().encodeToByteArray(),
                now.toEpochMilliseconds().toString().encodeToByteArray(),
                (leaseDeadline?.toEpochMilliseconds()?.toString() ?: "").encodeToByteArray(),
                buf,
                (reg.agentSessionId?.toString() ?: "").encodeToByteArray(),
                resolvedName.encodeToByteArray(),
                (reg.shell ?: "").encodeToByteArray(),
                changesChannel().encodeToByteArray(),
            ),
        )
        val key = SessionLookupKey(reg.environmentId, reg.generation, reg.sessionId, reg.registrationNonce)
        val staged = synchronized(stagedLock) { stagedEarlyOutputs.remove(key) }
        if (staged != null) {
            for ((offset, bytes) in staged) {
                appendOutput(ref, offset, bytes, clock.now().toEpochMilliseconds())
            }
        }
        return get(ref) ?: summary
    }

    suspend fun recordOutputPush(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        sessionId: Int,
        registrationNonce: String,
        offset: ULong,
        bytes: ByteArray,
    ) {
        if (bytes.isEmpty() || closed.get()) return
        val key = SessionLookupKey(environmentId, generation, sessionId, registrationNonce)
        val ref = findRefBySession(key) ?: run {
            synchronized(stagedLock) {
                val list = stagedEarlyOutputs.computeIfAbsent(key) { mutableListOf() }
                if (list.size < 256) list.add(offset to bytes.copyOf())
            }
            val retryRef = findRefBySession(key) ?: return
            val staged = synchronized(stagedLock) { stagedEarlyOutputs.remove(key) } ?: return
            val nowMs = clock.now().toEpochMilliseconds()
            for ((off, chunk) in staged) appendOutput(retryRef, off, chunk, nowMs)
            return
        }
        appendOutput(ref, offset, bytes, clock.now().toEpochMilliseconds())
    }

    private suspend fun findRefBySession(key: SessionLookupKey): EnvironmentTerminalRef? =
        conn().async().get(sessKey(key)).awaitRedisCancellable()?.decodeToString()
            ?.let { runCatching { EnvironmentTerminalRef(it) }.getOrNull() }

    private suspend fun appendOutput(ref: EnvironmentTerminalRef, offset: ULong, bytes: ByteArray, nowMs: Long) {
        if (bytes.isEmpty() || closed.get()) return
        runCatching {
            conn().evalLuaScript<ByteArray, ByteArray, Long>(
                LUA_APPEND,
                ScriptOutputType.INTEGER,
                arrayOf(metaKey(ref), bufKey(ref)),
                arrayOf(
                    offset.toString().encodeToByteArray(),
                    maxRetainedBytes.toString().encodeToByteArray(),
                    nowMs.toString().encodeToByteArray(),
                    channel(ref).encodeToByteArray(),
                    bytes,
                ),
            )
        }.onFailure { err ->
            if (err is CancellationException) throw err
            terminalStoreLogger.warn(err) { "Redis appendOutput failed for ${ref.value}" }
        }
    }

    suspend fun markExited(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        sessionId: Int,
        registrationNonce: String,
        exitCode: Int,
    ) {
        val ref = findRefBySession(SessionLookupKey(environmentId, generation, sessionId, registrationNonce)) ?: return
        markExitedByRef(ref, exitCode)
    }

    suspend fun markExitedByRef(ref: EnvironmentTerminalRef, exitCode: Int): EnvironmentTerminalSummary? {
        val now = clock.now()
        markTerminal(ref, EnvironmentTerminalStatus.Exited, exitCode, now.toEpochMilliseconds(), (now + postTerminalRetention).toEpochMilliseconds())
        return get(ref)
    }

    suspend fun markStdinClosed(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? {
        val meta = metaKey(ref)
        if ((conn().async().exists(meta).awaitRedisCancellable() ?: 0L) == 0L) return null
        conn().async().hset(meta, mapOf("updatedAtMs".encodeToByteArray() to clock.now().toEpochMilliseconds().toString().encodeToByteArray())).awaitRedisCancellable()
        return get(ref)
    }

    suspend fun onConnectionDisconnected(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        @Suppress("UNUSED_PARAMETER") reason: DisconnectReason,
    ) {
        synchronized(stagedLock) {
            stagedEarlyOutputs.keys.removeIf { it.environmentId == environmentId && it.generation == generation }
        }
        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        val expiresAtMs = (now + postTerminalRetention).toEpochMilliseconds()
        val key = envGenKey(environmentId, generation)
        for (raw in conn().async().smembers(key).awaitRedisCancellable().orEmpty()) {
            val ref = runCatching { EnvironmentTerminalRef(raw.decodeToString()) }.getOrNull() ?: continue
            markTerminal(ref, EnvironmentTerminalStatus.Disconnected, null, nowMs, expiresAtMs)
        }
        runCatching { conn().async().del(key).awaitRedisCancellable() }
    }

    private suspend fun markTerminal(
        ref: EnvironmentTerminalRef,
        status: EnvironmentTerminalStatus,
        exitCode: Int?,
        nowMs: Long,
        expiresAtMs: Long,
    ) {
        val raw = conn().async().hgetall(metaKey(ref)).awaitRedisCancellable()
        val s = parseMeta(raw) ?: return
        val gen = raw["generation".encodeToByteArray()]?.decodeToString()?.toLongOrNull()?.takeIf { it >= 1L }?.let(::ConnectionGeneration)
            ?: ConnectionGeneration(1L)
        val envId = EnvironmentId(s.environmentId)
        val sk = if (s.sessionId > 0 && s.registrationNonce.isNotEmpty()) {
            sessKey(SessionLookupKey(envId, gen, s.sessionId, s.registrationNonce))
        } else {
            byteArrayOf()
        }
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_MARK_TERMINAL,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), bufKey(ref), sk, envGenKey(envId, gen), leasesKey()),
            arrayOf(
                ref.value.encodeToByteArray(),
                when (status) {
                    EnvironmentTerminalStatus.Running -> "running"
                    EnvironmentTerminalStatus.Exited -> "exited"
                    EnvironmentTerminalStatus.Disconnected -> "disconnected"
                }.encodeToByteArray(),
                (exitCode?.toString() ?: "").encodeToByteArray(),
                nowMs.toString().encodeToByteArray(),
                expiresAtMs.toString().encodeToByteArray(),
                postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L).toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesChannel().encodeToByteArray(),
            ),
        )
    }

    suspend fun get(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? =
        parseMeta(conn().async().hgetall(metaKey(ref)).awaitRedisCancellable())

    suspend fun list(environmentId: EnvironmentId? = null, agentId: AgentId? = null): List<EnvironmentTerminalSummary> {
        val async = conn().async()
        val rawRefs = async.smembers(refsKey()).awaitRedisCancellable().orEmpty()
        val out = ArrayList<EnvironmentTerminalSummary>(rawRefs.size)
        val stale = mutableListOf<ByteArray>()
        for (raw in rawRefs) {
            val ref = runCatching { EnvironmentTerminalRef(raw.decodeToString()) }.getOrNull()
            val summary = ref?.let { get(it) }
            if (summary == null) {
                stale += raw
            } else if ((environmentId == null || summary.environmentId == environmentId.value) &&
                (agentId == null || summary.agentId == agentId)
            ) {
                out += summary
            }
        }
        if (stale.isNotEmpty()) runCatching { async.srem(refsKey(), *stale.toTypedArray()).awaitRedisCancellable() }
        return out.sortedByDescending { it.createdAt }
    }

    fun observeList(environmentId: EnvironmentId? = null, agentId: AgentId? = null): Flow<List<EnvironmentTerminalSummary>> = flow {
        pubSub.withSubscription(changesChannel()) { events ->
            emit(list(environmentId, agentId))
            for (ignored in events) {
                while (events.tryReceive().isSuccess) { /* coalesce bursts */ }
                emit(list(environmentId, agentId))
            }
        }
    }.distinctUntilChanged()

    suspend fun readOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): ReadTerminalResult {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_READ,
            ScriptOutputType.MULTI,
            arrayOf(metaKey(ref), bufKey(ref)),
            arrayOf(offset.toString().encodeToByteArray(), limit.toString().encodeToByteArray()),
        ) ?: return ReadTerminalResult.NotFound
        val code = (raw.getOrNull(0) as? Number)?.toLong() ?: -1L
        val total = ((raw.getOrNull(1) as? Number)?.toLong() ?: 0L).coerceAtLeast(0L).toULong()
        return when (code) {
            -1L -> ReadTerminalResult.NotFound
            -2L -> ReadTerminalResult.OffsetOutOfRange(total)
            -3L -> ReadTerminalResult.NotRetained
            else -> {
                val bytes = (raw.getOrNull(2) as? ByteArray) ?: byteArrayOf()
                ReadTerminalResult.Chunk(StdoutSlice(bytes, byteArrayOf(), 0uL, offset, offset + bytes.size.toULong(), total))
            }
        }
    }

    fun followOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalFollowChunk> = flow {
        withWatch(listOf(ref)) { wakeups ->
            var cursor = offset
            var initialEmitted = false
            while (true) {
                val summary = get(ref) ?: throw BusinessRejected(BusinessErrorCode.SHELL_NOT_REGISTERED)
                val chunkBytes = when (val slice = readOutput(ref, cursor, ActiveTextMaxChunkBytes.toUInt())) {
                    ReadTerminalResult.NotFound -> throw BusinessRejected(BusinessErrorCode.SHELL_NOT_REGISTERED)
                    ReadTerminalResult.NotRetained -> throw BusinessRejected(BusinessErrorCode.OUTPUT_NOT_RETAINED)
                    is ReadTerminalResult.OffsetOutOfRange ->
                        if (!initialEmitted) throw BusinessRejected(BusinessErrorCode.OFFSET_OUT_OF_RANGE) else byteArrayOf()
                    is ReadTerminalResult.Chunk -> slice.slice.head
                }
                val safeLen = if (summary.status == EnvironmentTerminalStatus.Running) {
                    utf8CompletePrefixLength(chunkBytes)
                } else {
                    chunkBytes.size
                }
                val emitBytes = if (safeLen == chunkBytes.size) chunkBytes else chunkBytes.copyOfRange(0, safeLen)
                val nextCursor = cursor + emitBytes.size.toULong()
                val done = summary.status != EnvironmentTerminalStatus.Running && nextCursor >= summary.totalByteCount
                if (!initialEmitted || emitBytes.isNotEmpty() || done) {
                    emit(
                        EnvironmentTerminalFollowChunk(
                            ref = ref,
                            status = summary.status,
                            exitCode = summary.exitCode,
                            offset = cursor,
                            nextOffset = nextCursor,
                            totalByteCount = summary.totalByteCount,
                            text = emitBytes.decodeToString(),
                        ),
                    )
                    initialEmitted = true
                    cursor = nextCursor
                }
                if (done) return@withWatch
                if (summary.status != EnvironmentTerminalStatus.Running && cursor < summary.totalByteCount) continue
                val signal = withTimeoutOrNull(TerminalKeepalive) { wakeups.receiveCatching().getOrNull() }
                if (signal == null) {
                    val latest = get(ref) ?: throw BusinessRejected(BusinessErrorCode.SHELL_NOT_REGISTERED)
                    emit(
                        EnvironmentTerminalFollowChunk(
                            ref = ref,
                            status = latest.status,
                            exitCode = latest.exitCode,
                            offset = cursor,
                            nextOffset = cursor,
                            totalByteCount = latest.totalByteCount,
                            text = "",
                        ),
                    )
                } else {
                    while (wakeups.tryReceive().isSuccess) { /* coalesce bursts */ }
                }
            }
        }
    }

    fun awaitTerminals(refs: List<EnvironmentTerminalRef>, timeoutMs: Long): Flow<EnvironmentTerminalAwaitState> = flow {
        val uniqueRefs = refs.distinct()
        val deadline = TimeSource.Monotonic.markNow() + timeoutMs.milliseconds
        withWatch(uniqueRefs) { wakeups ->
            while (true) {
                val summaries = uniqueRefs.map { ref ->
                    get(ref) ?: throw BusinessRejected(BusinessErrorCode.SHELL_NOT_REGISTERED)
                }
                val completed = summaries.filter { it.status != EnvironmentTerminalStatus.Running }.map { it.ref }
                val allDone = completed.size == summaries.size
                val timedOut = !allDone && deadline.hasPassedNow()
                emit(EnvironmentTerminalAwaitState(summaries, completed, allDone, timedOut))
                if (allDone || timedOut) return@withWatch
                val slice = (-deadline.elapsedNow()).coerceAtLeast(1.milliseconds).coerceAtMost(TerminalKeepalive)
                withTimeoutOrNull(slice) { wakeups.receiveCatching().getOrNull() }
                while (wakeups.tryReceive().isSuccess) { /* coalesce */ }
            }
        }
    }

    suspend fun dueExpiredLeases(now: Instant): List<EnvironmentTerminalSummary> {
        val async = conn().async()
        val rawList = async.zrangebyscore(leasesKey(), Range.create(Double.NEGATIVE_INFINITY, now.toEpochMilliseconds().toDouble()))
            .awaitRedisCancellable().orEmpty()
        val stale = mutableListOf<ByteArray>()
        val due = mutableListOf<EnvironmentTerminalSummary>()
        for (raw in rawList) {
            val summary = runCatching { EnvironmentTerminalRef(raw.decodeToString()) }.getOrNull()?.let { get(it) }
            if (summary == null || summary.status != EnvironmentTerminalStatus.Running) stale += raw else due += summary
        }
        if (stale.isNotEmpty()) runCatching { async.zrem(leasesKey(), *stale.toTypedArray()).awaitRedisCancellable() }
        return due
    }

    private suspend fun <T> withWatch(refs: List<EnvironmentTerminalRef>, block: suspend (ReceiveChannel<Unit>) -> T): T {
        suspend fun nest(i: Int, chs: List<ReceiveChannel<RedisPubSubEvent>>): T =
            if (i >= refs.size) {
                coroutineScope {
                    val merged = Channel<Unit>(Channel.CONFLATED)
                    val jobs = chs.map { c -> launch { for (ignored in c) merged.trySend(Unit) } }
                    try { block(merged) } finally { jobs.forEach { it.cancel() }; merged.close() }
                }
            } else {
                pubSub.withSubscription(channel(refs[i])) { c -> nest(i + 1, chs + c) }
            }
        return nest(0, emptyList())
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { pubSub.close() }
        bytesConn?.let { bytesConn = null; runCatching { it.closeAsync() } }
    }

    private fun parseMeta(raw: Map<ByteArray, ByteArray>?): EnvironmentTerminalSummary? {
        if (raw.isNullOrEmpty()) return null
        val m = raw.entries.associate { it.key.decodeToString() to it.value.decodeToString() }
        val ref = runCatching { EnvironmentTerminalRef(m["ref"] ?: return null) }.getOrNull() ?: return null
        val envId = m["environmentId"] ?: return null
        val command = m["command"] ?: ""
        return EnvironmentTerminalSummary(
            ref = ref,
            environmentId = envId,
            environmentName = m["environmentName"] ?: envId,
            agentId = m["agentId"]?.takeIf { it.isNotEmpty() }?.toIntOrNull()?.let(::AgentId),
            sessionId = m["sessionId"]?.toIntOrNull() ?: 0,
            agentSessionId = m["agentSessionId"]?.takeIf { it.isNotEmpty() }?.toIntOrNull(),
            registrationNonce = m["registrationNonce"] ?: "",
            name = m["name"]?.takeIf { it.isNotEmpty() } ?: command,
            command = command,
            cwd = m["cwd"] ?: "~",
            shell = m["shell"]?.takeIf { it.isNotEmpty() },
            status = when (m["status"]) {
                "running" -> EnvironmentTerminalStatus.Running
                "exited" -> EnvironmentTerminalStatus.Exited
                else -> EnvironmentTerminalStatus.Disconnected
            },
            exitCode = m["exitCode"]?.takeIf { it.isNotEmpty() }?.toIntOrNull(),
            totalByteCount = m["totalByteCount"]?.toULongOrNull() ?: 0uL,
            retainedStartOffset = m["retainedStartOffset"]?.toULongOrNull() ?: 0uL,
            createdAt = Instant.fromEpochMilliseconds(m["createdAtMs"]?.toLongOrNull() ?: 0L),
            updatedAt = Instant.fromEpochMilliseconds(m["updatedAtMs"]?.toLongOrNull() ?: 0L),
            expiresAt = m["expiresAtMs"]?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) },
        )
    }

    private companion object {
        private val LUA_REGISTER = RedisLuaScript(
            """
            local leaseMs = ARGV[13]
            redis.call('HSET', KEYS[1],
                'ref', ARGV[1], 'environmentId', ARGV[2], 'environmentName', ARGV[3],
                'generation', ARGV[4], 'agentId', ARGV[5], 'sessionId', ARGV[6],
                'registrationNonce', ARGV[7], 'command', ARGV[8], 'cwd', ARGV[9],
                'status', 'running', 'exitCode', '', 'totalByteCount', ARGV[10],
                'retainedStartOffset', ARGV[11], 'createdAtMs', ARGV[12], 'updatedAtMs', ARGV[12],
                'expiresAtMs', leaseMs, 'leaseDeadlineMs', leaseMs,
                'agentSessionId', ARGV[15], 'name', ARGV[16], 'shell', ARGV[17])
            redis.call('SET', KEYS[2], ARGV[14])
            if KEYS[3] ~= '' then redis.call('SET', KEYS[3], ARGV[1]) end
            redis.call('SADD', KEYS[4], ARGV[1])
            redis.call('SADD', KEYS[5], ARGV[1])
            if leaseMs ~= '' then redis.call('ZADD', KEYS[6], tonumber(leaseMs), ARGV[1]) end
            redis.call('PUBLISH', ARGV[18], '1')
            return 1
            """.trimIndent(),
        )
        private val LUA_APPEND = RedisLuaScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
            local offset, maxRetained, nowMs, ch, delta = tonumber(ARGV[1]), tonumber(ARGV[2]), ARGV[3], ARGV[4], ARGV[5]
            local curTotal = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or 0
            local curStart = tonumber(redis.call('HGET', KEYS[1], 'retainedStartOffset')) or 0
            if offset + #delta <= curTotal then return 2 end
            local buf, nextTotal = redis.call('GET', KEYS[2]) or '', 0
            if offset < curTotal then
                local tail = string.sub(delta, (curTotal - offset) + 1)
                buf, nextTotal = buf .. tail, curTotal + #tail
            elseif offset == curTotal then
                buf, nextTotal = buf .. delta, curTotal + #delta
            else
                buf, curStart, nextTotal = delta, offset, offset + #delta
            end
            if #buf > maxRetained then
                local drop = #buf - maxRetained
                buf, curStart = string.sub(buf, drop + 1), curStart + drop
            end
            redis.call('SET', KEYS[2], buf)
            redis.call('HSET', KEYS[1], 'totalByteCount', tostring(nextTotal), 'retainedStartOffset', tostring(curStart), 'updatedAtMs', nowMs)
            local pttl = redis.call('PTTL', KEYS[1])
            if pttl > 0 then redis.call('PEXPIRE', KEYS[2], pttl) end
            redis.call('PUBLISH', ch, 'o')
            return 1
            """.trimIndent(),
        )
        private val LUA_MARK_TERMINAL = RedisLuaScript(
            """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            local ttl = math.floor(tonumber(ARGV[6]))
            redis.call('HSET', KEYS[1], 'status', ARGV[2], 'exitCode', ARGV[3], 'updatedAtMs', ARGV[4], 'expiresAtMs', ARGV[5], 'leaseDeadlineMs', '')
            redis.call('PEXPIRE', KEYS[1], ttl)
            redis.call('PEXPIRE', KEYS[2], ttl)
            if KEYS[3] ~= '' then redis.call('PEXPIRE', KEYS[3], ttl) end
            redis.call('SREM', KEYS[4], ARGV[1])
            redis.call('ZREM', KEYS[5], ARGV[1])
            redis.call('PUBLISH', ARGV[7], ARGV[2])
            redis.call('PUBLISH', ARGV[8], '1')
            return 1
            """.trimIndent(),
        )
        private val LUA_READ = RedisLuaScript(
            """
            if redis.call('EXISTS', KEYS[1]) == 0 then return {-1, 0, ''} end
            local offset, limit = tonumber(ARGV[1]), tonumber(ARGV[2])
            local total = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or 0
            local start = tonumber(redis.call('HGET', KEYS[1], 'retainedStartOffset')) or 0
            if offset > total then return {-2, total, ''} end
            if offset < start then return {-3, total, ''} end
            local take = math.min(limit, total - offset)
            local chunk = ''
            if take > 0 then chunk = redis.call('GETRANGE', KEYS[2], offset - start, offset - start + take - 1) end
            return {0, total, chunk}
            """.trimIndent(),
        )
    }
}
