@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalActiveLease
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRetention
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.github.stream29.kodex.utils.shellclient.StdoutBufferHeadTailRetentionPercent
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.lettuce.core.Range
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val terminalStoreLogger = KotlinLogging.logger {}
private val TerminalKeepalive: Duration = 20.seconds
private const val ExpiryWakeupSlackMs = 250L
private const val MinExpiryWakeupMs = 25L
private const val IndexZsetExpiryPaddingMillis: Long = 60_000L

internal data class StoredTerminalRecord(
    val summary: EnvironmentTerminalSummary,
    val totalByteCount: ULong,
    val retainedStartOffset: ULong,
    val updatedAt: Instant,
    val storageExpireAt: Instant,
) {
    fun toDetails(): EnvironmentTerminalDetails = EnvironmentTerminalDetails(
        ref = summary.ref,
        environmentId = summary.environmentId,
        environmentName = summary.environmentName,
        agentId = summary.agentId,
        name = summary.name,
        command = summary.command,
        cwd = summary.cwd,
        shell = summary.shell,
        lifecycle = summary.lifecycle,
        createdAt = summary.createdAt,
        updatedAt = updatedAt,
        totalByteCount = totalByteCount,
        retainedStartOffset = retainedStartOffset,
        hardDeadlineAt = summary.hardDeadlineAt,
    )
}

internal sealed interface ReadTerminalResult {
    data object NotFound : ReadTerminalResult
    data object NotRetained : ReadTerminalResult
    data class OffsetOutOfRange(val totalByteCount: ULong) : ReadTerminalResult
    data class Chunk(val record: StoredTerminalRecord, val slice: StdoutSlice) : ReadTerminalResult
}

internal fun ReadTerminalResult.requireChunk(): ReadTerminalResult.Chunk = when (this) {
    ReadTerminalResult.NotFound -> rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
    ReadTerminalResult.NotRetained -> rejectBusiness(BusinessErrorCode.OUTPUT_NOT_RETAINED)
    is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
    is ReadTerminalResult.Chunk -> this
}

