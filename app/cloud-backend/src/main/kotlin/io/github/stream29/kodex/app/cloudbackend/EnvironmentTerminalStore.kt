@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRetention
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumOutputByteCount
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.github.stream29.kodex.utils.shellclient.StdoutBufferDefaultQuotaByteCount
import io.github.stream29.kodex.utils.shellclient.StdoutBufferHeadTailRetentionPercent
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.Range
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val terminalStoreLogger = KotlinLogging.logger {}
private val TerminalKeepalive: Duration = 20.seconds

internal data class InitialTerminalOutput(
    val head: ByteArray = byteArrayOf(),
    val tail: ByteArray = byteArrayOf(),
) {
    val retainedByteCount: ULong get() = head.size.toULong() + tail.size.toULong()
}

internal data class EnvironmentTerminalRegistration(
    val environmentId: EnvironmentId,
    val environmentName: String,
    val generation: ConnectionGeneration,
    val agentId: AgentId? = null,
    val sessionId: Int,
    val registrationNonce: String,
    val name: String = "",
    val command: String,
    val cwd: String,
    val shell: String? = null,
    val initialBytes: InitialTerminalOutput = InitialTerminalOutput(),
    val initialTotalByteCount: ULong = initialBytes.retainedByteCount,
    val ttlSeconds: Long? = null,
    val notifyOnExit: Boolean = true,
    val alreadyExited: Boolean = false,
    val exitCode: Int? = null,
) {
    constructor(
        environmentId: EnvironmentId,
        environmentName: String,
        generation: ConnectionGeneration,
        agentId: AgentId? = null,
        sessionId: Int,
        registrationNonce: String,
        name: String = "",
        command: String,
        cwd: String,
        shell: String? = null,
        initialBytes: ByteArray,
        initialTotalByteCount: ULong = initialBytes.size.toULong(),
        ttlSeconds: Long? = null,
    ) : this(
        environmentId, environmentName, generation, agentId, sessionId, registrationNonce, name, command, cwd, shell,
        InitialTerminalOutput(tail = initialBytes), initialTotalByteCount, ttlSeconds,
    )
}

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

private class EarlyTerminalFrames {
    val output = mutableListOf<Pair<ULong, ByteArray>>()
    var exitCode: Int? = null
}

@Serializable
private data class TerminalOutboxEvent(
    val agentId: Int,
    val terminalId: EnvironmentTerminalRef,
    val name: String,
    val command: String,
    val status: StableTerminalExitedEvent.Status,
    val exitCode: Int?,
)

// Use a lookahead so marker-like source text cannot consume the start of the actual marker.
private val InitialTokenOmission = Regex("""(?=(\.\.\.([1-9][0-9]*) tokens truncated\.\.\.))""")
private const val DaemonSegmentBudget = StdoutBufferDefaultQuotaByteCount * StdoutBufferHeadTailRetentionPercent / 100
private const val Replacement = "\uFFFD"
private const val ReplacementByteCount = 3

private fun ByteArray.matchesOverlap(offset: Int, expected: ByteArray): Boolean =
    (maxOf(0, offset) until minOf(size, offset + expected.size)).all { this[it] == expected[it - offset] }

