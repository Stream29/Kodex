@file:OptIn(
    kotlin.time.ExperimentalTime::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlin.uuid.ExperimentalUuidApi::class,
)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalActiveLease
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRetention
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.*
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.github.stream29.kodex.utils.shellclient.StdoutBufferHeadTailRetentionPercent
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.lettuce.core.KeyValue
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

private val terminalStoreLogger = KotlinLogging.logger {}
private val TerminalKeepalive: Duration = 20.seconds
private const val ExpiryWakeupSlackMs = 250L
private const val MinExpiryWakeupMs = 25L
private const val IndexZsetExpiryPaddingMillis: Long = 60_000L
private const val FrozenTicketRetentionMillis: Long = 24L * 60L * 60L * 1000L
private const val ReapBatchSize: Long = 64L
private const val ReapDispatchConcurrency: Int = 16
private const val TerminalFollowChunkBytes: Int = 16 * 1024

private val TerminalOutboxJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

internal enum class TerminalMetaProjection(val fields: List<String>) {
    Liveness(
        listOf(
            "status",
            "environmentId",
            "agentId",
        ),
    ),
    Record(
        listOf(
            "ref",
            "environmentId",
            "agentId",
            "name",
            "command",
            "cwd",
            "shell",
            "status",
            "exitCode",
            "totalByteCount",
            "retainedStartOffset",
            "createdAtMs",
            "updatedAtMs",
            "expiresAtMs",
            "hardDeadlineMs",
        ),
    ),
    ;

    val encodedKeys: Array<ByteArray> = Array(fields.size) { fields[it].encodeToByteArray() }
}

internal fun decodeTerminalMeta(
    fields: List<String>,
    values: List<KeyValue<ByteArray, ByteArray>>,
): Map<String, String> {
    if (values.size != fields.size) return emptyMap()
    return buildMap(fields.size) {
        for (index in fields.indices) {
            val entry = values[index]
            if (entry.hasValue()) {
                put(fields[index], entry.value.decodeToString())
            }
        }
    }
}

internal fun isTerminalRunningMeta(
    fields: Map<String, String>,
    environmentId: EnvironmentId,
    agentId: AgentId?,
): Boolean {
    if (fields["status"] != "running") return false
    if (fields["environmentId"] != environmentId.value) return false
    if (agentId != null && fields["agentId"] != agentId.value.toString()) return false
    return true
}