internal sealed interface TerminalHttpReportResult {
    data class Accepted(val acceptedOffset: ULong, val leaseSeconds: Long) : TerminalHttpReportResult
    data class Conflict(val expectedOffset: ULong) : TerminalHttpReportResult
    data object Forbidden : TerminalHttpReportResult
    data object Gone : TerminalHttpReportResult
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

/**
 * Redis-backed store for environment terminal lifecycles, bounded 256 KiB UTF-8-safe head/tail
 * output buffers, 60s rolling leases, 1m post-exit/kill retention, O(n) ZSET indexes, and
 * Pub/Sub change/output wakeups.
 */
internal class EnvironmentTerminalStore(
    private val sharedClient: SharedRedisClient,
    private val keyPrefix: String = "kodex:env-terminal:v1",
    private val activeLease: Duration = EnvironmentTerminalActiveLease,
    private val postTerminalRetention: Duration = EnvironmentTerminalRetention,
    private val maxRetainedBytes: Int = EnvironmentTerminalMaxRetainedBytes,
    private val clock: Clock = Clock.System,
    headTailRetentionPercent: Int = StdoutBufferHeadTailRetentionPercent,
) : AutoCloseable {
    init {
        require(activeLease.isPositive())
        require(postTerminalRetention.isPositive())
        require(maxRetainedBytes >= 0)
        require(headTailRetentionPercent in 0..50)
    }

    private val segmentBudget = (maxRetainedBytes.toLong() * headTailRetentionPercent / 100).toInt()
    private val pubSub = RedisPubSubBus(sharedClient)
    private val closed = AtomicBoolean(false)
    private val connMutex = Mutex()
    @Volatile
    private var bytesConn: StatefulRedisConnection<ByteArray, ByteArray>? = null
    private val deliveryLock = Mutex()

    private fun prefix(): String = keyPrefix.trimEnd(':')
    private fun metaKey(ref: EnvironmentTerminalRef) = "${prefix()}:meta:${ref.value}".encodeToByteArray()
    private fun bufKey(ref: EnvironmentTerminalRef) = "${prefix()}:buf:${ref.value}".encodeToByteArray()
    private fun allZsetKey() = "${prefix()}:all:terminals".encodeToByteArray()
    private fun envZsetKey(envId: EnvironmentId) = "${prefix()}:env:${envId.value}:terminals".encodeToByteArray()
    private fun sessionZsetKey(agentId: AgentId) = "${prefix()}:session:${agentId.value}:terminals".encodeToByteArray()
    private fun envZsetPrefix() = "${prefix()}:env:"
    private fun sessionZsetPrefix() = "${prefix()}:session:"
    private fun leasesKey() = "${prefix()}:leases".encodeToByteArray()
    private fun pendingEventsKey() = "${prefix()}:terminal-event-outbox".encodeToByteArray()
    private fun channel(ref: EnvironmentTerminalRef) = "${prefix()}:ch:${ref.value}"
    private fun changesPrefix() = "${prefix()}:changes:"
    private fun changesChannel(environmentId: EnvironmentId?, agentId: AgentId?) = changesPrefix() + when {
        agentId != null -> "agent:${agentId.value}"
        environmentId != null -> "env:${environmentId.value}"
        else -> "all"
    }

    @Volatile
    internal var triggerTerminalEventDrain: () -> Unit = {}

    @Volatile
    internal var onTerminalTerminated: (EnvironmentTerminalRef) -> Unit = {}

    private suspend fun conn(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        bytesConn?.takeIf { it.isOpen }?.let { return it }
        return connMutex.withLock {
            if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
            bytesConn?.takeIf { it.isOpen }?.let { return@withLock it }
            sharedClient.connectBytes().also { bytesConn = it }
        }
    }

    /**
     * Pre-registers a terminal in `running` state with a 60s rolling lease BEFORE dispatching
     * `SpawnTerminal` over WSS so immediate HTTP output reports never race with registration.
     */
    suspend fun createPendingRunning(
        ref: EnvironmentTerminalRef = EnvironmentTerminalRef.random(),
        environmentId: EnvironmentId,
        environmentName: String,
        agentId: AgentId? = null,
        name: String = "",
        command: String,
        cwd: String,
        shell: String? = null,
        ttlSeconds: Long? = null,
        notifyOnExit: Boolean = true,
    ): EnvironmentTerminalSummary {
        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        val hardDeadline = ttlSeconds?.let { now + it.seconds }
        val resolvedName = name.takeIf(String::isValidIntentName)
            ?: command.takeIf(String::isValidIntentName) ?: "Terminal command"
        val sessionKey = agentId?.let(::sessionZsetKey) ?: byteArrayOf()

        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_CREATE_PENDING,
            ScriptOutputType.INTEGER,
            arrayOf(
                metaKey(ref),
                allZsetKey(),
                envZsetKey(environmentId),
                sessionKey,
                leasesKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                environmentId.value.encodeToByteArray(),
                environmentName.encodeToByteArray(),
                (agentId?.value?.toString() ?: "").encodeToByteArray(),
                resolvedName.encodeToByteArray(),
                command.encodeToByteArray(),
                cwd.encodeToByteArray(),
                (shell ?: "").encodeToByteArray(),
                nowMs.toString().encodeToByteArray(),
                activeLeaseMs.toString().encodeToByteArray(),
                (hardDeadline?.toEpochMilliseconds()?.toString() ?: "").encodeToByteArray(),
                (if (notifyOnExit) "1" else "0").encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
            ),
        )

        return EnvironmentTerminalSummary(
            ref = ref,
            environmentId = environmentId.value,
            environmentName = environmentName,
            agentId = agentId,
            name = resolvedName,
            command = command,
            cwd = cwd,
            shell = shell?.takeIf(String::isNotEmpty),
            lifecycle = TerminalLifecycle.Running,
            createdAt = Instant.fromEpochMilliseconds(nowMs),
            hardDeadlineAt = hardDeadline?.let { Instant.fromEpochMilliseconds(it.toEpochMilliseconds()) },
        )
    }