/** Recovers the UTF-8 prefix and suffix still present in the daemon's rendered initial reply. */
internal fun EnvironmentOperationResult.ShellOutput.initialTerminalSourceBytes(): InitialTerminalOutput {
    val bytes = output.encodeToByteArray()
    val tokens = originalTokenCount
    if (totalBytes == 0uL && tokens == null) {
        return InitialTerminalOutput(tail = bytes)
    }
    val daemonRetained = (2 * DaemonSegmentBudget).toULong()
    val byteMarker = if (totalBytes > daemonRetained) "\n... ${totalBytes - daemonRetained} bytes omitted ...\n" else ""
    // A running snapshot may also end mid-code-point. The store's suffix must end
    // at totalBytes, so retain no suffix when that anchor cannot be established.
    val endLosses = if (output.endsWith(Replacement)) 0..3 else 0..0

    fun recover(prefix: ByteArray, suffix: ByteArray, minRenderedSize: Int?): InitialTerminalOutput? {
        fun fits(renderedSize: Int) =
            (tokens == null || (renderedSize + 3L) / 4L == tokens) &&
                (if (minRenderedSize == null) renderedSize == bytes.size else renderedSize >= minRenderedSize)

        if (byteMarker.isEmpty()) {
            val rawSize = totalBytes.toInt()
            val losses = endLosses.filter { loss ->
                loss <= rawSize && fits(rawSize + if (loss == 0) 0 else ReplacementByteCount - loss)
            }
            if (losses.isEmpty()) return null
            if (losses.any { it > 0 }) {
                val headSize = minOf(prefix.size, rawSize - losses.max(), bytes.size - ReplacementByteCount)
                return InitialTerminalOutput(head = prefix.copyOf(headSize))
            }
            return if (minRenderedSize == null) InitialTerminalOutput(tail = bytes)
            else InitialTerminalOutput(prefix, suffix)
        }

        var headSize = Int.MAX_VALUE
        var tailSize = Int.MAX_VALUE
        for (headLoss in 0..3) for (tailLoss in 0..3) {
            // The raw inner cuts can leave one unfinished code point on the head
            // and up to three leading continuation bytes on the tail.
            val middle = ((if (headLoss == 0) "" else Replacement) + byteMarker + Replacement.repeat(tailLoss))
                .encodeToByteArray()
            val headSourceSize = DaemonSegmentBudget - headLoss
            val tailSourceSize = DaemonSegmentBudget - tailLoss
            if (!prefix.matchesOverlap(headSourceSize, middle)) continue
            for (endLoss in endLosses) {
                val endingSize = if (endLoss == 0) 0 else ReplacementByteCount
                val renderedTailSize = tailSourceSize - endLoss + endingSize
                if (!fits(headSourceSize + middle.size + renderedTailSize) ||
                    !suffix.matchesOverlap(suffix.size - renderedTailSize - middle.size, middle)
                ) continue
                // If multiple layouts fit, keep only the source common to all of them.
                headSize = minOf(headSize, prefix.size, headSourceSize)
                tailSize = if (endLoss == 0) minOf(tailSize, suffix.size, tailSourceSize) else 0
            }
        }
        if (headSize == Int.MAX_VALUE) return null
        return InitialTerminalOutput(prefix.copyOf(headSize), suffix.copyOfRange(suffix.size - tailSize, suffix.size))
    }

    if (byteMarker.isNotEmpty()) recover(bytes, bytes, minRenderedSize = null)?.let { return it }
    val tokenRanges = if (tokens == null) emptyList() else {
        // Match the ASCII marker in a one-char-per-byte view so offsets stay in UTF-8 bytes.
        InitialTokenOmission.findAll(bytes.toString(Charsets.ISO_8859_1)).mapNotNull { marker ->
            val omitted = marker.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            if (omitted > tokens) return@mapNotNull null
            val kept = tokens - omitted
            if (kept > UnifiedExecMaximumOutputByteCount / 4L) return@mapNotNull null
            val sideBudget = 2 * kept.toInt()
            val headEnd = marker.range.first
            val tailStart = headEnd + marker.groupValues[1].length
            if (headEnd !in sideBudget - 3..sideBudget || bytes.size - tailStart !in sideBudget - 3..sideBudget) {
                return@mapNotNull null
            }
            recover(bytes.copyOf(headEnd), bytes.copyOfRange(tailStart, bytes.size), minRenderedSize = 2 * sideBudget + 1)
        }.take(2).toList()
    }
    return when {
        tokenRanges.size == 1 -> tokenRanges.single()
        tokenRanges.isEmpty() && bytes.size.toULong() == totalBytes -> InitialTerminalOutput(tail = bytes)
        tokenRanges.isEmpty() && byteMarker.isEmpty() -> recover(bytes, bytes, minRenderedSize = null)
            ?: InitialTerminalOutput()
        else -> InitialTerminalOutput()
    }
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
    headTailRetentionPercent: Int = StdoutBufferHeadTailRetentionPercent,
) : AutoCloseable {
    init {
        require(maxRetainedBytes >= 0)
        require(headTailRetentionPercent in 0..50)
    }
    private val segmentBudget = (maxRetainedBytes.toLong() * headTailRetentionPercent / 100).toInt()
    private val pubSub = RedisPubSubBus(sharedClient)
    private val closed = AtomicBoolean(false)
    private val connMutex = Mutex()
    @Volatile
    private var bytesConn: StatefulRedisConnection<ByteArray, ByteArray>? = null
    // Connection generations are assigned by this backend process. Do not persist a
    // generation watermark across a process restart, where generation numbering can reset.
    private val ingressLocks = Array(64) { Mutex() }
    private data class DisconnectedGeneration(val generation: Long, val diagnostic: String)
    private val disconnectedThrough = ConcurrentHashMap<EnvironmentId, DisconnectedGeneration>()
    private val staged = ConcurrentHashMap<SessionLookupKey, EarlyTerminalFrames>()
    private val deliveryLock = Mutex()

    private fun ingressLock(env: EnvironmentId) = ingressLocks[(env.hashCode() and Int.MAX_VALUE) % ingressLocks.size]
    private fun isDisconnected(env: EnvironmentId, gen: ConnectionGeneration) =
        gen.value <= (disconnectedThrough[env]?.generation ?: 0L)

    private fun prefix(): String = keyPrefix.trimEnd(':')
    private fun metaKey(ref: EnvironmentTerminalRef) = "${prefix()}:meta:${ref.value}".encodeToByteArray()
    private fun bufKey(ref: EnvironmentTerminalRef) = "${prefix()}:buf:${ref.value}".encodeToByteArray()
    private fun sessKey(k: SessionLookupKey) =
        "${prefix()}:idx:${k.environmentId.value}:${k.generation.value}:${k.sessionId}:${k.registrationNonce}".encodeToByteArray()
    private fun refsKey() = "${prefix()}:refs".encodeToByteArray()
    private fun envGenKey(envId: EnvironmentId, gen: ConnectionGeneration) =
        "${prefix()}:envgen:${envId.value}:${gen.value}".encodeToByteArray()
    private fun leasesKey() = "${prefix()}:leases".encodeToByteArray()
    private fun pendingEventsKey() = "${prefix()}:terminal-event-outbox".encodeToByteArray()
    private fun channel(ref: EnvironmentTerminalRef) = "${prefix()}:ch:${ref.value}"
    private fun changesChannel() = "${prefix()}:changes"

    @Volatile
    internal var triggerTerminalEventDrain: () -> Unit = {}

    private suspend fun conn(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        bytesConn?.takeIf { it.isOpen }?.let { return it }
        return connMutex.withLock {
            if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
            bytesConn?.takeIf { it.isOpen }?.let { return@withLock it }
            sharedClient.connectBytes().also { bytesConn = it }
        }
    }

    suspend fun register(reg: EnvironmentTerminalRegistration): EnvironmentTerminalSummary =
        ingressLock(reg.environmentId).withLock { registerOnIngress(reg) }

    private suspend fun registerOnIngress(reg: EnvironmentTerminalRegistration): EnvironmentTerminalSummary {
        val now = clock.now()
        val ref = EnvironmentTerminalRef.random()
        val total = maxOf(reg.initialTotalByteCount, reg.initialBytes.retainedByteCount)
        val tailStart = total - reg.initialBytes.tail.size.toULong()
        val leaseDeadline = reg.ttlSeconds?.let { now + it.seconds }
        val resolvedName = reg.name.takeIf(String::isValidIntentName)
            ?: reg.command.takeIf(String::isValidIntentName) ?: "Terminal command"
        val key = SessionLookupKey(reg.environmentId, reg.generation, reg.sessionId, reg.registrationNonce)
        val hasDaemonSession = reg.sessionId > 0 && reg.registrationNonce.isNotEmpty()
        val sk = if (hasDaemonSession) sessKey(key) else byteArrayOf()
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_REGISTER,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), bufKey(ref), sk, refsKey(), envGenKey(reg.environmentId, reg.generation), leasesKey()),
            arrayOf(
                ref.value.encodeToByteArray(),
                reg.environmentId.value.encodeToByteArray(),
                reg.environmentName.encodeToByteArray(),
                reg.generation.value.toString().encodeToByteArray(),
                (reg.agentId?.value?.toString() ?: "").encodeToByteArray(),
                reg.sessionId.toString().encodeToByteArray(),
                reg.registrationNonce.encodeToByteArray(),
                reg.command.encodeToByteArray(),
                reg.cwd.encodeToByteArray(),
                now.toEpochMilliseconds().toString().encodeToByteArray(),
                (leaseDeadline?.toEpochMilliseconds()?.toString() ?: "").encodeToByteArray(),
                resolvedName.encodeToByteArray(),
                (reg.shell ?: "").encodeToByteArray(),
                changesChannel().encodeToByteArray(),
                maxRetainedBytes.toString().encodeToByteArray(),
                segmentBudget.toString().encodeToByteArray(),
                reg.initialBytes.head,
                tailStart.toString().encodeToByteArray(),
                reg.initialBytes.tail,
                (if (reg.notifyOnExit && !reg.alreadyExited) "1" else "0").encodeToByteArray(),
                (if (reg.alreadyExited) "0" else "1").encodeToByteArray(),
            ),
        )
        val early = staged.remove(key)
        for ((offset, bytes) in early?.output.orEmpty()) {
            appendOutput(ref, offset, bytes, now.toEpochMilliseconds())
        }
        if (reg.alreadyExited) {
            markTerminal(ref, EnvironmentTerminalStatus.Exited, reg.exitCode, enqueueOutbox = false)
        } else if (hasDaemonSession && isDisconnected(reg.environmentId, reg.generation)) {
            val diagnostic = disconnectedThrough[reg.environmentId]
                ?.takeIf { it.generation == reg.generation.value }?.diagnostic
            markTerminal(ref, EnvironmentTerminalStatus.Disconnected, null, diagnostic, enqueueOutbox = false)
        } else {
            early?.exitCode?.let { markTerminal(ref, EnvironmentTerminalStatus.Exited, it, enqueueOutbox = false) }
        }
        return checkNotNull(get(ref)) { "Terminal registration expired before it could be read." }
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
        ingressLock(environmentId).withLock {
            if (isDisconnected(environmentId, generation)) return
            val ref = findRefBySession(key)
            if (ref == null) {
                val early = staged.computeIfAbsent(key) { EarlyTerminalFrames() }
                if (early.exitCode == null && early.output.size < 256) early.output.add(offset to bytes.copyOf())
            } else {
                appendOutput(ref, offset, bytes, clock.now().toEpochMilliseconds())
            }
        }
    }

    private suspend fun findRefBySession(key: SessionLookupKey): EnvironmentTerminalRef? =
        conn().async().get(sessKey(key)).awaitRedisCancellable()?.decodeToString()
            ?.let { runCatching { EnvironmentTerminalRef(it) }.getOrNull() }

    private suspend fun appendOutput(ref: EnvironmentTerminalRef, offset: ULong, bytes: ByteArray, nowMs: Long) {
        if ((bytes.isEmpty() && offset == 0uL) || closed.get()) return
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
                    segmentBudget.toString().encodeToByteArray(),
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
        ingressLock(environmentId).withLock {
            if (isDisconnected(environmentId, generation)) return
            val key = SessionLookupKey(environmentId, generation, sessionId, registrationNonce)
            val ref = findRefBySession(key)
            if (ref == null) {
                val early = staged.computeIfAbsent(key) { EarlyTerminalFrames() }
                if (early.exitCode == null) early.exitCode = exitCode
            } else {
                markExitedByRef(ref, exitCode)
            }
        }
    }

    suspend fun markExitedByRef(ref: EnvironmentTerminalRef, exitCode: Int): EnvironmentTerminalSummary? {
        markTerminal(ref, EnvironmentTerminalStatus.Exited, exitCode)
        return get(ref)
    }

    suspend fun markDisconnectedByRef(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? {
        markTerminal(ref, EnvironmentTerminalStatus.Disconnected, null)
        return get(ref)
    }

    suspend fun markStdinClosed(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? {
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_TOUCH_RUNNING, ScriptOutputType.INTEGER, arrayOf(metaKey(ref)),
            arrayOf(clock.now().toEpochMilliseconds().toString().encodeToByteArray()),
        )
        return get(ref)
    }

    suspend fun onConnectionDisconnected(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        reason: DisconnectReason,
        details: String? = null,
    ) {
        val diagnostic = EnvironmentDisconnect(reason, details).describe(environmentId, generation)
        ingressLock(environmentId).withLock {
            val watermark = disconnectedThrough.merge(
                environmentId, DisconnectedGeneration(generation.value, diagnostic),
            ) { previous, next -> if (previous.generation >= next.generation) previous else next }!!.generation
            staged.keys.removeIf { it.environmentId == environmentId && it.generation.value <= watermark }
            for (raw in conn().async().smembers(envGenKey(environmentId, generation)).awaitRedisCancellable().orEmpty()) {
                val ref = raw.decodeToString().takeIf(EnvironmentTerminalRef::isValid)?.let(::EnvironmentTerminalRef)
                    ?: continue
                markTerminal(ref, EnvironmentTerminalStatus.Disconnected, null, diagnostic)
            }
        }
    }

    private suspend fun markTerminal(
        ref: EnvironmentTerminalRef,
        status: EnvironmentTerminalStatus,
        exitCode: Int?,
        diagnostic: String? = null,
        enqueueOutbox: Boolean = true,
    ) {
        val now = clock.now()
        val fields = readMeta(ref)
        val envId = fields["environmentId"]?.let(::EnvironmentId) ?: return
        val gen = fields["generation"]?.toLongOrNull()?.let(::ConnectionGeneration) ?: return
        val sk = fields.binding()?.let(::sessKey) ?: byteArrayOf()
        val outcome = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_MARK_TERMINAL,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), bufKey(ref), sk, envGenKey(envId, gen), leasesKey(), pendingEventsKey()),
            arrayOf(
                ref.value.encodeToByteArray(),
                when (status) {
                    EnvironmentTerminalStatus.Running -> "running"
                    EnvironmentTerminalStatus.Exited -> "exited"
                    EnvironmentTerminalStatus.Disconnected -> "disconnected"
                }.encodeToByteArray(),
                (exitCode?.toString() ?: "").encodeToByteArray(),
                now.toEpochMilliseconds().toString().encodeToByteArray(),
                (now + postTerminalRetention).toEpochMilliseconds().toString().encodeToByteArray(),
                postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L).toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesChannel().encodeToByteArray(),
                diagnostic.orEmpty().encodeToByteArray(),
                (if (enqueueOutbox) "1" else "0").encodeToByteArray(),
            ),
        )
        if (outcome == 2L) triggerTerminalEventDrain()
    }

    internal suspend fun disconnectDiagnostic(ref: EnvironmentTerminalRef): String? {
        val fields = readMeta(ref)
        fields["disconnectDiagnostic"]?.takeIf(String::isNotBlank)?.let { return it }
        val binding = fields.binding() ?: return null
        return disconnectedThrough[binding.environmentId]
            ?.takeIf { it.generation == binding.generation.value }?.diagnostic
    }

    /**
     * Replays committed terminal outcomes, including after terminal metadata expires.
     * Retries and concurrent drainers use the same mailbox command ID and payload.
     */
    suspend fun deliverPendingTerminalEvents(submission: AgentControlSubmission): Int =
        deliveryLock.withLock {
            val async = conn().async()
            var cursor: ScanCursor = ScanCursor.INITIAL
            var delivered = 0
            do {
                val page = async.hscan(pendingEventsKey(), cursor, ScanArgs.Builder.limit(64))
                    .awaitRedisCancellable() ?: break
                for ((ref, payload) in page.map) {
                    try {
                        val event = Json.decodeFromString<TerminalOutboxEvent>(payload.decodeToString())
                        val admission = submission.submitTerminalExited(
                            AgentId(event.agentId),
                            "terminal-exit:${event.terminalId.value}",
                            StableTerminalExitedEvent(
                                terminalId = event.terminalId, name = event.name, command = event.command,
                                status = event.status, exitCode = event.exitCode,
                            ),
                        )
                        check(admission == null || admission == ControlAdmission.Accepted) {
                            "Conflicting terminal exit command ${event.terminalId.value}."
                        }
                        // A missing or completed owner is acknowledged without entering its mailbox.
                        async.hdel(pendingEventsKey(), ref).awaitRedisCancellable()
                        delivered++
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        terminalStoreLogger.warn(failure) { "Terminal event remains pending for ${ref.decodeToString()}" }
                    }
                }
                cursor = page
            } while (!cursor.isFinished)
            delivered
        }

    /** Checks the Redis live set, not an Agent's in-memory session registry. */
    suspend fun hasLiveTerminalForHost(agentId: AgentId, envId: EnvironmentId, generation: ConnectionGeneration): Boolean {
        if (isDisconnected(envId, generation)) return false
        val async = conn().async()
        for (raw in async.smembers(envGenKey(envId, generation)).awaitRedisCancellable().orEmpty()) {
            val ref = raw.decodeToString().takeIf(EnvironmentTerminalRef::isValid)?.let(::EnvironmentTerminalRef) ?: continue
            val fields = readMeta(ref)
            if (fields["agentId"] == agentId.value.toString() && fields["status"] == "running" &&
                fields["generation"] == generation.value.toString() && fields.binding() != null
            ) return !isDisconnected(envId, generation)
        }
        return false
    }

    /** Numeric daemon identity never needs to pass through a public route result. */
    suspend fun runningBinding(ref: EnvironmentTerminalRef): SessionLookupKey? {
        val fields = readMeta(ref)
        if (fields["status"] != "running") return null
        return fields.binding()?.takeUnless { isDisconnected(it.environmentId, it.generation) }
    }

    private fun Map<String, String>.binding(): SessionLookupKey? {
        return SessionLookupKey(
            environmentId = this["environmentId"]?.let(::EnvironmentId) ?: return null,
            generation = this["generation"]?.toLongOrNull()?.let(::ConnectionGeneration) ?: return null,
            sessionId = this["sessionId"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null,
            registrationNonce = this["registrationNonce"]?.takeIf { it.isNotEmpty() } ?: return null,
        )
    }

    private suspend fun readMeta(ref: EnvironmentTerminalRef): Map<String, String> =
        conn().async().hgetall(metaKey(ref)).awaitRedisCancellable().orEmpty()
            .entries.associate { it.key.decodeToString() to it.value.decodeToString() }

    suspend fun get(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? =
        parseMeta(readMeta(ref))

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

    /**
     * Returns a coherent byte slice. A cursor inside a UTF-8 code point rounds forward
     * to the next boundary. A limit smaller than the next code point may return no
     * retained bytes; retry with a larger limit. The skipped retention gap does not
     * consume the limit.
     */
    suspend fun readOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): ReadTerminalResult {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_READ,
            ScriptOutputType.MULTI,
            arrayOf(metaKey(ref), bufKey(ref)),
            arrayOf(offset.toString().encodeToByteArray(), limit.toString().encodeToByteArray()),
        ) ?: return ReadTerminalResult.NotFound
        val code = (raw.getOrNull(0) as? Number)?.toLong() ?: -1L
        fun count(index: Int) = (raw[index] as Number).toLong().toULong()
        val total = count(1)
        return when (code) {
            -1L -> ReadTerminalResult.NotFound
            -2L -> ReadTerminalResult.OffsetOutOfRange(total)
            else -> {
                ReadTerminalResult.Chunk(
                    StdoutSlice(
                        head = raw[2] as ByteArray,
                        tail = raw[3] as ByteArray,
                        omittedByteCount = count(4),
                        offset = count(5),
                        nextOffset = count(6),
                        totalByteCount = total,
                    ),
                )
            }
        }
    }

    fun followOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalFollowChunk> = flow {
        pubSub.withSubscription(channel(ref)) { wakeups ->
            var cursor = offset
            var initialEmitted = false
            while (true) {
                val summary = get(ref) ?: throw BusinessRejected(BusinessErrorCode.SHELL_NOT_REGISTERED)
                val slice = when (val result = readOutput(ref, cursor, ActiveTextMaxChunkBytes.toUInt())) {
                    ReadTerminalResult.NotFound -> throw BusinessRejected(BusinessErrorCode.SHELL_NOT_REGISTERED)
                    ReadTerminalResult.NotRetained -> throw BusinessRejected(BusinessErrorCode.OUTPUT_NOT_RETAINED)
                    is ReadTerminalResult.OffsetOutOfRange -> throw BusinessRejected(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
                    is ReadTerminalResult.Chunk -> result.slice
                }
                val nextCursor = slice.nextOffset
                val advanced = nextCursor > cursor
                val done = summary.status != EnvironmentTerminalStatus.Running && nextCursor >= slice.totalByteCount
                if (!initialEmitted || advanced || done) {
                    emit(
                        EnvironmentTerminalFollowChunk(
                            ref = ref,
                            status = summary.status,
                            exitCode = summary.exitCode,
                            offset = slice.offset,
                            nextOffset = nextCursor,
                            totalByteCount = slice.totalByteCount,
                            text = slice.renderedBytes().decodeToString(),
                        ),
                    )
                    initialEmitted = true
                    cursor = nextCursor
                }
                if (done) return@withSubscription
                if (advanced && cursor < slice.totalByteCount) continue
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

    /** Subscribe before the first read so an exit between admission and collection cannot be missed. */
    fun observe(ref: EnvironmentTerminalRef): Flow<EnvironmentTerminalSummary?> = flow {
        pubSub.withSubscription(channel(ref)) { wakeups ->
            while (true) {
                val summary = get(ref)
                emit(summary)
                if (summary == null || summary.status != EnvironmentTerminalStatus.Running) return@withSubscription
                // Recheck even on a quiet channel: Redis expiry does not publish a terminal update.
                val next = withTimeoutOrNull(TerminalKeepalive) { wakeups.receiveCatching() }
                if (next?.isClosed == true) throw next.exceptionOrNull() ?: BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                while (wakeups.tryReceive().isSuccess) { /* coalesce */ }
            }
        }
    }.distinctUntilChanged()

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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { pubSub.close() }
        bytesConn?.let { bytesConn = null; runCatching { it.closeAsync() } }
    }

    private fun parseMeta(m: Map<String, String>): EnvironmentTerminalSummary? {
        val ref = runCatching { EnvironmentTerminalRef(m["ref"] ?: return null) }.getOrNull() ?: return null
        val envId = m["environmentId"] ?: return null
        val command = m["command"] ?: ""
        return EnvironmentTerminalSummary(
            ref = ref,
            environmentId = envId,
            environmentName = m["environmentName"] ?: envId,
            agentId = m["agentId"]?.takeIf { it.isNotEmpty() }?.toIntOrNull()?.let(::AgentId),
            // T09/T16a remove these required fields from the RPC DTO itself.
            // Never project daemon binding values across that boundary.
            sessionId = 0,
            registrationNonce = "",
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
        // Keep raw bytes in Redis, compacted as head || tail. The byte intervals
        // live in metadata; omission markers are rendered only for text consumers.
        private val LUA_BUFFER_LAYOUT = """
            local function layout(meta)
                local fields = redis.call('HMGET', meta, 'totalByteCount', 'headEnd', 'tailStart', 'retainedStartOffset')
                local total = tonumber(fields[1]) or 0
                local oldStart = tonumber(fields[4]) or 0
                return total, tonumber(fields[2]) or (oldStart == 0 and total or 0),
                    tonumber(fields[3]) or (oldStart == 0 and total or oldStart)
            end
            local function continuation(b)
                return b >= 128 and b < 192
            end
            local function skipContinuation(bytes, first)
                local last = math.min(#bytes, first + 2)
                while first <= last and continuation(string.byte(bytes, first)) do first = first + 1 end
                return first
            end
            local function completePrefix(bytes)
                local i = #bytes
                while i > math.max(0, #bytes - 4) and continuation(string.byte(bytes, i)) do i = i - 1 end
                if i < 1 then return bytes end
                local b = string.byte(bytes, i)
                local width = b >= 240 and b <= 244 and 4 or b >= 224 and b <= 239 and 3
                    or b >= 194 and b <= 223 and 2 or 1
                if #bytes - i + 1 < width then return string.sub(bytes, 1, i - 1) end
                return bytes
            end
        """.trimIndent()
        private val LUA_STORE_OUTPUT = """
            local function storeOutput(meta, bufKey, offset, delta, quota, budget, now)
                local total, headEnd, tailStart = layout(meta)
                local nextTotal = offset + #delta
                if nextTotal <= total then return false end
                if offset < total then
                    delta, offset = string.sub(delta, total - offset + 1), total
                end
                if headEnd == total and offset == total and nextTotal <= quota then
                    redis.call('APPEND', bufKey, delta)
                    headEnd, tailStart = nextTotal, nextTotal
                else
                    local buf = redis.call('GET', bufKey) or ''
                    local head = string.sub(buf, 1, math.min(headEnd, budget))
                    if headEnd == total and offset == total and headEnd < budget then
                        head = head .. string.sub(delta, 1, budget - headEnd)
                    end
                    head = completePrefix(head)
                    local suffix = delta
                    if offset == total and #suffix < budget then
                        -- The previous contiguous suffix is either the tail or
                        -- the entire pre-overflow buffer.
                        local available = headEnd == total and #buf or (#buf - headEnd)
                        local take = math.min(available, budget - #suffix)
                        suffix = string.sub(buf, #buf - take + 1) .. suffix
                    end
                    local first = math.max(1, #suffix - budget + 1, #suffix - (nextTotal - #head) + 1)
                    suffix = string.sub(suffix, skipContinuation(suffix, first))
                    headEnd, tailStart = #head, nextTotal - #suffix
                    redis.call('SET', bufKey, head .. suffix)
                end
                redis.call('HSET', meta, 'headEnd', headEnd, 'tailStart', tailStart,
                    'totalByteCount', nextTotal, 'updatedAtMs', now,
                    'retainedStartOffset', headEnd > 0 and 0 or tailStart)
                return true
            end
        """.trimIndent()
        private val LUA_REGISTER = RedisLuaScript(
            LUA_BUFFER_LAYOUT + "\n" + LUA_STORE_OUTPUT + "\n" + """
            local leaseMs = ARGV[11]
            redis.call('HSET', KEYS[1],
                'ref', ARGV[1], 'environmentId', ARGV[2], 'environmentName', ARGV[3],
                'generation', ARGV[4], 'agentId', ARGV[5], 'sessionId', ARGV[6],
                'registrationNonce', ARGV[7], 'command', ARGV[8], 'cwd', ARGV[9],
                'status', 'running', 'exitCode', '', 'totalByteCount', 0,
                'headEnd', 0, 'tailStart', 0, 'retainedStartOffset', 0,
                'createdAtMs', ARGV[10], 'updatedAtMs', ARGV[10],
                'expiresAtMs', leaseMs, 'leaseDeadlineMs', leaseMs,
                'name', ARGV[12], 'shell', ARGV[13], 'notifyOnExit', ARGV[20])
            local quota, budget = tonumber(ARGV[15]), tonumber(ARGV[16])
            storeOutput(KEYS[1], KEYS[2], 0, ARGV[17], quota, budget, ARGV[10])
            storeOutput(KEYS[1], KEYS[2], tonumber(ARGV[18]), ARGV[19], quota, budget, ARGV[10])
            if KEYS[3] ~= '' then redis.call('SET', KEYS[3], ARGV[1]) end
            redis.call('SADD', KEYS[4], ARGV[1])
            redis.call('SADD', KEYS[5], ARGV[1])
            if leaseMs ~= '' then redis.call('ZADD', KEYS[6], tonumber(leaseMs), ARGV[1]) end
            if ARGV[21] == '1' then redis.call('PUBLISH', ARGV[14], '1') end
            return 1
            """.trimIndent(),
        )
        private val LUA_APPEND = RedisLuaScript(
            LUA_BUFFER_LAYOUT + "\n" + LUA_STORE_OUTPUT + "\n" + """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            if storeOutput(KEYS[1], KEYS[2], tonumber(ARGV[1]), ARGV[5], tonumber(ARGV[2]), tonumber(ARGV[6]), ARGV[3]) then
                redis.call('PUBLISH', ARGV[4], 'o')
                return 1
            end
            return 2
            """.trimIndent(),
        )
        private val LUA_TOUCH_RUNNING = RedisLuaScript(
            """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            redis.call('HSET', KEYS[1], 'updatedAtMs', ARGV[1])
            return 1
            """.trimIndent(),
        )
        private val LUA_MARK_TERMINAL = RedisLuaScript(
            """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            local ttl = math.floor(tonumber(ARGV[6]))
            local agentId = redis.call('HGET', KEYS[1], 'agentId')
            local enqueue = ARGV[10] == '1' and agentId and agentId ~= ''
                and redis.call('HGET', KEYS[1], 'notifyOnExit') == '1'
            if enqueue then
                local payload = cjson.encode({
                    agentId = tonumber(agentId), terminalId = ARGV[1],
                    name = redis.call('HGET', KEYS[1], 'name'),
                    command = redis.call('HGET', KEYS[1], 'command'),
                    status = ARGV[2], exitCode = tonumber(ARGV[3]) or cjson.null
                })
                redis.call('HSET', KEYS[6], ARGV[1], payload)
            end
            redis.call('HSET', KEYS[1], 'status', ARGV[2], 'exitCode', ARGV[3], 'updatedAtMs', ARGV[4], 'expiresAtMs', ARGV[5], 'leaseDeadlineMs', '')
            if ARGV[9] ~= '' then redis.call('HSET', KEYS[1], 'disconnectDiagnostic', ARGV[9]) end
            redis.call('PEXPIRE', KEYS[1], ttl)
            redis.call('PEXPIRE', KEYS[2], ttl)
            if KEYS[3] ~= '' and redis.call('GET', KEYS[3]) == ARGV[1] then redis.call('PEXPIRE', KEYS[3], ttl) end
            redis.call('SREM', KEYS[4], ARGV[1])
            redis.call('ZREM', KEYS[5], ARGV[1])
            redis.call('PUBLISH', ARGV[7], ARGV[2])
            redis.call('PUBLISH', ARGV[8], '1')
            return enqueue and 2 or 1
            """.trimIndent(),
        )
        private val LUA_READ = RedisLuaScript(
            LUA_BUFFER_LAYOUT + "\n" + """
            local status = redis.call('HGET', KEYS[1], 'status')
            if not status then return {-1, 0} end
            local offset, limit = tonumber(ARGV[1]), tonumber(ARGV[2])
            local total, headEnd, tailStart = layout(KEYS[1])
            if offset > total then return {-2, total} end
            if limit == 0 or offset == total then return {0, total, '', '', 0, offset, offset} end
            local function readSlice(pos, available, limit)
                if available == 0 then return '', 0 end
                local prefix = redis.call('GETRANGE', KEYS[2], pos, pos + math.min(3, available) - 1)
                local skip = skipContinuation(prefix, 1) - 1
                local count = math.min(available - skip, limit)
                if count <= 0 then return '', skip end
                local chunk = redis.call('GETRANGE', KEYS[2], pos + skip, pos + skip + count - 1)
                return completePrefix(chunk), skip
            end
            local head, tail, omitted = '', '', 0
            local cursor = offset
            if cursor < headEnd then
                local skip
                head, skip = readSlice(cursor, headEnd - cursor, limit)
                offset, cursor = offset + skip, cursor + skip + #head
                limit = limit - #head
                if cursor < headEnd and status ~= 'running' and headEnd == total and limit >= total - cursor then
                    -- An incomplete final code point cannot be completed after exit.
                    return {0, total, head, '', total - cursor, offset, total}
                end
            end
            if cursor >= headEnd and limit > 0 then
                omitted = math.max(0, tailStart - cursor)
                cursor = cursor + omitted
                if cursor < total then
                    local skip
                    tail, skip = readSlice(headEnd + cursor - tailStart, total - cursor, limit)
                    if omitted > 0 then omitted = omitted + skip else offset = offset + skip end
                    cursor = cursor + skip + #tail
                    if cursor < total and status ~= 'running' and tail == '' and limit >= total - cursor then
                        omitted, cursor = omitted + total - cursor, total
                    end
                end
            end
            if omitted == 0 then head, tail = head .. tail, '' end
            return {0, total, head, tail, omitted, offset, cursor}
            """.trimIndent(),
        )
    }
}