internal fun parseTerminalMeta(
    m: Map<String, String>,
    resolveEnvironmentName: (String) -> String,
): TerminalRecord? {
    val ref = runCatching { EnvironmentTerminalRef(m["ref"] ?: return null) }.getOrNull() ?: return null
    val envId = m["environmentId"] ?: return null
    val command = m["command"] ?: ""
    val lifecycle = when (m["status"]) {
        "running" -> TerminalLifecycle.Running
        "exited" -> TerminalLifecycle.Exited(m["exitCode"]?.toIntOrNull() ?: return null)
        "killed" -> TerminalLifecycle.Killed
        else -> return null
    }
    return TerminalRecord(
        summary = EnvironmentTerminalSummary(
            ref = ref,
            environmentId = envId,
            environmentName = resolveEnvironmentName(envId),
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

/**
 * Redis-backed store for environment terminal lifecycles, bounded 256 KiB UTF-8-safe head/tail
 * output buffers, 60s rolling leases, 1m post-exit/kill retention, O(n) ZSET indexes, and
 * Pub/Sub change/output wakeups.
 */
public class RedisEnvironmentTerminalStore(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    namespace: String,
    private val environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList()),
    private val activeLease: Duration = EnvironmentTerminalActiveLease,
    private val postTerminalRetention: Duration = EnvironmentTerminalRetention,
    private val maxRetainedBytes: Int = EnvironmentTerminalMaxRetainedBytes,
    private val clock: Clock? = null,
    headTailRetentionPercent: Int = StdoutBufferHeadTailRetentionPercent,
    private val emptyListRecheck: Duration = TerminalKeepalive,
) : TerminalStore, AutoCloseable {
    init {
        require(emptyListRecheck.isFinite() && emptyListRecheck.inWholeMilliseconds > 0L)
        require(activeLease.isPositive())
        require(postTerminalRetention.isPositive())
        require(maxRetainedBytes >= 0)
        require(headTailRetentionPercent in 0..50)
    }

    private val segmentBudget = (maxRetainedBytes.toLong() * headTailRetentionPercent / 100).toInt()
    private val keyPrefix = namespace.trimEnd(':').also { require(it.isNotBlank()) }
    private val closed = AtomicBoolean(false)
    private val deliveryLock = Mutex()

    private fun metaKey(ref: EnvironmentTerminalRef) = "$keyPrefix:meta:${ref.value}".encodeToByteArray()
    private fun bufKey(ref: EnvironmentTerminalRef) = "$keyPrefix:buf:${ref.value}".encodeToByteArray()
    private fun allZsetKey() = "$keyPrefix:all:terminals".encodeToByteArray()
    private fun envZsetKey(envId: EnvironmentId) = "$keyPrefix:env:${envId.value}:terminals".encodeToByteArray()
    private fun sessionZsetKey(agentId: AgentId) = "$keyPrefix:session:${agentId.value}:terminals".encodeToByteArray()
    private fun envZsetPrefix() = "$keyPrefix:env:"
    private fun sessionZsetPrefix() = "$keyPrefix:session:"
    private fun leasesKey() = "$keyPrefix:leases".encodeToByteArray()
    private fun hardDeadlinesKey() = "$keyPrefix:hard-deadlines".encodeToByteArray()
    private fun provenanceKey() = "$keyPrefix:provenance".encodeToByteArray()
    private fun frozenTicketKey(ref: EnvironmentTerminalRef) = "$keyPrefix:ticket-frozen:${ref.value}".encodeToByteArray()
    private fun pendingEventsKey() = "$keyPrefix:terminal-event-outbox".encodeToByteArray()
    private fun channel(ref: EnvironmentTerminalRef) = "$keyPrefix:ch:${ref.value}"
    private fun changesPrefix() = "$keyPrefix:changes:"
    private fun changesChannel(environmentId: EnvironmentId?, agentId: AgentId?) = changesPrefix() + when {
        agentId != null -> "agent:${agentId.value}"
        environmentId != null -> "env:${environmentId.value}"
        else -> "all"
    }

    @Volatile
    private var triggerTerminalEventDrain: () -> Unit = {}

    @Volatile
    public var onTerminalTerminated: suspend (EnvironmentTerminalRef) -> Unit = {}

    private suspend fun conn(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        return redis.connectBytes()
    }

    // A store only borrows its connections and bus. Their lifetime belongs to the Redis owner.
    override fun close() {
        closed.set(true)
    }

    private fun EnvironmentDescriptor.terminalName() = displayName.ifBlank { hostname }.ifBlank { environmentId.value }

    override fun environmentName(id: String): String = environments.value.firstOrNull { it.environmentId.value == id }
        ?.terminalName() ?: id

    private fun List<EnvironmentDescriptor>.namesById() = associate { it.environmentId.value to it.terminalName() }

    private fun clockOverrideArg(): ByteArray =
        clock?.now()?.toEpochMilliseconds()?.toString().orEmpty().encodeToByteArray()

    override suspend fun currentTime(): Instant {
        clock?.let { return it.now() }
        val raw = conn().async().time().awaitRedisCancellable()
        check(raw != null && raw.size >= 2) { "Redis TIME returned unexpected response." }
        val seconds = raw[0].decodeToString().toLong()
        val micros = raw[1].decodeToString().toLong()
        return Instant.fromEpochMilliseconds(Math.addExact(Math.multiplyExact(seconds, 1000L), micros / 1000L))
    }

    /**
     * Atomically claims an absent dispatch ticket directly into `dispatching` (version 2),
     * writing running metadata, immutable exit provenance, rolling active lease, optional `--ttl`
     * hard deadline, and directory ZSET indexes under one server clock read.
     *
     * Returns non-null only when this call wins the first claim; returns `null` if frozen, expired,
     * already claimed/terminated, or owned by another ticket.
     */
    override suspend fun claimDispatchTicket(
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
        environmentId: EnvironmentId,
        agentId: AgentId?,
        rootAgentId: AgentId?,
        notifyOnExit: Boolean,
        name: String,
        command: String,
        cwd: String,
        shell: String?,
        ttlSeconds: Long?,
        prepareDeadlineEpochMs: Long?,
    ): EnvironmentTerminalSummary? {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        val ttlMs = ttlSeconds?.let { Math.multiplyExact(it, 1000L) }
        val resolvedName = name.takeIf(String::isValidIntentName)
            ?: command.takeIf(String::isValidIntentName) ?: "Terminal command"
        val sessionKey = agentId?.let(::sessionZsetKey) ?: byteArrayOf()

        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_CLAIM_DISPATCH_TICKET,
            ScriptOutputType.MULTI,
            arrayOf(
                metaKey(ref),
                allZsetKey(),
                envZsetKey(environmentId),
                sessionKey,
                provenanceKey(),
                frozenTicketKey(ref),
                leasesKey(),
                hardDeadlinesKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                dispatchTicket.encodeToByteArray(),
                environmentId.value.encodeToByteArray(),
                (agentId?.value?.toString() ?: "").encodeToByteArray(),
                (rootAgentId?.value?.toString() ?: "").encodeToByteArray(),
                resolvedName.encodeToByteArray(),
                command.encodeToByteArray(),
                cwd.encodeToByteArray(),
                (shell ?: "").encodeToByteArray(),
                (ttlMs?.toString() ?: "").encodeToByteArray(),
                activeLeaseMs.toString().encodeToByteArray(),
                (if (notifyOnExit) "1" else "0").encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                prepareDeadlineEpochMs?.toString().orEmpty().encodeToByteArray(),
                clockOverrideArg(),
            ),
        )
        val rc = (raw?.getOrNull(0) as? Number)?.toLong()
        return when (rc) {
            1L -> {
                val createdAtMs = (raw.getOrNull(1) as? ByteArray)?.decodeToString()?.toLongOrNull()
                    ?: throw IllegalStateException("Missing createdAtMs in Redis ticket claim response for ${ref.value}.")
                val hardDeadlineMs = (raw.getOrNull(2) as? ByteArray)?.decodeToString()?.takeIf(String::isNotEmpty)?.toLongOrNull()
                EnvironmentTerminalSummary(
                    ref = ref,
                    environmentId = environmentId.value,
                    environmentName = environmentName(environmentId.value),
                    agentId = agentId,
                    name = resolvedName,
                    command = command,
                    cwd = cwd,
                    shell = shell?.takeIf(String::isNotEmpty),
                    lifecycle = TerminalLifecycle.Running,
                    createdAt = Instant.fromEpochMilliseconds(createdAtMs),
                    hardDeadlineAt = hardDeadlineMs?.let(Instant::fromEpochMilliseconds),
                )
            }
            -1L, -2L, -3L, -4L -> null
            else -> throw IllegalStateException("Unexpected Redis ticket claim outcome ($rc) for ${ref.value}.")
        }
    }

    /**
     * Atomically adjudicates and freezes an unclaimed preparing ticket so concurrent or late callers
     * cannot claim or dispatch it. Leaves `dispatching`, `terminated`, and foreign tickets intact.
     */
    override suspend fun freezePreparingTicket(
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): TerminalTicketFreezeOutcome {
        val rc = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_FREEZE_PREPARING_TICKET,
            ScriptOutputType.INTEGER,
            arrayOf(
                provenanceKey(),
                frozenTicketKey(ref),
                metaKey(ref),
                bufKey(ref),
                allZsetKey(),
                leasesKey(),
                hardDeadlinesKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                dispatchTicket.encodeToByteArray(),
                FrozenTicketRetentionMillis.toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                envZsetPrefix().encodeToByteArray(),
                sessionZsetPrefix().encodeToByteArray(),
            ),
        )
        return when (rc) {
            0L -> TerminalTicketFreezeOutcome.ForeignTicket
            1L -> TerminalTicketFreezeOutcome.Frozen
            2L -> TerminalTicketFreezeOutcome.Dispatching
            3L -> {
                triggerTerminalEventDrain()
                TerminalTicketFreezeOutcome.TerminatedPendingAck
            }
            else -> throw IllegalStateException("Unexpected Redis ticket freeze outcome ($rc) for ${ref.value}.")
        }
    }

    /**
     * Convenience wrapper for non-PG unit/buffer tests: generates a random ticket and claims it
     * directly into `dispatching` with a rolling lease in a single Redis call.
     */
    override suspend fun createPendingRunning(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId?,
        name: String,
        command: String,
        cwd: String,
        shell: String?,
        ttlSeconds: Long?,
        notifyOnExit: Boolean,
    ): EnvironmentTerminalSummary {
        val ticket = Uuid.generateV7().toString()
        return checkNotNull(
            claimDispatchTicket(
                ref = ref,
                dispatchTicket = ticket,
                environmentId = environmentId,
                agentId = agentId,
                rootAgentId = null,
                notifyOnExit = notifyOnExit,
                name = name,
                command = command,
                cwd = cwd,
                shell = shell,
                ttlSeconds = ttlSeconds,
            ),
        ) { "Failed to claim freshly generated terminal ticket ${ref.value}." }
    }

    /**
     * Rolls back a pre-registered pending terminal when `SpawnTerminal` fails cleanly before
     * starting (e.g. offline, bad cwd, tool error). Emits no exit outbox event, freezes the
     * ticket if supplied, clears provenance/lease, and revokes any issued terminal CLI credential.
     */
    override suspend fun rollbackSpawn(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId?,
        dispatchTicket: String?,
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
                hardDeadlinesKey(),
                provenanceKey(),
                frozenTicketKey(ref),
                pendingEventsKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                environmentId.value.encodeToByteArray(),
                (agentId?.value?.toString() ?: "").encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                (dispatchTicket ?: "").encodeToByteArray(),
                FrozenTicketRetentionMillis.toString().encodeToByteArray(),
            ),
        )
        runBestEffortRevoke(ref)
    }

    /**
     * Processes one ordered HTTP terminal report from an Environment Agent (`POST /agent/v1/terminals/{ref}/report`).
     *
     * Verifies environment ownership, checks `killed` / `exited` tombstones and `--ttl` hard deadlines,
     * enforces monotonic `offset`, applies idempotent overlap-safe 256 KiB UTF-8-safe head/tail buffering,
     * refreshes the 60s rolling lease (or seals `exited` with 1m retention), and atomically writes ALL
     * terminal exits (including `notifyOnExit = false` and ownerless terminals) to `terminal-event-outbox`.
     */
    override suspend fun acceptHttpReport(
        ref: EnvironmentTerminalRef,
        callerEnvironmentId: EnvironmentId,
        offset: ULong,
        deltaBytes: ByteArray,
        exitCode: Int?,
    ): TerminalHttpReportResult {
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
                hardDeadlinesKey(),
                pendingEventsKey(),
                provenanceKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                callerEnvironmentId.value.encodeToByteArray(),
                offset.toString().encodeToByteArray(),
                deltaBytes,
                (exitCode?.toString() ?: "").encodeToByteArray(),
                clockOverrideArg(),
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

        if (terminalSignal == 2L) {
            triggerTerminalEventDrain()
        }
        if (terminalSignal >= 1L) {
            runBestEffortRevoke(ref)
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
     * so subsequent HTTP reports immediately receive `410 Gone` and kill the remote process tree,
     * while unconditionally recording the `Killed` fact in `terminal-event-outbox`.
     */
    override suspend fun markKilled(ref: EnvironmentTerminalRef): Boolean {
        if (killBatch(ref).isEmpty()) return false
        runBestEffortRevoke(ref)
        return true
    }

    private suspend fun runBestEffortRevoke(ref: EnvironmentTerminalRef) {
        try {
            onTerminalTerminated(ref)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // The Redis tombstone already denies terminal liveness; never block outbox or peer items.
            terminalStoreLogger.warn(failure) { "Failed to revoke credentials for terminated terminal ${ref.value}." }
        }
    }

    private suspend fun runBestEffortKill(
        environmentId: EnvironmentId,
        ref: EnvironmentTerminalRef,
        kill: suspend (EnvironmentId, EnvironmentTerminalRef) -> Unit,
    ) {
        try {
            kill(environmentId, ref)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            terminalStoreLogger.warn(failure) {
                "Failed to dispatch KillTerminal for ${ref.value} on ${environmentId.value}."
            }
        }
    }

    /** Only the replica winning the Redis transition dispatches KillTerminal. */
    public fun startLeaseReaper(
        scope: CoroutineScope, events: TerminalEventPort,
        kill: suspend (EnvironmentId, EnvironmentTerminalRef) -> Unit,
    ): Job = scope.launch(CoroutineName("cloud-env-terminal-lease-reaper")) {
        val requests = Channel<Unit>(Channel.CONFLATED)
        triggerTerminalEventDrain = { requests.trySend(Unit) }
        try {
            coroutineScope {
                launch(CoroutineName("cloud-env-terminal-outbox-drainer")) {
                    while (isActive) {
                        try {
                            drainTerminalExitOutbox(events)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Terminal outbox drain failed" }
                        }
                        val signal = withTimeoutOrNull(1.seconds) { requests.receiveCatching() }
                        if (signal?.isClosed == true) {
                            signal.exceptionOrNull()?.let { throw it }
                            return@launch
                        }
                        while (requests.tryReceive().isSuccess) { /* coalesce bursts */ }
                    }
                }
                launch(CoroutineName("cloud-env-terminal-hard-deadline-reaper")) {
                    while (isActive) {
                        delay(1.seconds)
                        try {
                            val due = reapHardDeadlines()
                            if (due.isNotEmpty()) {
                                val semaphore = Semaphore(ReapDispatchConcurrency)
                                coroutineScope {
                                    for ((ref, env) in due) {
                                        launch {
                                            semaphore.withPermit {
                                                runBestEffortRevoke(ref)
                                                runBestEffortKill(env, ref, kill)
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Environment terminal hard-deadline reaper failed" }
                        }
                    }
                }
                launch(CoroutineName("cloud-env-terminal-lease-reaper-loop")) {
                    while (isActive) {
                        delay(1.seconds)
                        try {
                            reapExpiredTerminals(kill)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Environment terminal lease reaper failed" }
                        }
                    }
                }
            }
        } finally {
            triggerTerminalEventDrain = {}
            requests.close()
        }
    }

    private suspend fun reapHardDeadlines(): List<Pair<EnvironmentTerminalRef, EnvironmentId>> =
        killBatch(null)

    private suspend fun killBatch(
        ref: EnvironmentTerminalRef?,
    ): List<Pair<EnvironmentTerminalRef, EnvironmentId>> {
        val killed = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_KILL,
            ScriptOutputType.MULTI,
            arrayOf(allZsetKey(), leasesKey(), hardDeadlinesKey(), pendingEventsKey(), provenanceKey()),
            arrayOf(
                ref?.value.orEmpty().encodeToByteArray(),
                clockOverrideArg(),
                postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L).toString().encodeToByteArray(),
                keyPrefix.encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                ReapBatchSize.toString().encodeToByteArray(),
            ),
        ).orEmpty()
        if (killed.isNotEmpty()) triggerTerminalEventDrain()
        return killed.chunked(2).map { (id, env) ->
            EnvironmentTerminalRef(id.decodeToString()) to EnvironmentId(env.decodeToString())
        }
    }

    /** Suppress Owner notification without suppressing the exit fact or explicit listeners. */
    override suspend fun disableExitNotification(ref: EnvironmentTerminalRef) {
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_DISABLE_NOTIFY,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), provenanceKey()),
            arrayOf(ref.value.encodeToByteArray()),
        )
    }

    /**
     * Executes `LUA_TOUCH_RUNNING` to update `updatedAtMs` only while `status == 'running'`,
     * keeping `terminal details.updatedAt` visible after EOF writes without extending key TTL
     * or storing a `stdinClosed` flag (the Daemon authoritatively enforces `SHELL_STDIN_CLOSED`).
     */
    override suspend fun markStdinClosed(ref: EnvironmentTerminalRef): Boolean =
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_TOUCH_RUNNING,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref)),
            arrayOf(clockOverrideArg()),
        ) == 1L

    /**
     * Fast Redis liveness check for terminal-bound `AgentCli` credentials.
     */
    override suspend fun isTerminalRunning(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId?,
    ): Boolean = isTerminalRunningMeta(
        fields = readMeta(ref, TerminalMetaProjection.Liveness),
        environmentId = environmentId,
        agentId = agentId,
    )

    public suspend fun pendingExits(refs: Set<EnvironmentTerminalRef>): Set<EnvironmentTerminalRef> {
        if (refs.isEmpty()) return emptySet()
        if (refs.size == 1) {
            val exists = conn().async().hexists(provenanceKey(), refs.single().value.encodeToByteArray()).awaitRedisCancellable()
            return if (exists == true) refs else emptySet()
        }
        val pending = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_PENDING_EXITS, ScriptOutputType.MULTI, arrayOf(provenanceKey()),
            refs.map { it.value.encodeToByteArray() }.toTypedArray(),
        )
        return checkNotNull(pending).mapTo(hashSetOf()) { EnvironmentTerminalRef(it.decodeToString()) }
    }

    /** Verify the frozen bytes and ticket before delivery, ACK only after PG commits. */
    private suspend fun drainTerminalExitOutbox(
        events: TerminalEventPort,
    ): Int = deliveryLock.withLock {
        val async = conn().async()
        var cursor: ScanCursor = ScanCursor.INITIAL
        var drained = 0
        do {
            val page = async.hscan(pendingEventsKey(), cursor, ScanArgs.Builder.limit(64))
                .awaitRedisCancellable() ?: break
            for ((refBytes, payloadBytes) in page.map) {
                val rawRef = refBytes.decodeToString()
                try {
                    val event = try {
                        TerminalOutboxJson.decodeFromString(
                            TerminalOutboxEvent.serializer(), payloadBytes.decodeToString(throwOnInvalidSequence = true),
                        )
                    } catch (invalid: Exception) {
                        terminalStoreLogger.error(invalid) { "Invalid exit payload for $rawRef; isolating original entry." }
                        ackTerminalOutbox(refBytes, payloadBytes, null)
                        continue
                    }
                    if (event.ref.value != rawRef || event.dispatchTicket.isBlank() || event.version < 2 ||
                        (event.status == StableTerminalExitedEvent.Status.Exited) != (event.exitCode != null)
                    ) {
                        terminalStoreLogger.error { "Invalid exit identity, version or status for $rawRef; isolating entry." }
                        ackTerminalOutbox(refBytes, payloadBytes, null)
                        continue
                    }
                    val verified = conn().evalLuaScript<ByteArray, ByteArray, Long>(
                        LUA_VERIFY_OUTBOX, ScriptOutputType.INTEGER,
                        arrayOf(pendingEventsKey(), provenanceKey()),
                        arrayOf(refBytes, payloadBytes, event.dispatchTicket.encodeToByteArray(), event.version.toString().encodeToByteArray()),
                    )
                    if (verified != 1L) {
                        if (verified == -1L) {
                            terminalStoreLogger.error { "Exit provenance mismatch for $rawRef; isolating entry." }
                            ackTerminalOutbox(refBytes, payloadBytes, null)
                        }
                        continue
                    }
                    if (events.publish(event)) {
                        ackTerminalOutbox(refBytes, payloadBytes, event)
                        drained++
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    terminalStoreLogger.warn(failure) { "Terminal exit event remains pending in outbox for $rawRef" }
                }
            }
            cursor = page
        } while (!cursor.isFinished)
        drained
    }

    private data class LeaseReapResult(
        val progressed: Boolean,
        val disconnectedEnvironmentId: EnvironmentId?,
    )

    private suspend fun scanExpiredLeases(): List<ByteArray> =
        conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_SCAN_EXPIRED_LEASES,
            ScriptOutputType.MULTI,
            arrayOf(leasesKey()),
            arrayOf(clockOverrideArg(), ReapBatchSize.toString().encodeToByteArray()),
        ).orEmpty()

    private suspend fun reapLeaseOnce(ref: EnvironmentTerminalRef): LeaseReapResult {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_REAP_LEASE,
            ScriptOutputType.MULTI,
            arrayOf(
                metaKey(ref),
                bufKey(ref),
                allZsetKey(),
                leasesKey(),
                hardDeadlinesKey(),
                provenanceKey(),
                pendingEventsKey(),
                frozenTicketKey(ref),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                clockOverrideArg(),
                channel(ref).encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                envZsetPrefix().encodeToByteArray(),
                sessionZsetPrefix().encodeToByteArray(),
                FrozenTicketRetentionMillis.toString().encodeToByteArray(),
            ),
        ) ?: return LeaseReapResult(progressed = false, disconnectedEnvironmentId = null)
        val code = (raw.getOrNull(0) as? Number)?.toLong() ?: 0L
        return when (code) {
            2L -> {
                val envStr = (raw.getOrNull(1) as? ByteArray)?.decodeToString().orEmpty()
                LeaseReapResult(
                    progressed = true,
                    disconnectedEnvironmentId = envStr.takeIf(String::isNotEmpty)?.let(::EnvironmentId),
                )
            }
            1L -> LeaseReapResult(progressed = true, disconnectedEnvironmentId = null)
            else -> LeaseReapResult(progressed = false, disconnectedEnvironmentId = null)
        }
    }

    /**
     * Reaps terminals whose rolling active lease in [leasesKey] has expired, acquiring bounded
     * concurrency capacity before atomically re-verifying expiration, triggering outbox delivery
     * immediately for winners, and isolating best-effort kill and credential revocation.
     */
    private suspend fun reapExpiredTerminals(
        dispatchKill: suspend (EnvironmentId, EnvironmentTerminalRef) -> Unit,
    ) {
        val async = conn().async()
        while (true) {
            val due = scanExpiredLeases()
            if (due.isEmpty()) break
            val progressed = AtomicBoolean(false)
            val semaphore = Semaphore(ReapDispatchConcurrency)
            coroutineScope {
                for (raw in due) {
                    val rawStr = raw.decodeToString()
                    val ref = runCatching { EnvironmentTerminalRef(rawStr) }.getOrNull()
                    if (ref == null) {
                        val removed = try {
                            async.zrem(leasesKey(), raw).awaitRedisCancellable() ?: 0L
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Failed to remove malformed lease entry '$rawStr'." }
                            0L
                        }
                        if (removed > 0L) progressed.set(true)
                        continue
                    }
                    launch {
                        semaphore.withPermit {
                            val reaped = try {
                                reapLeaseOnce(ref)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                terminalStoreLogger.warn(failure) { "Failed to reap expired terminal lease ${ref.value}." }
                                return@withPermit
                            }
                            if (reaped.progressed) progressed.set(true)
                            val envId = reaped.disconnectedEnvironmentId
                            if (envId != null) {
                                triggerTerminalEventDrain()
                                runBestEffortKill(envId, ref, dispatchKill)
                                runBestEffortRevoke(ref)
                            }
                        }
                    }
                }
            }
            if (!progressed.get() || due.size < ReapBatchSize.toInt()) break
        }
    }

    private suspend fun ackTerminalOutbox(
        ref: ByteArray,
        rawPayload: ByteArray,
        verified: TerminalOutboxEvent?,
    ) {
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_ACK_OUTBOX,
            ScriptOutputType.INTEGER,
            arrayOf(
                pendingEventsKey(),
                provenanceKey(),
                leasesKey(),
                hardDeadlinesKey(),
                verified?.let { frozenTicketKey(it.ref) } ?: byteArrayOf(),
            ),
            arrayOf(
                ref,
                rawPayload,
                verified?.dispatchTicket.orEmpty().encodeToByteArray(),
                verified?.version?.toString().orEmpty().encodeToByteArray(),
                FrozenTicketRetentionMillis.toString().encodeToByteArray(),
            ),
        )
    }

    private suspend fun readMeta(
        ref: EnvironmentTerminalRef,
        projection: TerminalMetaProjection,
    ): Map<String, String> =
        decodeTerminalMeta(
            projection.fields,
            conn().async().hmget(metaKey(ref), *projection.encodedKeys).awaitRedisCancellable().orEmpty(),
        )

    override suspend fun get(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary? =
        getRecord(ref)?.summary

    override suspend fun getRecord(ref: EnvironmentTerminalRef): TerminalRecord? =
        parseMeta(readMeta(ref, TerminalMetaProjection.Record))

    override suspend fun getDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails? =
        getRecord(ref)?.toDetails()

    private data class TerminalListSnapshot(
        val summaries: List<EnvironmentTerminalSummary>,
        val earliestRemainingMs: Long?,
    )

    /**
     * O(n) listing over the narrowest ZSET index (`session`, `env`, or `all`), lazily pruning
     * expired entries under the server clock before reading metadata.
     */
    override suspend fun list(environmentId: EnvironmentId?, agentId: AgentId?): List<EnvironmentTerminalSummary> =
        listWithEarliestExpiry(environmentId, agentId).summaries

    private suspend fun listWithEarliestExpiry(environmentId: EnvironmentId?, agentId: AgentId?): TerminalListSnapshot {
        val async = conn().async()
        val indexKey = when {
            agentId != null -> sessionZsetKey(agentId)
            environmentId != null -> envZsetKey(environmentId)
            else -> allZsetKey()
        }
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_PRUNE_AND_LIST_INDEX,
            ScriptOutputType.MULTI,
            arrayOf(indexKey),
            arrayOf(clockOverrideArg(), ExpiryWakeupSlackMs.toString().encodeToByteArray()),
        ).orEmpty()
        if (raw.isEmpty()) return TerminalListSnapshot(emptyList(), null)
        val serverNowMs = raw[0].decodeToString().toLong()
        val pending = raw.drop(1).chunked(2).mapNotNull { pair ->
            if (pair.size < 2) return@mapNotNull null
            val ref = runCatching { EnvironmentTerminalRef(pair[0].decodeToString()) }.getOrNull() ?: return@mapNotNull null
            val scoreStr = pair[1].decodeToString()
            val scoreMs = scoreStr.toLongOrNull() ?: scoreStr.toDoubleOrNull()?.toLong() ?: return@mapNotNull null
            scoreMs to async.hgetall(metaKey(ref))
        }
        var earliestRemainingMs: Long? = null
        val names = environments.value.namesById()
        val out = ArrayList<EnvironmentTerminalSummary>(pending.size)
        for ((scoreMs, metadata) in pending) {
            val summary = parseMeta(metadata.awaitRedisCancellable().orEmpty().decodeFields(), names)?.summary ?: continue
            if (environmentId != null && summary.environmentId != environmentId.value) continue
            if (agentId != null && summary.agentId != agentId) continue
            if (earliestRemainingMs == null) earliestRemainingMs = scoreMs - serverNowMs
            out += summary
        }
        return TerminalListSnapshot(
            out.sortedWith(compareByDescending<EnvironmentTerminalSummary> { it.createdAt }.thenBy { it.ref.value }),
            earliestRemainingMs,
        )
    }

    override fun observeList(environmentId: EnvironmentId?, agentId: AgentId?): Flow<List<EnvironmentTerminalSummary>> = flow {
        bus.withSubscription(changesChannel(environmentId, agentId)) { events ->
            while (true) {
                val (summaries, earliestRemainingMs) = listWithEarliestExpiry(environmentId, agentId)
                emit(summaries)
                // An empty index has no expiry to wake us if the first creation signal is lost.
                val waitMs = earliestRemainingMs?.let(::waitForRemainingExpiry) ?: emptyListRecheck.inWholeMilliseconds
                val signal = withTimeoutOrNull(waitMs) { events.receiveCatching() }
                if (signal?.isClosed == true) {
                    signal.exceptionOrNull()?.let { throw it }
                    return@withSubscription
                }
                while (events.tryReceive().isSuccess) { /* coalesce bursts */ }
            }
        }
    }.combine(environments.map { it.namesById() }.distinctUntilChanged()) { summaries, names ->
        summaries.map { summary ->
            val name = names[summary.environmentId] ?: summary.environmentId
            if (name == summary.environmentName) summary else summary.copy(environmentName = name)
        }
    }.distinctUntilChanged()

    /**
     * Returns a coherent byte slice. A cursor inside a UTF-8 code point rounds forward
     * to the next boundary. A limit smaller than the next code point may return no
     * retained bytes; retry with a larger limit. The skipped retention gap does not
     * consume the limit.
     */
    override suspend fun readOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): TerminalReadResult =
        readOutputWithRemaining(ref, offset, limit).first

    private suspend fun readOutputWithRemaining(
        ref: EnvironmentTerminalRef,
        offset: ULong,
        limit: UInt,
    ): Pair<TerminalReadResult, Long> {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_READ,
            ScriptOutputType.MULTI,
            arrayOf(metaKey(ref), bufKey(ref)),
            arrayOf(offset.toString().encodeToByteArray(), limit.toString().encodeToByteArray(), clockOverrideArg()),
        ) ?: return TerminalReadResult.NotFound to 0L
        val code = (raw.getOrNull(0) as? Number)?.toLong() ?: -1L
        fun count(index: Int) = (raw[index] as Number).toLong().toULong()
        return when (code) {
            -1L -> TerminalReadResult.NotFound to 0L
            -2L -> TerminalReadResult.OffsetOutOfRange(count(1)) to 0L
            else -> {
                val fields = (raw[7] as List<*>).chunked(2).associate { (key, value) ->
                    (key as ByteArray).decodeToString() to (value as ByteArray).decodeToString()
                }
                val record = parseMeta(fields) ?: return TerminalReadResult.NotFound to 0L
                val remainingMs = (raw.getOrNull(8) as? Number)?.toLong() ?: 0L
                TerminalReadResult.Chunk(
                    record = record,
                    slice = StdoutSlice(
                        head = raw[2] as ByteArray,
                        tail = raw[3] as ByteArray,
                        omittedByteCount = count(4),
                        offset = count(5),
                        nextOffset = count(6),
                        totalByteCount = count(1),
                    ),
                ) to remainingMs
            }
        }
    }

    private fun waitForRemainingExpiry(remainingMs: Long): Long =
        (remainingMs + ExpiryWakeupSlackMs)
            .coerceIn(MinExpiryWakeupMs, TerminalKeepalive.inWholeMilliseconds)

    override fun followOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
        bus.withSubscription(channel(ref)) { wakeups ->
            var cursor = offset
            var initialEmitted = false
            while (true) {
                val (readResult, remainingMs) = readOutputWithRemaining(ref, cursor, TerminalFollowChunkBytes.toUInt())
                val (record, slice) = readResult.requireChunk()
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
                val signal = withTimeoutOrNull(waitForRemainingExpiry(remainingMs)) {
                    wakeups.receiveCatching()
                }
                if (signal?.isClosed == true) throw signal.exceptionOrNull() ?: BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                while (wakeups.tryReceive().isSuccess) { /* coalesce bursts */ }
            }
        }
    }

    /** Subscribe before the first read so an exit between admission and collection cannot be missed. */
    override fun observe(ref: EnvironmentTerminalRef): Flow<EnvironmentTerminalSummary?> = flow {
        bus.withSubscription(channel(ref)) { wakeups ->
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

    private fun Map<ByteArray, ByteArray>.decodeFields(): Map<String, String> =
        entries.associate { it.key.decodeToString() to it.value.decodeToString() }

    private fun parseMeta(m: Map<String, String>, names: Map<String, String>? = null): TerminalRecord? =
        parseTerminalMeta(m) { envId ->
            if (names == null) environmentName(envId) else names[envId] ?: envId
        }

    private companion object {
        private val LUA_CLOCK_HELPERS = """
            local function resolveNowMs(overrideArg)
                if overrideArg ~= nil and overrideArg ~= '' then
                    return math.floor(tonumber(overrideArg))
                end
                local t = redis.call('TIME')
                return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            end
            local function formatInt(n)
                return string.format('%.0f', math.floor(n))
            end
        """.trimIndent()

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

        private val LUA_JSON_HELPERS = """
            local function isPresent(v)
                return v ~= nil and v ~= cjson.null and v ~= ''
            end
            local function intStringOrEmpty(v)
                if not isPresent(v) then return '' end
                local n = tonumber(v)
                if n then return string.format('%.0f', math.floor(n)) end
                return tostring(v)
            end
            local function buildOutboxPayload(ref, metaKey, provKey, finalStatus, finalExitCode)
                local rawProv = redis.call('HGET', provKey, ref)
                local p = rawProv and cjson.decode(rawProv) or nil
                local dispatchTicket = (p and isPresent(p.dispatchTicket)) and p.dispatchTicket or redis.call('HGET', metaKey, 'dispatchTicket')
                if not isPresent(dispatchTicket) then dispatchTicket = cjson.null end
                local version = (p and tonumber(p.version)) or 1
                local envId = (p and isPresent(p.environmentId)) and tostring(p.environmentId) or (redis.call('HGET', metaKey, 'environmentId') or '')
                local ownerRaw = (p and isPresent(p.ownerAgentId)) and p.ownerAgentId or redis.call('HGET', metaKey, 'agentId')
                local ownerNum = isPresent(ownerRaw) and tonumber(ownerRaw) or cjson.null
                local rootRaw = (p and isPresent(p.rootAgentId)) and p.rootAgentId or redis.call('HGET', metaKey, 'rootAgentId')
                local rootNum = isPresent(rootRaw) and tonumber(rootRaw) or cjson.null
                local notifyBool
                if p and p.notifyOnExit ~= nil and p.notifyOnExit ~= cjson.null then
                    notifyBool = (p.notifyOnExit == true)
                else
                    notifyBool = (redis.call('HGET', metaKey, 'notifyOnExit') == '1')
                end
                local name = (p and isPresent(p.name)) and tostring(p.name) or (redis.call('HGET', metaKey, 'name') or '')
                local command = (p and isPresent(p.command)) and tostring(p.command) or (redis.call('HGET', metaKey, 'command') or '')
                local payload = cjson.encode({
                    ref = ref,
                    dispatchTicket = dispatchTicket,
                    version = version,
                    environmentId = envId,
                    ownerAgentId = ownerNum,
                    rootAgentId = rootNum,
                    notifyOnExit = notifyBool,
                    name = name,
                    command = command,
                    status = finalStatus,
                    exitCode = finalExitCode ~= nil and finalExitCode or cjson.null,
                })
                if p and p.ticketState == 'dispatching' then
                    p.ticketState = 'terminated'
                    p.exitPayload = payload
                    redis.call('HSET', provKey, ref, cjson.encode(p))
                end
                return payload
            end
        """.trimIndent()

        private val LUA_CLAIM_DISPATCH_TICKET = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = resolveNowMs(ARGV[16])
            if ARGV[15] ~= '' and nowMs >= tonumber(ARGV[15]) then return {-4, '', ''} end
            local ttlMs = ARGV[10] ~= '' and math.floor(tonumber(ARGV[10])) or nil
            if ttlMs ~= nil and ttlMs <= 0 then return {-4, '', ''} end
            if redis.call('EXISTS', KEYS[6]) == 1 then return {-1, '', ''} end
            if redis.call('HGET', KEYS[5], ARGV[1]) then return {-2, '', ''} end
            local activeLeaseMs = math.floor(tonumber(ARGV[11]))
            local leaseExpireAt = nowMs + activeLeaseMs
            local nowStr = formatInt(nowMs)
            local leaseExpireStr = formatInt(leaseExpireAt)
            local hardDeadline = ttlMs ~= nil and (nowMs + ttlMs) or nil
            local hardDeadlineStr = hardDeadline ~= nil and formatInt(hardDeadline) or ''
            local paddingMs = math.floor(tonumber(ARGV[14]))
            local keyTtl = activeLeaseMs + paddingMs
            local ownerNum = ARGV[4] ~= '' and tonumber(ARGV[4]) or cjson.null
            local rootNum = ARGV[5] ~= '' and tonumber(ARGV[5]) or cjson.null
            local prov = cjson.encode({
                ticketState = 'dispatching',
                prepareDeadlineEpochMs = ARGV[15],
                dispatchTicket = ARGV[2],
                version = 2,
                environmentId = ARGV[3],
                ownerAgentId = ownerNum,
                rootAgentId = rootNum,
                notifyOnExit = (ARGV[12] == '1'),
                name = ARGV[6],
                command = ARGV[7],
                cwd = ARGV[8],
                shell = ARGV[9],
                hardDeadlineMs = hardDeadline or cjson.null,
            })
            redis.call('HSET', KEYS[5], ARGV[1], prov)
            redis.call('ZADD', KEYS[7], leaseExpireAt, ARGV[1])
            if hardDeadline ~= nil then
                redis.call('ZADD', KEYS[8], hardDeadline, ARGV[1])
            end
            redis.call('HSET', KEYS[1],
                'ref', ARGV[1], 'dispatchTicket', ARGV[2],
                'environmentId', ARGV[3],
                'agentId', ARGV[4], 'rootAgentId', ARGV[5],
                'name', ARGV[6], 'command', ARGV[7],
                'cwd', ARGV[8], 'shell', ARGV[9],
                'status', 'running', 'exitCode', '',
                'totalByteCount', 0, 'headEnd', 0, 'tailStart', 0, 'retainedStartOffset', 0,
                'createdAtMs', nowStr, 'updatedAtMs', nowStr,
                'expiresAtMs', leaseExpireStr, 'hardDeadlineMs', hardDeadlineStr,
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
            publishChanges(ARGV[13], ARGV[3], ARGV[4])
            return {1, nowStr, hardDeadlineStr}
            """.trimIndent(),
        )

        private val LUA_FREEZE_PREPARING_TICKET = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local frozenTtl = math.floor(tonumber(ARGV[3]))
            if redis.call('EXISTS', KEYS[2]) == 1 then
                local existing = redis.call('GET', KEYS[2])
                if existing == ARGV[2] then return 1 else return 0 end
            end
            local rawProv = redis.call('HGET', KEYS[1], ARGV[1])
            if not rawProv then
                redis.call('SET', KEYS[2], ARGV[2], 'PX', frozenTtl)
                return 1
            end
            local p = cjson.decode(rawProv)
            if p.dispatchTicket ~= ARGV[2] then return 0 end
            if p.ticketState == 'frozen' then
                redis.call('SET', KEYS[2], ARGV[2], 'PX', frozenTtl)
                redis.call('HDEL', KEYS[1], ARGV[1])
                return 1
            end
            if p.ticketState == 'dispatching' then return 2 end
            if p.ticketState == 'terminated' then return 3 end
            -- Legacy compatibility for pre-convergence writers that could still leave `reserved` tickets;
            -- retire this branch only after all legacy writers have exited and existing `reserved` entries drained.
            if p.ticketState ~= 'reserved' then return -1 end
            redis.call('SET', KEYS[2], ARGV[2], 'PX', frozenTtl)
            redis.call('HDEL', KEYS[1], ARGV[1])
            local envId = isPresent(p.environmentId) and tostring(p.environmentId) or (redis.call('HGET', KEYS[3], 'environmentId') or '')
            local agentId = intStringOrEmpty(p.ownerAgentId)
            if agentId == '' then agentId = redis.call('HGET', KEYS[3], 'agentId') or '' end
            local removed = redis.call('DEL', KEYS[3], KEYS[4])
            removed = removed + redis.call('ZREM', KEYS[5], ARGV[1])
            if envId ~= '' then removed = removed + redis.call('ZREM', ARGV[6] .. envId .. ':terminals', ARGV[1]) end
            if agentId ~= '' then removed = removed + redis.call('ZREM', ARGV[7] .. agentId .. ':terminals', ARGV[1]) end
            redis.call('ZREM', KEYS[6], ARGV[1])
            redis.call('ZREM', KEYS[7], ARGV[1])
            if removed > 0 then
                redis.call('PUBLISH', ARGV[4], 'removed')
                publishChanges(ARGV[5], envId, agentId)
            end
            return 1
            """.trimIndent(),
        )

        private val LUA_ROLLBACK = RedisLuaScript(
            LUA_PUBLISH_CHANGES + "\n" + """
            if redis.call('HEXISTS', KEYS[10], ARGV[1]) == 1 then return 0 end
            if ARGV[6] ~= '' then
                local raw = redis.call('HGET', KEYS[8], ARGV[1])
                if not raw then return 0 end
                local p = cjson.decode(raw)
                if p.dispatchTicket ~= ARGV[6] or (p.ticketState ~= 'dispatching' and p.ticketState ~= 'reserved') then
                    return 0
                end
                redis.call('SET', KEYS[9], ARGV[6], 'PX', math.floor(tonumber(ARGV[7])))
            end
            redis.call('HDEL', KEYS[8], ARGV[1])
            local removed = redis.call('DEL', KEYS[1], KEYS[2])
            removed = removed + redis.call('ZREM', KEYS[3], ARGV[1])
            removed = removed + redis.call('ZREM', KEYS[4], ARGV[1])
            if KEYS[5] ~= '' then removed = removed + redis.call('ZREM', KEYS[5], ARGV[1]) end
            redis.call('ZREM', KEYS[6], ARGV[1])
            redis.call('ZREM', KEYS[7], ARGV[1])
            if removed > 0 then
                redis.call('PUBLISH', ARGV[5], 'removed')
                publishChanges(ARGV[2], ARGV[3], ARGV[4])
            end
            return 1
            """.trimIndent(),
        )

        private val LUA_REPORT = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_BUFFER_LAYOUT + "\n" + LUA_STORE_OUTPUT + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local status = redis.call('HGET', KEYS[1], 'status')
            if not status then return {410, 0, 0} end
            local envId = redis.call('HGET', KEYS[1], 'environmentId')
            if envId ~= ARGV[2] then return {403, 0, 0} end
            local total = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or 0
            if status == 'killed' then return {410, total, 0} end
            if status == 'exited' then
                if ARGV[5] ~= '' then return {200, total, 0} else return {410, total, 0} end
            end
            local raw = redis.call('HGET', KEYS[8], ARGV[1])
            if not raw or cjson.decode(raw).ticketState ~= 'dispatching' then return {410, total, 0} end
            local nowMs = resolveNowMs(ARGV[6])
            local nowStr = formatInt(nowMs)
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
            local function enqueueOutbox(finalStatus, finalExitCode)
                local payload = buildOutboxPayload(ARGV[1], KEYS[1], KEYS[8], finalStatus, finalExitCode)
                redis.call('HSETNX', KEYS[7], ARGV[1], payload)
                return 1
            end
            local hardDeadline = tonumber(redis.call('HGET', KEYS[1], 'hardDeadlineMs'))
            if hardDeadline and nowMs >= hardDeadline then
                local expireAt = nowMs + retentionMs
                enqueueOutbox('killed', nil)
                redis.call('HSET', KEYS[1], 'status', 'killed', 'exitCode', '',
                    'updatedAtMs', nowStr, 'expiresAtMs', formatInt(expireAt))
                redis.call('PEXPIRE', KEYS[1], retentionMs)
                if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], retentionMs) end
                touchZsets(expireAt, retentionMs)
                redis.call('ZREM', KEYS[5], ARGV[1])
                redis.call('ZREM', KEYS[6], ARGV[1])
                redis.call('PUBLISH', ARGV[11], 'killed')
                publishChanges(ARGV[12], envId, agentId)
                return {410, total, 2}
            end
            local offset = tonumber(ARGV[3])
            if offset > total then return {409, total, 0} end
            local appended = false
            local delta = ARGV[4]
            if #delta > 0 and (offset + #delta) > total then
                appended = storeOutput(KEYS[1], KEYS[2], offset, delta, tonumber(ARGV[9]), tonumber(ARGV[10]), nowStr)
                total = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or total
            end
            if ARGV[5] ~= '' then
                local exitCodeNum = tonumber(ARGV[5])
                local expireAt = nowMs + retentionMs
                enqueueOutbox('exited', exitCodeNum)
                redis.call('HSET', KEYS[1], 'status', 'exited', 'exitCode', ARGV[5],
                    'updatedAtMs', nowStr, 'expiresAtMs', formatInt(expireAt))
                redis.call('PEXPIRE', KEYS[1], retentionMs)
                if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], retentionMs) end
                touchZsets(expireAt, retentionMs)
                redis.call('ZREM', KEYS[5], ARGV[1])
                redis.call('ZREM', KEYS[6], ARGV[1])
                redis.call('PUBLISH', ARGV[11], 'exited')
                publishChanges(ARGV[12], envId, agentId)
                return {200, total, 2}
            else
                local leaseExpireAt = nowMs + activeLeaseMs
                redis.call('HSET', KEYS[1], 'updatedAtMs', nowStr, 'expiresAtMs', formatInt(leaseExpireAt))
                redis.call('PEXPIRE', KEYS[1], activeLeaseMs)
                if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('PEXPIRE', KEYS[2], activeLeaseMs) end
                touchZsets(leaseExpireAt, activeLeaseMs)
                redis.call('ZADD', KEYS[5], leaseExpireAt, ARGV[1])
                if appended then redis.call('PUBLISH', ARGV[11], 'o') end
                return {200, total, 0}
            end
            """.trimIndent(),
        )

        // Use one bounded transition for both explicit kills and the deadline sweep. Only winners
        // return routing identities; a stale index member cannot revive a missing terminal.
        private val LUA_KILL = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = resolveNowMs(ARGV[2])
            local nowStr = formatInt(nowMs)
            local retentionMs = math.floor(tonumber(ARGV[3]))
            local prefix = ARGV[4]
            local expireAt = nowMs + retentionMs
            local expireAtStr = formatInt(expireAt)
            local keyTtl = retentionMs + math.floor(tonumber(ARGV[5]))
            local refs = ARGV[1] ~= '' and {ARGV[1]} or
                redis.call('ZRANGEBYSCORE', KEYS[3], '-inf', nowMs, 'LIMIT', 0, math.floor(tonumber(ARGV[6])))
            local function retain(key, ref)
                redis.call('ZADD', key, expireAt, ref)
                if redis.call('PTTL', key) < keyTtl then redis.call('PEXPIRE', key, keyTtl) end
            end
            local killed = {}
            for _, ref in ipairs(refs) do
                local meta = prefix .. ':meta:' .. ref
                local row = redis.call('HMGET', meta, 'status', 'environmentId', 'agentId', 'hardDeadlineMs')
                local envId, agentId, deadline = row[2], row[3] or '', tonumber(row[4])
                local raw = redis.call('HGET', KEYS[5], ref)
                if row[1] ~= 'running' or not envId or not raw or cjson.decode(raw).ticketState ~= 'dispatching'
                    or (ARGV[1] == '' and not deadline) then
                    redis.call('ZREM', KEYS[3], ref)
                elseif ARGV[1] == '' and deadline > nowMs then
                    redis.call('ZADD', KEYS[3], deadline, ref)
                else
                    local payload = buildOutboxPayload(ref, meta, KEYS[5], 'killed', nil)
                    redis.call('HSETNX', KEYS[4], ref, payload)
                    redis.call('HSET', meta, 'status', 'killed', 'exitCode', '',
                        'updatedAtMs', nowStr, 'expiresAtMs', expireAtStr)
                    redis.call('PEXPIRE', meta, retentionMs)
                    local buf = prefix .. ':buf:' .. ref
                    if redis.call('EXISTS', buf) == 1 then redis.call('PEXPIRE', buf, retentionMs) end
                    retain(KEYS[1], ref)
                    retain(prefix .. ':env:' .. envId .. ':terminals', ref)
                    if agentId ~= '' then retain(prefix .. ':session:' .. agentId .. ':terminals', ref) end
                    redis.call('ZREM', KEYS[2], ref)
                    redis.call('ZREM', KEYS[3], ref)
                    redis.call('PUBLISH', prefix .. ':ch:' .. ref, 'killed')
                    publishChanges(prefix .. ':changes:', envId, agentId)
                    table.insert(killed, ref)
                    table.insert(killed, envId)
                end
            end
            return killed
            """.trimIndent(),
        )

        private val LUA_DISABLE_NOTIFY = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + """
            local changed = 0
            if redis.call('HGET', KEYS[1], 'status') == 'running' then
                redis.call('HSET', KEYS[1], 'notifyOnExit', '0')
                changed = 1
            end
            local rawProv = redis.call('HGET', KEYS[2], ARGV[1])
            if rawProv then
                local p = cjson.decode(rawProv)
                if p.ticketState ~= 'terminated' and p.notifyOnExit == true then
                    p.notifyOnExit = false
                    redis.call('HSET', KEYS[2], ARGV[1], cjson.encode(p))
                    changed = 1
                end
            end
            return changed
            """.trimIndent(),
        )

        private val LUA_SCAN_EXPIRED_LEASES = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + """
            local nowMs = resolveNowMs(ARGV[1])
            return redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', nowMs, 'LIMIT', 0, math.floor(tonumber(ARGV[2])))
            """.trimIndent(),
        )

        private val LUA_REAP_LEASE = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = resolveNowMs(ARGV[2])
            local score = redis.call('ZSCORE', KEYS[4], ARGV[1])
            if not score or tonumber(score) > nowMs then return {0, ''} end
            local status = redis.call('HGET', KEYS[1], 'status')
            if status == 'exited' or status == 'killed' then
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('ZREM', KEYS[5], ARGV[1])
                return {1, ''}
            end
            local rawProv = redis.call('HGET', KEYS[6], ARGV[1])
            if not rawProv then
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('ZREM', KEYS[5], ARGV[1])
                return {1, ''}
            end
            local p = cjson.decode(rawProv)
            if p.ticketState ~= 'dispatching' then
                -- Legacy compatibility for pre-convergence writers that could still leave `reserved` tickets;
                -- retire this branch only after all legacy writers have exited and existing `reserved` entries drained.
                if p.ticketState == 'reserved' then
                    redis.call('SET', KEYS[8], p.dispatchTicket, 'PX', math.floor(tonumber(ARGV[7])))
                    redis.call('HDEL', KEYS[6], ARGV[1])
                    redis.call('DEL', KEYS[1], KEYS[2])
                    redis.call('ZREM', KEYS[3], ARGV[1])
                    redis.call('ZREM', ARGV[5] .. p.environmentId .. ':terminals', ARGV[1])
                    local agentId = intStringOrEmpty(p.ownerAgentId)
                    if agentId ~= '' then redis.call('ZREM', ARGV[6] .. agentId .. ':terminals', ARGV[1]) end
                    redis.call('PUBLISH', ARGV[3], 'removed')
                    publishChanges(ARGV[4], p.environmentId, agentId)
                end
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('ZREM', KEYS[5], ARGV[1])
                return {1, ''}
            end
            local payload = buildOutboxPayload(ARGV[1], KEYS[1], KEYS[6], 'disconnected', nil)
            redis.call('HSETNX', KEYS[7], ARGV[1], payload)
            redis.call('ZREM', KEYS[4], ARGV[1])
            redis.call('ZREM', KEYS[5], ARGV[1])
            local envId = isPresent(p.environmentId) and tostring(p.environmentId) or (redis.call('HGET', KEYS[1], 'environmentId') or '')
            local agentId = intStringOrEmpty(p.ownerAgentId)
            if agentId == '' then agentId = redis.call('HGET', KEYS[1], 'agentId') or '' end
            local removed = redis.call('DEL', KEYS[1], KEYS[2])
            removed = removed + redis.call('ZREM', KEYS[3], ARGV[1])
            if envId ~= '' then removed = removed + redis.call('ZREM', ARGV[5] .. envId .. ':terminals', ARGV[1]) end
            if agentId ~= '' then removed = removed + redis.call('ZREM', ARGV[6] .. agentId .. ':terminals', ARGV[1]) end
            redis.call('PUBLISH', ARGV[3], 'disconnected')
            if removed > 0 then publishChanges(ARGV[4], envId, agentId) end
            return {2, envId}
            """.trimIndent(),
        )

        private val LUA_VERIFY_EXIT = """
            local function verified()
                local raw = redis.call('HGET', KEYS[2], ARGV[1])
                if not raw then return false end
                local ok, p = pcall(cjson.decode, raw)
                return ok and type(p) == 'table' and p.ticketState == 'terminated'
                    and p.dispatchTicket == ARGV[3] and p.version == tonumber(ARGV[4])
                    and p.exitPayload == ARGV[2]
            end
        """.trimIndent()

        private val LUA_PENDING_EXITS = RedisLuaScript(
            """
            local pending = {}
            for _, ref in ipairs(ARGV) do
                if redis.call('HEXISTS', KEYS[1], ref) == 1 then pending[#pending + 1] = ref end
            end
            return pending
            """.trimIndent(),
        )

        private val LUA_VERIFY_OUTBOX = RedisLuaScript(
            LUA_VERIFY_EXIT + "\n" + """
            if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
            if verified() then return 1 end
            return -1
            """.trimIndent(),
        )

        private val LUA_ACK_OUTBOX = RedisLuaScript(
            LUA_VERIFY_EXIT + "\n" + """
            local current = redis.call('HGET', KEYS[1], ARGV[1])
            if current ~= ARGV[2] then return 0 end
            redis.call('HDEL', KEYS[1], ARGV[1])
            if ARGV[3] ~= '' and verified() then
                redis.call('SET', KEYS[5], ARGV[3], 'PX', ARGV[5])
                redis.call('HDEL', KEYS[2], ARGV[1])
                redis.call('ZREM', KEYS[3], ARGV[1])
                redis.call('ZREM', KEYS[4], ARGV[1])
            end
            return 1
            """.trimIndent(),
        )

        private val LUA_TOUCH_RUNNING = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + """
            if redis.call('HGET', KEYS[1], 'status') ~= 'running' then return 0 end
            local nowMs = resolveNowMs(ARGV[1])
            redis.call('HSET', KEYS[1], 'updatedAtMs', formatInt(nowMs))
            return 1
            """.trimIndent(),
        )

        private val LUA_PRUNE_AND_LIST_INDEX = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + """
            local nowMs = resolveNowMs(ARGV[1])
            local slackMs = math.floor(tonumber(ARGV[2]))
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', nowMs - slackMs)
            local entries = redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES')
            local out = {formatInt(nowMs)}
            for i = 1, #entries do
                out[i + 1] = entries[i]
            end
            return out
            """.trimIndent(),
        )

        private val LUA_READ = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_BUFFER_LAYOUT + "\n" + """
            local status = redis.call('HGET', KEYS[1], 'status')
            if not status then return {-1, 0} end
            local offset, limit = tonumber(ARGV[1]), tonumber(ARGV[2])
            local total, headEnd, tailStart = layout(KEYS[1])
            if offset > total then return {-2, total} end
            local nowMs = resolveNowMs(ARGV[3])
            local function computeRemainingMs()
                local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAtMs'))
                if expiresAt then return math.floor(expiresAt - nowMs) end
                local pttl = redis.call('PTTL', KEYS[1])
                return pttl > 0 and pttl or 0
            end
            local function result(head, tail, omitted, start, nextOffset)
                return {0, total, head, tail, omitted, start, nextOffset, redis.call('HGETALL', KEYS[1]), computeRemainingMs()}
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