    /**
     * Rolls back a pre-registered pending terminal when `SpawnTerminal` fails cleanly before
     * starting (e.g. offline, bad cwd, tool error). Emits no exit outbox event and revokes any
     * issued terminal CLI credential.
     */
    suspend fun rollbackSpawn(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
    ) {
        val sessionKey = agentId?.let(::sessionZsetKey) ?: byteArrayOf()
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_ROLLBACK,
            ScriptOutputType.INTEGER,
            arrayOf(
                metaKey(ref),
                bufKey(ref),
                allZsetKey(),
                envZsetKey(environmentId),
                sessionKey,
                leasesKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                environmentId.value.encodeToByteArray(),
                (agentId?.value?.toString() ?: "").encodeToByteArray(),
                channel(ref).encodeToByteArray(),
            ),
        )
        onTerminalTerminated(ref)
    }

    /**
     * Processes one ordered HTTP terminal report from an Environment Agent (`POST /agent/v1/terminals/{ref}/report`).
     *
     * Verifies environment ownership, checks `killed` / `exited` tombstones and `--ttl` hard deadlines,
     * enforces monotonic `offset`, applies idempotent overlap-safe 256 KiB UTF-8-safe head/tail buffering,
     * refreshes the 60s rolling lease (or seals `exited` with 1m retention), and enqueues exit outbox events.
     */
    suspend fun acceptHttpReport(
        ref: EnvironmentTerminalRef,
        callerEnvironmentId: EnvironmentId,
        offset: ULong,
        deltaBytes: ByteArray,
        exitCode: Int?,
    ): TerminalHttpReportResult {
        val nowMs = clock.now().toEpochMilliseconds()
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        val retentionMs = postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L)
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_REPORT,
            ScriptOutputType.MULTI,
            arrayOf(
                metaKey(ref),
                bufKey(ref),
                allZsetKey(),
                envZsetKey(callerEnvironmentId),
                leasesKey(),
                pendingEventsKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                callerEnvironmentId.value.encodeToByteArray(),
                offset.toString().encodeToByteArray(),
                deltaBytes,
                (exitCode?.toString() ?: "").encodeToByteArray(),
                nowMs.toString().encodeToByteArray(),
                activeLeaseMs.toString().encodeToByteArray(),
                retentionMs.toString().encodeToByteArray(),
                maxRetainedBytes.toString().encodeToByteArray(),
                segmentBudget.toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                sessionZsetPrefix().encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
            ),
        ) ?: return TerminalHttpReportResult.Gone

        val statusCode = (raw.getOrNull(0) as? Number)?.toLong() ?: 410L
        val totalBytes = ((raw.getOrNull(1) as? Number)?.toLong() ?: 0L).toULong()
        val terminalSignal = (raw.getOrNull(2) as? Number)?.toLong() ?: 0L

        if (terminalSignal >= 1L) {
            onTerminalTerminated(ref)
        }
        if (terminalSignal == 2L) {
            triggerTerminalEventDrain()
        }

        return when (statusCode) {
            200L -> TerminalHttpReportResult.Accepted(
                acceptedOffset = totalBytes,
                leaseSeconds = activeLease.inWholeSeconds.coerceAtLeast(1L),
            )
            409L -> TerminalHttpReportResult.Conflict(expectedOffset = totalBytes)
            403L -> TerminalHttpReportResult.Forbidden
            else -> TerminalHttpReportResult.Gone
        }
    }

    /**
     * Authoritatively transitions a `running` terminal to `killed` with 1m retention tombstone
     * so subsequent HTTP reports immediately receive `410 Gone` and kill the remote process tree.
     */
    suspend fun markKilled(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? {
        val nowMs = clock.now().toEpochMilliseconds()
        val retentionMs = postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L)
        val outcome = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_KILL,
            ScriptOutputType.INTEGER,
            arrayOf(
                metaKey(ref),
                bufKey(ref),
                allZsetKey(),
                leasesKey(),
                pendingEventsKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                nowMs.toString().encodeToByteArray(),
                retentionMs.toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                envZsetPrefix().encodeToByteArray(),
                sessionZsetPrefix().encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
            ),
        ) ?: 0L
        if (outcome >= 1L) {
            onTerminalTerminated(ref)
        }
        if (outcome == 2L) {
            triggerTerminalEventDrain()
        }
        return get(ref)
    }

    /**
     * Disables future background exit/kill outbox notifications for a running terminal.
     * Used when a `spawn_terminal` wait settles while still running and `notify_on_exit` is `false`.
     */
    suspend fun disableExitNotification(ref: EnvironmentTerminalRef) {
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_DISABLE_NOTIFY,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref)),
            emptyArray(),
        )
    }

    suspend fun markStdinClosed(ref: EnvironmentTerminalRef): Boolean =
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_TOUCH_RUNNING,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref)),
            arrayOf(clock.now().toEpochMilliseconds().toString().encodeToByteArray()),
        ) == 1L

    /**
     * Fast Redis liveness check for terminal-bound `AgentCli` credentials.
     */
    suspend fun isTerminalRunning(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
    ): Boolean {
        val fields = readMeta(ref)
        if (fields["status"] != "running") return false
        if (fields["environmentId"] != environmentId.value) return false
        if (agentId != null && fields["agentId"] != agentId.value.toString()) return false
        return true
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
                                terminalId = event.terminalId,
                                name = event.name,
                                command = event.command,
                                status = event.status,
                                exitCode = event.exitCode,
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

    private suspend fun readMeta(ref: EnvironmentTerminalRef): Map<String, String> =
        conn().async().hgetall(metaKey(ref)).awaitRedisCancellable().orEmpty().decodeFields()

    suspend fun get(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? =
        getRecord(ref)?.summary

    suspend fun getRecord(ref: EnvironmentTerminalRef): StoredTerminalRecord? =
        parseMeta(readMeta(ref))

    suspend fun getDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails? =
        getRecord(ref)?.toDetails()

    private data class TerminalListSnapshot(
        val summaries: List<EnvironmentTerminalSummary>,
        val earliestScoreMs: Long?,
    )

    /**
     * O(n) listing over the narrowest ZSET index (`session`, `env`, or `all`), lazily pruning
     * expired entries before reading metadata.
     */
    suspend fun list(environmentId: EnvironmentId? = null, agentId: AgentId? = null): List<EnvironmentTerminalSummary> =
        listWithEarliestExpiry(environmentId, agentId).summaries

    private suspend fun listWithEarliestExpiry(environmentId: EnvironmentId?, agentId: AgentId?): TerminalListSnapshot {
        val async = conn().async()
        val indexKey = when {
            agentId != null -> sessionZsetKey(agentId)
            environmentId != null -> envZsetKey(environmentId)
            else -> allZsetKey()
        }
        val pruneBefore = (clock.now().toEpochMilliseconds() - ExpiryWakeupSlackMs).toDouble()
        async.zremrangebyscore(indexKey, Range.create(Double.NEGATIVE_INFINITY, pruneBefore)).awaitRedisCancellable()
        val rawEntries = async.zrangeWithScores(indexKey, 0L, -1L).awaitRedisCancellable().orEmpty()
        val pending = rawEntries.mapNotNull { entry ->
            val ref = runCatching { EnvironmentTerminalRef(entry.value.decodeToString()) }.getOrNull() ?: return@mapNotNull null
            entry.score.toLong() to async.hgetall(metaKey(ref))
        }
        var earliestScoreMs: Long? = null
        val out = ArrayList<EnvironmentTerminalSummary>(pending.size)
        for ((score, metadata) in pending) {
            val summary = parseMeta(metadata.awaitRedisCancellable().orEmpty().decodeFields())?.summary ?: continue
            if (environmentId != null && summary.environmentId != environmentId.value) continue
            if (agentId != null && summary.agentId != agentId) continue
            if (earliestScoreMs == null) earliestScoreMs = score
            out += summary
        }
        return TerminalListSnapshot(
            out.sortedWith(compareByDescending<EnvironmentTerminalSummary> { it.createdAt }.thenBy { it.ref.value }),
            earliestScoreMs,
        )
    }

    fun observeList(environmentId: EnvironmentId? = null, agentId: AgentId? = null): Flow<List<EnvironmentTerminalSummary>> = flow {
        pubSub.withSubscription(changesChannel(environmentId, agentId)) { events ->
            while (true) {
                val (summaries, earliestScoreMs) = listWithEarliestExpiry(environmentId, agentId)
                emit(summaries)
                val signal = if (earliestScoreMs == null) events.receiveCatching()
                else withTimeoutOrNull(waitUntilExpiry(earliestScoreMs)) { events.receiveCatching() }
                if (signal?.isClosed == true) {
                    signal.exceptionOrNull()?.let { throw it }
                    return@withSubscription
                }
                while (events.tryReceive().isSuccess) { /* coalesce bursts */ }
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
        return when (code) {
            -1L -> ReadTerminalResult.NotFound
            -2L -> ReadTerminalResult.OffsetOutOfRange(count(1))
            else -> {
                val fields = (raw[7] as List<*>).chunked(2).associate { (key, value) ->
                    (key as ByteArray).decodeToString() to (value as ByteArray).decodeToString()
                }
                val record = parseMeta(fields) ?: return ReadTerminalResult.NotFound
                ReadTerminalResult.Chunk(
                    record = record,
                    slice = StdoutSlice(
                        head = raw[2] as ByteArray,
                        tail = raw[3] as ByteArray,
                        omittedByteCount = count(4),
                        offset = count(5),
                        nextOffset = count(6),
                        totalByteCount = count(1),
                    ),
                )
            }
        }
    }

    private fun waitUntilExpiry(scoreMs: Long): Long =
        (scoreMs - clock.now().toEpochMilliseconds() + ExpiryWakeupSlackMs)
            .coerceIn(MinExpiryWakeupMs, TerminalKeepalive.inWholeMilliseconds)

    fun followOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
        pubSub.withSubscription(channel(ref)) { wakeups ->
            var cursor = offset
            var initialEmitted = false
            while (true) {
                val (record, slice) = readOutput(ref, cursor, ActiveTextMaxChunkBytes.toUInt()).requireChunk()
                val lifecycle = record.summary.lifecycle
                val advanced = slice.nextOffset > cursor
                val done = lifecycle != TerminalLifecycle.Running && slice.nextOffset >= slice.totalByteCount
                if (!initialEmitted || advanced || done) {
                    emit(EnvironmentTerminalOutputFrame(ref, lifecycle, slice))
                    initialEmitted = true
                    cursor = slice.nextOffset
                }
                if (done) return@withSubscription
                if (advanced && cursor < slice.totalByteCount) continue
                // A bounded wait also resamples Redis when the key expires without a Pub/Sub message.
                val signal = withTimeoutOrNull(waitUntilExpiry(record.storageExpireAt.toEpochMilliseconds())) {
                    wakeups.receiveCatching()
                }
                if (signal?.isClosed == true) throw signal.exceptionOrNull() ?: BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                while (wakeups.tryReceive().isSuccess) { /* coalesce bursts */ }
            }
        }
    }

    /** Subscribe before the first read so an exit between admission and collection cannot be missed. */
    fun observe(ref: EnvironmentTerminalRef): Flow<EnvironmentTerminalSummary?> = flow {
        pubSub.withSubscription(channel(ref)) { wakeups ->
            while (true) {
                val summary = get(ref)
                emit(summary)
                if (summary == null || summary.lifecycle != TerminalLifecycle.Running) return@withSubscription
                // Recheck even on a quiet channel: Redis expiry does not publish a terminal update.
                val next = withTimeoutOrNull(TerminalKeepalive) { wakeups.receiveCatching() }
                if (next?.isClosed == true) throw next.exceptionOrNull() ?: BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                while (wakeups.tryReceive().isSuccess) { /* coalesce */ }
            }
        }
    }.distinctUntilChanged()

    suspend fun dueHardDeadlines(now: Instant): List<EnvironmentTerminalSummary> {
        val async = conn().async()
        val rawList = async.zrangebyscore(leasesKey(), Range.create(Double.NEGATIVE_INFINITY, now.toEpochMilliseconds().toDouble()))
            .awaitRedisCancellable().orEmpty()
        val stale = mutableListOf<ByteArray>()
        val due = mutableListOf<EnvironmentTerminalSummary>()
        for (raw in rawList) {
            val summary = runCatching { EnvironmentTerminalRef(raw.decodeToString()) }.getOrNull()?.let { get(it) }
            if (summary == null || summary.lifecycle != TerminalLifecycle.Running) stale += raw else due += summary
        }
        if (stale.isNotEmpty()) runCatching { async.zrem(leasesKey(), *stale.toTypedArray()).awaitRedisCancellable() }
        return due
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { pubSub.close() }
        bytesConn?.let { bytesConn = null; runCatching { it.closeAsync() } }
    }

    private fun Map<ByteArray, ByteArray>.decodeFields(): Map<String, String> =
        entries.associate { it.key.decodeToString() to it.value.decodeToString() }

    private fun parseMeta(m: Map<String, String>): StoredTerminalRecord? {
        val ref = runCatching { EnvironmentTerminalRef(m["ref"] ?: return null) }.getOrNull() ?: return null
        val envId = m["environmentId"] ?: return null
        val command = m["command"] ?: ""
        val lifecycle = when (m["status"]) {
            "running" -> TerminalLifecycle.Running
            "exited" -> TerminalLifecycle.Exited(m["exitCode"]?.toIntOrNull() ?: return null)
            "killed" -> TerminalLifecycle.Killed
            else -> return null
        }
        return StoredTerminalRecord(
            summary = EnvironmentTerminalSummary(
                ref = ref,
                environmentId = envId,
                environmentName = m["environmentName"] ?: envId,
                agentId = m["agentId"]?.toIntOrNull()?.let(::AgentId),
                name = m["name"]?.takeIf { it.isNotEmpty() } ?: command,
                command = command,
                cwd = m["cwd"] ?: "~",
                shell = m["shell"]?.takeIf { it.isNotEmpty() },
                lifecycle = lifecycle,
                createdAt = Instant.fromEpochMilliseconds(m["createdAtMs"]?.toLongOrNull() ?: 0L),
                hardDeadlineAt = m["hardDeadlineMs"]?.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) },
            ),
            totalByteCount = m["totalByteCount"]?.toULongOrNull() ?: 0uL,
            retainedStartOffset = m["retainedStartOffset"]?.toULongOrNull() ?: 0uL,
            updatedAt = Instant.fromEpochMilliseconds(m["updatedAtMs"]?.toLongOrNull() ?: 0L),
            storageExpireAt = Instant.fromEpochMilliseconds(m["expiresAtMs"]?.toLongOrNull() ?: return null),
        )
    }

    private companion object {
        private val LUA_PUBLISH_CHANGES = """
            local function publishChanges(prefix, envId, agentId)
                redis.call('PUBLISH', prefix .. 'all', '1')
                if envId ~= '' then redis.call('PUBLISH', prefix .. 'env:' .. envId, '1') end
                if agentId ~= '' then redis.call('PUBLISH', prefix .. 'agent:' .. agentId, '1') end
            end
        """.trimIndent()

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

        private val LUA_CREATE_PENDING = RedisLuaScript(
            LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = tonumber(ARGV[9])
            local activeLeaseMs = math.floor(tonumber(ARGV[10]))
            local leaseExpireAt = nowMs + activeLeaseMs
            local hardDeadline = tonumber(ARGV[11])
            local paddingMs = math.floor(tonumber(ARGV[14]))
            local keyTtl = activeLeaseMs + paddingMs
            redis.call('HSET', KEYS[1],
                'ref', ARGV[1], 'environmentId', ARGV[2], 'environmentName', ARGV[3],
                'agentId', ARGV[4], 'name', ARGV[5], 'command', ARGV[6],
                'cwd', ARGV[7], 'shell', ARGV[8],
                'status', 'running', 'exitCode', '',
                'totalByteCount', 0, 'headEnd', 0, 'tailStart', 0, 'retainedStartOffset', 0,
                'createdAtMs', ARGV[9], 'updatedAtMs', ARGV[9],
                'expiresAtMs', tostring(leaseExpireAt), 'hardDeadlineMs', ARGV[11],
                'notifyOnExit', ARGV[12])
            redis.call('PEXPIRE', KEYS[1], activeLeaseMs)
            local function touchZset(zkey)
                if zkey ~= '' then
                    redis.call('ZADD', zkey, leaseExpireAt, ARGV[1])
                    if redis.call('PTTL', zkey) < keyTtl then redis.call('PEXPIRE', zkey, keyTtl) end
                end
            end
            touchZset(KEYS[2])
            touchZset(KEYS[3])
            touchZset(KEYS[4])
            if hardDeadline then redis.call('ZADD', KEYS[5], hardDeadline, ARGV[1]) end
            publishChanges(ARGV[13], ARGV[2], ARGV[4])
            return 1
            """.trimIndent(),
        )

        private val LUA_ROLLBACK = RedisLuaScript(
            LUA_PUBLISH_CHANGES + "\n" + """
            local removed = redis.call('DEL', KEYS[1], KEYS[2])
            removed = removed + redis.call('ZREM', KEYS[3], ARGV[1])
            removed = removed + redis.call('ZREM', KEYS[4], ARGV[1])
            if KEYS[5] ~= '' then removed = removed + redis.call('ZREM', KEYS[5], ARGV[1]) end
            redis.call('ZREM', KEYS[6], ARGV[1])
            if removed > 0 then
                redis.call('PUBLISH', ARGV[5], 'removed')
                publishChanges(ARGV[2], ARGV[3], ARGV[4])
            end
            return 1
            """.trimIndent(),
        )

        private val LUA_REPORT = RedisLuaScript(
            LUA_BUFFER_LAYOUT + "\n" + LUA_STORE_OUTPUT + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local status = redis.call('HGET', KEYS[1], 'status')
            if not status then return {410, 0, 0} end
            local envId = redis.call('HGET', KEYS[1], 'environmentId')
            if envId ~= ARGV[2] then return {403, 0, 0} end
            local total = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or 0
            if status == 'killed' then return {410, total, 0} end
            if status == 'exited' then
                if ARGV[5] ~= '' then return {200, total, 0} else return {410, total, 0} end
            end
            local nowMs = tonumber(ARGV[6])
            local activeLeaseMs = math.floor(tonumber(ARGV[7]))
            local retentionMs = math.floor(tonumber(ARGV[8]))
            local paddingMs = math.floor(tonumber(ARGV[14]))
            local agentId = redis.call('HGET', KEYS[1], 'agentId') or ''
            local sessionKey = (agentId ~= '') and (ARGV[13] .. agentId .. ':terminals') or ''
            local function touchZsets(expireAtMs, ttlMs)
                local keyTtl = ttlMs + paddingMs
                redis.call('ZADD', KEYS[3], expireAtMs, ARGV[1])
                if redis.call('PTTL', KEYS[3]) < keyTtl then redis.call('PEXPIRE', KEYS[3], keyTtl) end
                redis.call('ZADD', KEYS[4], expireAtMs, ARGV[1])
                if redis.call('PTTL', KEYS[4]) < keyTtl then redis.call('PEXPIRE', KEYS[4], keyTtl) end
                if sessionKey ~= '' then
                    redis.call('ZADD', sessionKey, expireAtMs, ARGV[1])
                    if redis.call('PTTL', sessionKey) < keyTtl then redis.call('PEXPIRE', sessionKey, keyTtl) end
                end
            end
            local function enqueueOutboxIfNeeded(finalStatus, finalExitCode)
                if agentId ~= '' and redis.call('HGET', KEYS[1], 'notifyOnExit') == '1' then
                    local payload = cjson.encode({
                        agentId = tonumber(agentId),
                        terminalId = ARGV[1],
                        name = redis.call('HGET', KEYS[1], 'name') or '',
                        command = redis.call('HGET', KEYS[1], 'command') or '',
                        status = finalStatus,
                        exitCode = finalExitCode or cjson.null
                    })
                    redis.call('HSET', KEYS[6], ARGV[1], payload)
                    return 1
                end
                return 0
            end
            local hardDeadline = tonumber(redis.call('HGET', KEYS[1], 'hardDeadlineMs'))
            if hardDeadline and nowMs >= hardDeadline then
                local expireAt = nowMs + retentionMs
                local enqueued = enqueueOutboxIfNeeded('killed', nil)
                redis.call('HSET', KEYS[1], 'status', 'killed', 'exitCode', '',
                    'updatedAtMs', ARGV[6], 'expiresAtMs', tostring(expireAt))
                redis.call('PEXPIRE', KEYS[1], retentionMs)
                if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], retentionMs) end
                touchZsets(expireAt, retentionMs)
                redis.call('ZREM', KEYS[5], ARGV[1])
                redis.call('PUBLISH', ARGV[11], 'killed')
                publishChanges(ARGV[12], envId, agentId)
                return {410, total, enqueued == 1 and 2 or 1}
            end
            local offset = tonumber(ARGV[3])
            if offset > total then return {409, total, 0} end
            local appended = false
            local delta = ARGV[4]
            if #delta > 0 and (offset + #delta) > total then
                appended = storeOutput(KEYS[1], KEYS[2], offset, delta, tonumber(ARGV[9]), tonumber(ARGV[10]), ARGV[6])
                total = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or total
            end
            if ARGV[5] ~= '' then
                local exitCodeNum = tonumber(ARGV[5])
                local expireAt = nowMs + retentionMs
                local enqueued = enqueueOutboxIfNeeded('exited', exitCodeNum)
                redis.call('HSET', KEYS[1], 'status', 'exited', 'exitCode', ARGV[5],
                    'updatedAtMs', ARGV[6], 'expiresAtMs', tostring(expireAt))
                redis.call('PEXPIRE', KEYS[1], retentionMs)
                if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], retentionMs) end
                touchZsets(expireAt, retentionMs)
                redis.call('ZREM', KEYS[5], ARGV[1])
                redis.call('PUBLISH', ARGV[11], 'exited')
                publishChanges(ARGV[12], envId, agentId)
                return {200, total, enqueued == 1 and 2 or 1}
            else
                local leaseExpireAt = nowMs + activeLeaseMs
                redis.call('HSET', KEYS[1], 'updatedAtMs', ARGV[6], 'expiresAtMs', tostring(leaseExpireAt))
                redis.call('PEXPIRE', KEYS[1], activeLeaseMs)
                if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], activeLeaseMs) end
                touchZsets(leaseExpireAt, activeLeaseMs)
                if appended then redis.call('PUBLISH', ARGV[11], 'o') end
                return {200, total, 0}
            end
            """.trimIndent(),
        )

        private val LUA_KILL = RedisLuaScript(
            LUA_PUBLISH_CHANGES + "\n" + """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            local nowMs = tonumber(ARGV[2])
            local retentionMs = math.floor(tonumber(ARGV[3]))
            local expireAt = nowMs + retentionMs
            local paddingMs = math.floor(tonumber(ARGV[8]))
            local keyTtl = retentionMs + paddingMs
            local envId = redis.call('HGET', KEYS[1], 'environmentId') or ''
            local agentId = redis.call('HGET', KEYS[1], 'agentId') or ''
            local enqueue = agentId ~= '' and redis.call('HGET', KEYS[1], 'notifyOnExit') == '1'
            if enqueue then
                local payload = cjson.encode({
                    agentId = tonumber(agentId),
                    terminalId = ARGV[1],
                    name = redis.call('HGET', KEYS[1], 'name') or '',
                    command = redis.call('HGET', KEYS[1], 'command') or '',
                    status = 'killed',
                    exitCode = cjson.null
                })
                redis.call('HSET', KEYS[5], ARGV[1], payload)
            end
            redis.call('HSET', KEYS[1], 'status', 'killed', 'exitCode', '',
                'updatedAtMs', ARGV[2], 'expiresAtMs', tostring(expireAt))
            redis.call('PEXPIRE', KEYS[1], retentionMs)
            if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], retentionMs) end
            redis.call('ZADD', KEYS[3], expireAt, ARGV[1])
            if redis.call('PTTL', KEYS[3]) < keyTtl then redis.call('PEXPIRE', KEYS[3], keyTtl) end
            if envId ~= '' then
                local envKey = ARGV[6] .. envId .. ':terminals'
                redis.call('ZADD', envKey, expireAt, ARGV[1])
                if redis.call('PTTL', envKey) < keyTtl then redis.call('PEXPIRE', envKey, keyTtl) end
            end
            if agentId ~= '' then
                local sessionKey = ARGV[7] .. agentId .. ':terminals'
                redis.call('ZADD', sessionKey, expireAt, ARGV[1])
                if redis.call('PTTL', sessionKey) < keyTtl then redis.call('PEXPIRE', sessionKey, keyTtl) end
            end
            redis.call('ZREM', KEYS[4], ARGV[1])
            redis.call('PUBLISH', ARGV[4], 'killed')
            publishChanges(ARGV[5], envId, agentId)
            return enqueue and 2 or 1
            """.trimIndent(),
        )

        private val LUA_DISABLE_NOTIFY = RedisLuaScript(
            """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            redis.call('HSET', KEYS[1], 'notifyOnExit', '0')
            return 1
            """.trimIndent(),
        )

        private val LUA_TOUCH_RUNNING = RedisLuaScript(
            """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            redis.call('HSET', KEYS[1], 'updatedAtMs', ARGV[1])
            return 1
            """.trimIndent(),
        )

        private val LUA_READ = RedisLuaScript(
            LUA_BUFFER_LAYOUT + "\n" + """
            local status = redis.call('HGET', KEYS[1], 'status')
            if not status then return {-1, 0} end
            local offset, limit = tonumber(ARGV[1]), tonumber(ARGV[2])
            local total, headEnd, tailStart = layout(KEYS[1])
            if offset > total then return {-2, total} end
            local function result(head, tail, omitted, start, nextOffset)
                return {0, total, head, tail, omitted, start, nextOffset, redis.call('HGETALL', KEYS[1])}
            end
            if limit == 0 or offset == total then return result('', '', 0, offset, offset) end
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
                    return result(head, '', total - cursor, offset, total)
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
            return result(head, tail, omitted, offset, cursor)
            """.trimIndent(),
        )
    }
}
