@file:OptIn(
    kotlin.time.ExperimentalTime::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlin.uuid.ExperimentalUuidApi::class,
)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.parseDynamicEventIdOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeLocks
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthScope
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EmitDynamicEventResult
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.TerminalPreparingPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.confirmTerminalStartedInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.emitDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.lockDynamicEventsAscending
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.retireEventsInStrictOrder
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.scanExpiredTerminalPreparingTickets
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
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
import io.lettuce.core.Limit
import io.lettuce.core.Range
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.uuid.Uuid

private val terminalStoreLogger = KotlinLogging.logger {}
private val TerminalKeepalive: Duration = 20.seconds
private const val ExpiryWakeupSlackMs = 250L
private const val MinExpiryWakeupMs = 25L
private const val IndexZsetExpiryPaddingMillis: Long = 60_000L
private const val FrozenTicketRetentionMillis: Long = 24L * 60L * 60L * 1000L
private const val ReapBatchSize: Long = 64L

private val TerminalOutboxJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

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
    val ref: EnvironmentTerminalRef,
    val dispatchTicket: String,
    val version: Long,
    val environmentId: String = "",
    val ownerAgentId: Int? = null,
    val rootAgentId: Int? = null,
    val notifyOnExit: Boolean = false,
    val name: String = "",
    val command: String = "",
    val status: StableTerminalExitedEvent.Status,
    val exitCode: Int? = null,
)

/**
 * Redis-backed store for environment terminal lifecycles, bounded 256 KiB UTF-8-safe head/tail
 * output buffers, 60s rolling leases, 1m post-exit/kill retention, O(n) ZSET indexes, and
 * Pub/Sub change/output wakeups.
 */
internal class EnvironmentTerminalStore(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    namespace: String,
    private val environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList()),
    private val activeLease: Duration = EnvironmentTerminalActiveLease,
    private val postTerminalRetention: Duration = EnvironmentTerminalRetention,
    private val maxRetainedBytes: Int = EnvironmentTerminalMaxRetainedBytes,
    private val clock: Clock = Clock.System,
    headTailRetentionPercent: Int = StdoutBufferHeadTailRetentionPercent,
    private val emptyListRecheck: Duration = TerminalKeepalive,
) : AutoCloseable {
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
    internal var triggerTerminalEventDrain: () -> Unit = {}

    @Volatile
    internal var onTerminalTerminated: suspend (EnvironmentTerminalRef) -> Unit = {}

    private suspend fun conn(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw BusinessRejected(BusinessErrorCode.UNAVAILABLE)
        return redis.connectBytes()
    }

    // A store only borrows its connections and bus. Their lifetime belongs to the Redis owner.
    override fun close() {
        closed.set(true)
    }

    private fun EnvironmentDescriptor.terminalName() = displayName.ifBlank { hostname }.ifBlank { environmentId.value }

    fun environmentName(id: String): String = environments.value.firstOrNull { it.environmentId.value == id }
        ?.terminalName() ?: id

    private fun List<EnvironmentDescriptor>.namesById() = associate { it.environmentId.value to it.terminalName() }

    /**
     * Reserves a terminal preparing ticket (`ticket_state = "reserved"`) and immutable exit
     * provenance in Redis WITHOUT adding it to the active lease ZSET or emitting any exit fact.
     *
     * Rejects late reservations if the ticket was already frozen or claimed/terminated.
     */
    suspend fun reserveTerminalTicket(
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        rootAgentId: AgentId? = null,
        notifyOnExit: Boolean = true,
        name: String = "",
        command: String,
        cwd: String,
        shell: String? = null,
        ttlSeconds: Long? = null,
        prepareDeadlineEpochMs: Long? = null,
    ): EnvironmentTerminalSummary {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        val hardDeadline = ttlSeconds?.let { now + it.seconds }
        val resolvedName = name.takeIf(String::isValidIntentName)
            ?: command.takeIf(String::isValidIntentName) ?: "Terminal command"
        val sessionKey = agentId?.let(::sessionZsetKey) ?: byteArrayOf()

        val rc = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_RESERVE_TICKET,
            ScriptOutputType.INTEGER,
            arrayOf(
                metaKey(ref),
                allZsetKey(),
                envZsetKey(environmentId),
                sessionKey,
                provenanceKey(),
                frozenTicketKey(ref),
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
                nowMs.toString().encodeToByteArray(),
                activeLeaseMs.toString().encodeToByteArray(),
                (hardDeadline?.toEpochMilliseconds()?.toString() ?: "").encodeToByteArray(),
                (if (notifyOnExit) "1" else "0").encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                prepareDeadlineEpochMs?.toString().orEmpty().encodeToByteArray(),
            ),
        ) ?: -1L
        when (rc) {
            1L -> Unit
            -1L -> throw IllegalStateException("Terminal preparing ticket for ${ref.value} is frozen and cannot be reserved.")
            -2L -> throw IllegalStateException("Terminal ticket for ${ref.value} is already dispatching or terminated.")
            -3L -> throw IllegalStateException("Terminal ticket mismatch while reserving ${ref.value}.")
            -4L -> throw IllegalStateException("Terminal preparing ticket for ${ref.value} expired.")
            else -> throw IllegalStateException("Unexpected Redis ticket reservation outcome ($rc) for ${ref.value}.")
        }

        return EnvironmentTerminalSummary(
            ref = ref,
            environmentId = environmentId.value,
            environmentName = environmentName(environmentId.value),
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
     * Atomically transitions a prepared terminal ticket from `reserved -> dispatching` and arms
     * its rolling active lease (and optional `--ttl` hard deadline). Returns `false` if the ticket
     * is frozen, missing, already claimed/terminated, or carries a different [dispatchTicket].
     */
    suspend fun claimDispatchTicket(
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
        prepareDeadlineEpochMs: Long? = null,
    ): Boolean {
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        return conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_CLAIM_DISPATCH_TICKET,
            ScriptOutputType.INTEGER,
            arrayOf(
                provenanceKey(),
                frozenTicketKey(ref),
                metaKey(ref),
                leasesKey(),
                hardDeadlinesKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                dispatchTicket.encodeToByteArray(),
                prepareDeadlineEpochMs?.toString().orEmpty().encodeToByteArray(),
                activeLeaseMs.toString().encodeToByteArray(),
            ),
        ) == 1L
    }

    /**
     * Atomically freezes an un-dispatched preparing ticket (`absent | reserved -> frozen`) so
     * concurrent or late callers cannot reserve or dispatch it before PG deletes the preparing row.
     * Returns `false` if [claimDispatchTicket] already transitioned the ticket to `dispatching`
     * or if a different ticket owns [ref].
     */
    suspend fun freezePreparingTicket(
        ref: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): Boolean = conn().evalLuaScript<ByteArray, ByteArray, Long>(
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
    ) == 1L

    /**
     * Convenience wrapper for non-PG unit/buffer tests: reserves a random ticket and immediately
     * claims it into `dispatching` with a 60s rolling lease. Production paths use the two-step PG
     * preparing ledger + [reserveTerminalTicket] + [claimDispatchTicket].
     */
    suspend fun createPendingRunning(
        ref: EnvironmentTerminalRef = EnvironmentTerminalRef.random(),
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        name: String = "",
        command: String,
        cwd: String,
        shell: String? = null,
        ttlSeconds: Long? = null,
        notifyOnExit: Boolean = true,
    ): EnvironmentTerminalSummary {
        val ticket = Uuid.generateV7().toString()
        val summary = reserveTerminalTicket(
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
        )
        check(claimDispatchTicket(ref, ticket)) { "Failed to claim freshly reserved terminal ticket ${ref.value}." }
        return summary
    }

    /**
     * Rolls back a pre-registered pending terminal when `SpawnTerminal` fails cleanly before
     * starting (e.g. offline, bad cwd, tool error). Emits no exit outbox event, freezes the
     * ticket if supplied, clears provenance/lease, and revokes any issued terminal CLI credential.
     */
    suspend fun rollbackSpawn(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        agentId: AgentId? = null,
        dispatchTicket: String? = null,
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
        onTerminalTerminated(ref)
    }

    /**
     * Processes one ordered HTTP terminal report from an Environment Agent (`POST /agent/v1/terminals/{ref}/report`).
     *
     * Verifies environment ownership, checks `killed` / `exited` tombstones and `--ttl` hard deadlines,
     * enforces monotonic `offset`, applies idempotent overlap-safe 256 KiB UTF-8-safe head/tail buffering,
     * refreshes the 60s rolling lease (or seals `exited` with 1m retention), and atomically writes ALL
     * terminal exits (including `notifyOnExit = false` and ownerless terminals) to `terminal-event-outbox`.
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
     * so subsequent HTTP reports immediately receive `410 Gone` and kill the remote process tree,
     * while unconditionally recording the `Killed` fact in `terminal-event-outbox`.
     */
    suspend fun markKilled(ref: EnvironmentTerminalRef): Boolean =
        killBatch(ref, clock.now()).isNotEmpty()

    /** Only the replica winning the Redis transition dispatches KillTerminal. */
    suspend fun reapHardDeadlines(now: Instant): List<Pair<EnvironmentTerminalRef, EnvironmentId>> =
        killBatch(null, now)

    private suspend fun killBatch(
        ref: EnvironmentTerminalRef?,
        now: Instant,
    ): List<Pair<EnvironmentTerminalRef, EnvironmentId>> {
        val killed = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_KILL,
            ScriptOutputType.MULTI,
            arrayOf(allZsetKey(), leasesKey(), hardDeadlinesKey(), pendingEventsKey(), provenanceKey()),
            arrayOf(
                ref?.value.orEmpty().encodeToByteArray(),
                now.toEpochMilliseconds().toString().encodeToByteArray(),
                postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L).toString().encodeToByteArray(),
                keyPrefix.encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                ReapBatchSize.toString().encodeToByteArray(),
            ),
        ).orEmpty()
        if (killed.isNotEmpty()) triggerTerminalEventDrain()
        return killed.chunked(2).map { (id, env) ->
            val terminal = EnvironmentTerminalRef(id.decodeToString())
            try {
                onTerminalTerminated(terminal)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The Redis tombstone already denies terminal liveness. Still dispatch the physical kill.
                terminalStoreLogger.warn(failure) { "Failed to revoke credentials for killed terminal ${terminal.value}." }
            }
            terminal to EnvironmentId(env.decodeToString())
        }
    }

    /**
     * Disables future Owner steer notifications for a running terminal (while keeping `Exited`
     * fact emission intact for any waiting `event_awaits`).
     */
    suspend fun disableExitNotification(ref: EnvironmentTerminalRef) {
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_DISABLE_NOTIFY,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), provenanceKey()),
            arrayOf(ref.value.encodeToByteArray()),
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
     * Sole terminal-to-PG exit bridge (§四.4): drains Redis `terminal-event-outbox` into
     * PostgreSQL `dynamic_events` via [emitDynamicEventInTx] in strict §四.1 lock order
     * (Owner Tree Shared -> Owner Agent KeyShare -> `dynamic_events`), then atomically ACKs the
     * outbox entry, `HDEL`s provenance, and removes any residual lease entries.
     *
     * Emits for ALL terminal final states (`Exited`, `Killed`, `Disconnected`), setting
     * `ownerAgentId = null` when `notifyOnExit = false` or when no live owner exists. Never
     * resurrects retired or GC'd rows (`allowInsertOnEmit = false`).
     */
    suspend fun drainTerminalExitOutbox(
        database: PostgresDatabase,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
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
                    val eventId = DynamicEventId.Exited(event.ref).encode()
                    val safeName = event.name.takeIf(String::isValidIntentName)
                        ?: event.command.takeIf(String::isValidIntentName)
                        ?: "Terminal command"
                    val emitResult = database.suspendTransactionRetryingDrift(dispatcher) {
                        val candidateOwner = event.ownerAgentId?.let(::AgentId)
                        val preRootId = candidateOwner?.let { lookupRootAgentId(it) }
                        if (preRootId != null) {
                            acquireSessionTreeLocks(mapOf(preRootId to TreeLockMode.Shared))
                        }
                        val lockedOwner = if (candidateOwner != null && preRootId != null) {
                            lockAgentsAscending(mapOf(candidateOwner to RowLockMode.KeyShare))[candidateOwner]?.also {
                                if (it.rootAgentId != preRootId) {
                                    throw LockOrderDriftException(
                                        "Terminal ${event.ref.value} owner $candidateOwner root drifted from $preRootId to ${it.rootAgentId}.",
                                    )
                                }
                            }
                        } else {
                            null
                        }
                        val effectiveOwner = lockedOwner?.agentId?.takeIf { event.notifyOnExit }
                        val authRootId = lockedOwner?.rootAgentId ?: event.rootAgentId?.let(::AgentId)
                        val pgNow = pgClockTimestamp()
                        emitDynamicEventInTx(
                            schema = database.config.schema,
                            eventId = eventId,
                            payload = DynamicEventRecordPayload(
                                ownerAgentId = effectiveOwner,
                                authScope = DynamicEventAuthScope(
                                    rootAgentId = authRootId,
                                    agentId = candidateOwner,
                                    parentAgentId = lockedOwner?.parentAgentId,
                                    environmentId = event.environmentId.takeIf(String::isNotBlank),
                                ),
                                body = DynamicEventBody.TerminalExited(
                                    terminalId = event.ref,
                                    name = safeName,
                                    command = event.command,
                                    status = event.status,
                                    exitCode = event.exitCode,
                                ),
                            ),
                            now = pgNow,
                            allowInsertOnEmit = false,
                            expectedDispatchTicket = event.dispatchTicket,
                            epochlessOwnerSteer = true,
                        )
                    }
                    val clearProvenance = when (emitResult) {
                        is EmitDynamicEventResult.Transitioned,
                        is EmitDynamicEventResult.AlreadyOccurred,
                        EmitDynamicEventResult.RetiredOrMissing,
                        -> true
                        is EmitDynamicEventResult.TicketMismatch -> {
                            terminalStoreLogger.error { "PG dispatch ticket mismatch for $rawRef; isolating exit." }
                            false
                        }
                    }
                    ackTerminalOutbox(refBytes, payloadBytes, event.takeIf { clearProvenance })
                    if (clearProvenance) drained++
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

    /**
     * Reaps terminals whose rolling active lease in [leasesKey] has expired, atomically freezing
     * a `Disconnected` exit fact into `terminal-event-outbox` before cleaning up Redis metadata,
     * and then drains the outbox into PostgreSQL via [drainTerminalExitOutbox].
     */
    suspend fun reapExpiredTerminals(
        database: PostgresDatabase,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        dispatchKill: suspend (EnvironmentId, EnvironmentTerminalRef) -> Unit,
    ): Int {
        val nowMs = clock.now().toEpochMilliseconds()
        val async = conn().async()
        var totalReaped = 0
        while (true) {
            val due = async.zrangebyscore(
                leasesKey(),
                Range.create(Double.NEGATIVE_INFINITY, nowMs.toDouble()),
                Limit.create(0L, ReapBatchSize),
            ).awaitRedisCancellable().orEmpty()
            if (due.isEmpty()) break
            var reapedThisPass = 0
            for (raw in due) {
                val rawStr = raw.decodeToString()
                val ref = runCatching { EnvironmentTerminalRef(rawStr) }.getOrNull()
                if (ref == null) {
                    runCatching { async.zrem(leasesKey(), raw).awaitRedisCancellable() }
                    continue
                }
                val environment = conn().evalLuaScript<ByteArray, ByteArray, ByteArray>(
                    LUA_REAP_LEASE,
                    ScriptOutputType.VALUE,
                    arrayOf(
                        metaKey(ref),
                        bufKey(ref),
                        allZsetKey(),
                        leasesKey(),
                        hardDeadlinesKey(),
                        provenanceKey(),
                        pendingEventsKey(),
                    ),
                    arrayOf(
                        ref.value.encodeToByteArray(),
                        nowMs.toString().encodeToByteArray(),
                        channel(ref).encodeToByteArray(),
                        changesPrefix().encodeToByteArray(),
                        envZsetPrefix().encodeToByteArray(),
                        sessionZsetPrefix().encodeToByteArray(),
                    ),
                )
                if (environment != null) {
                    dispatchKill(EnvironmentId(environment.decodeToString()), ref)
                    onTerminalTerminated(ref)
                    reapedThisPass++
                    totalReaped++
                }
            }
            if (reapedThisPass == 0 || due.size < ReapBatchSize.toInt()) break
        }
        drainTerminalExitOutbox(database, dispatcher)
        return totalReaped
    }

    /**
     * Scans expired terminal preparing rows in PostgreSQL (`idx_terminal_preparing`), atomically
     * CAS-freezes each ticket in Redis via [freezePreparingTicket] FIRST, and only upon confirmed
     * freeze retires the PG row via [retireEventsInStrictOrder] with `allowDeleteTerminalPreparing = true`.
     * Tickets that already won [claimDispatchTicket] (`dispatching`) are skipped untouched.
     */
    suspend fun scanExpiredPreparingTickets(
        database: PostgresDatabase,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): Int {
        val cutoff = database.suspendTransaction(dispatcher) { pgClockTimestamp() }
        var afterDeadline: Instant? = null
        var afterEventId: String? = null
        var retired = 0
        do {
            val expired = database.suspendTransaction(dispatcher) {
                scanExpiredTerminalPreparingTickets(cutoff, ReapBatchSize.toInt(), afterDeadline, afterEventId)
            }
            if (expired.isEmpty()) break
            afterDeadline = expired.last().deadline
            afterEventId = expired.last().eventId
            for (ticket in expired) {
                val parsed = parseDynamicEventIdOrNull(ticket.eventId) as? DynamicEventId.Exited ?: continue
                try {
                    if (!freezePreparingTicket(parsed.ref, ticket.payload.dispatchTicket)) continue
                    val didRetire = database.suspendTransactionRetryingDrift(dispatcher) {
                        retireEventsInStrictOrder(
                            schema = database.config.schema,
                            retiringEventIds = setOf(ticket.eventId),
                            reason = "TERMINAL_PREPARING_EXPIRED",
                            now = pgClockTimestamp(),
                            allowDeleteTerminalPreparing = true,
                        )
                    }
                    if (didRetire) retired++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    terminalStoreLogger.warn(failure) {
                        "Failed to freeze or retire expired preparing ticket ${ticket.eventId}; will retry."
                    }
                }
            }
        } while (expired.size == ReapBatchSize.toInt())
        return retired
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
            ),
            arrayOf(
                ref,
                rawPayload,
                verified?.dispatchTicket.orEmpty().encodeToByteArray(),
                verified?.version?.toString().orEmpty().encodeToByteArray(),
            ),
        )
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
        val names = environments.value.namesById()
        val out = ArrayList<EnvironmentTerminalSummary>(pending.size)
        for ((score, metadata) in pending) {
            val summary = parseMeta(metadata.awaitRedisCancellable().orEmpty().decodeFields(), names)?.summary ?: continue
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
        bus.withSubscription(changesChannel(environmentId, agentId)) { events ->
            while (true) {
                val (summaries, earliestScoreMs) = listWithEarliestExpiry(environmentId, agentId)
                emit(summaries)
                // An empty index has no expiry to wake us if the first creation signal is lost.
                val waitMs = earliestScoreMs?.let(::waitUntilExpiry) ?: emptyListRecheck.inWholeMilliseconds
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
        bus.withSubscription(channel(ref)) { wakeups ->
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

    private fun parseMeta(m: Map<String, String>, names: Map<String, String>? = null): StoredTerminalRecord? {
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
                environmentName = if (names == null) environmentName(envId) else names[envId] ?: envId,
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

        private val LUA_JSON_HELPERS = """
            local function isPresent(v)
                return v ~= nil and v ~= cjson.null and v ~= ''
            end
            local function intStringOrEmpty(v)
                if not isPresent(v) then return '' end
                local n = tonumber(v)
                if n then return tostring(math.floor(n)) end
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

        private val LUA_RESERVE_TICKET = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local t = redis.call('TIME')
            local nowMs = t[1] * 1000 + math.floor(t[2] / 1000)
            if ARGV[16] ~= '' and nowMs >= tonumber(ARGV[16]) then return -4 end
            if redis.call('EXISTS', KEYS[6]) == 1 then return -1 end
            local existingProv = redis.call('HGET', KEYS[5], ARGV[1])
            if existingProv then
                local p = cjson.decode(existingProv)
                if p.ticketState == 'frozen' then return -1 end
                if p.dispatchTicket ~= ARGV[2] then return -3 end
                if p.ticketState ~= 'reserved' then return -2 end
                if p.prepareDeadlineEpochMs ~= ARGV[16] then return -3 end
                if redis.call('PTTL', KEYS[1]) <= 0 then return -4 end
                return 1
            end
            local activeLeaseMs = math.floor(tonumber(ARGV[11]))
            local leaseExpireAt = nowMs + activeLeaseMs
            local hardDeadline = tonumber(ARGV[12])
            local paddingMs = math.floor(tonumber(ARGV[15]))
            local keyTtl = activeLeaseMs + paddingMs
            local ownerNum = ARGV[4] ~= '' and tonumber(ARGV[4]) or cjson.null
            local rootNum = ARGV[5] ~= '' and tonumber(ARGV[5]) or cjson.null
            local prov = cjson.encode({
                ticketState = 'reserved',
                prepareDeadlineEpochMs = ARGV[16],
                dispatchTicket = ARGV[2],
                version = 1,
                environmentId = ARGV[3],
                ownerAgentId = ownerNum,
                rootAgentId = rootNum,
                notifyOnExit = (ARGV[13] == '1'),
                name = ARGV[6],
                command = ARGV[7],
                cwd = ARGV[8],
                shell = ARGV[9],
                hardDeadlineMs = hardDeadline or cjson.null,
            })
            redis.call('HSET', KEYS[5], ARGV[1], prov)
            redis.call('HSET', KEYS[1],
                'ref', ARGV[1], 'dispatchTicket', ARGV[2],
                'environmentId', ARGV[3],
                'agentId', ARGV[4], 'rootAgentId', ARGV[5],
                'name', ARGV[6], 'command', ARGV[7],
                'cwd', ARGV[8], 'shell', ARGV[9],
                'status', 'running', 'exitCode', '',
                'totalByteCount', 0, 'headEnd', 0, 'tailStart', 0, 'retainedStartOffset', 0,
                'createdAtMs', ARGV[10], 'updatedAtMs', ARGV[10],
                'expiresAtMs', tostring(leaseExpireAt), 'hardDeadlineMs', ARGV[12],
                'notifyOnExit', ARGV[13])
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
            publishChanges(ARGV[14], ARGV[3], ARGV[4])
            return 1
            """.trimIndent(),
        )

        private val LUA_CLAIM_DISPATCH_TICKET = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + """
            local t = redis.call('TIME')
            local nowMs = t[1] * 1000 + math.floor(t[2] / 1000)
            if ARGV[3] ~= '' and nowMs >= tonumber(ARGV[3]) then return 0 end
            if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
            if redis.call('PTTL', KEYS[3]) <= 0 then return 0 end
            local m = redis.call('HMGET', KEYS[3], 'ref', 'dispatchTicket', 'status', 'expiresAtMs', 'environmentId', 'hardDeadlineMs')
            if m[1] ~= ARGV[1] or m[2] ~= ARGV[2] or m[3] ~= 'running' then return 0 end
            if (tonumber(m[4]) or 0) <= nowMs then return 0 end
            if m[6] ~= '' and (tonumber(m[6]) or 0) <= nowMs then return 0 end
            local rawProv = redis.call('HGET', KEYS[1], ARGV[1])
            if not rawProv then return 0 end
            local p = cjson.decode(rawProv)
            if p.ticketState ~= 'reserved' or p.dispatchTicket ~= ARGV[2] then return 0 end
            if p.prepareDeadlineEpochMs ~= ARGV[3] or p.environmentId ~= m[5] or p.version ~= 1 then return 0 end
            p.ticketState = 'dispatching'
            p.version = (tonumber(p.version) or 1) + 1
            redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(p))
            local activeLeaseMs = math.floor(tonumber(ARGV[4]))
            local leaseExpireAt = nowMs + activeLeaseMs
            redis.call('ZADD', KEYS[4], leaseExpireAt, ARGV[1])
            if isPresent(p.hardDeadlineMs) then
                local hd = tonumber(p.hardDeadlineMs)
                if hd then redis.call('ZADD', KEYS[5], hd, ARGV[1]) end
            end
            redis.call('HSET', KEYS[3], 'updatedAtMs', tostring(nowMs), 'expiresAtMs', tostring(leaseExpireAt))
            redis.call('PEXPIRE', KEYS[3], activeLeaseMs)
            return 1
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
            if p.ticketState ~= 'reserved' then return 0 end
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
            LUA_JSON_HELPERS + "\n" + LUA_BUFFER_LAYOUT + "\n" + LUA_STORE_OUTPUT + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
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
                    'updatedAtMs', ARGV[6], 'expiresAtMs', tostring(expireAt))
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
                appended = storeOutput(KEYS[1], KEYS[2], offset, delta, tonumber(ARGV[9]), tonumber(ARGV[10]), ARGV[6])
                total = tonumber(redis.call('HGET', KEYS[1], 'totalByteCount')) or total
            end
            if ARGV[5] ~= '' then
                local exitCodeNum = tonumber(ARGV[5])
                local expireAt = nowMs + retentionMs
                enqueueOutbox('exited', exitCodeNum)
                redis.call('HSET', KEYS[1], 'status', 'exited', 'exitCode', ARGV[5],
                    'updatedAtMs', ARGV[6], 'expiresAtMs', tostring(expireAt))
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
                redis.call('HSET', KEYS[1], 'updatedAtMs', ARGV[6], 'expiresAtMs', tostring(leaseExpireAt))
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
            LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = tonumber(ARGV[2])
            local retentionMs = tonumber(ARGV[3])
            local prefix = ARGV[4]
            local expireAt = nowMs + retentionMs
            local keyTtl = retentionMs + tonumber(ARGV[5])
            local refs = ARGV[1] ~= '' and {ARGV[1]} or
                redis.call('ZRANGEBYSCORE', KEYS[3], '-inf', nowMs, 'LIMIT', 0, ARGV[6])
            local function retain(key, ref)
                redis.call('ZADD', key, expireAt, ref)
                if redis.call('PTTL', key) < keyTtl then redis.call('PEXPIRE', key, keyTtl) end
            end
            local killed = {}
            for _, ref in ipairs(refs) do
                local meta = prefix .. ':meta:' .. ref
                local row = redis.call('HMGET', meta, 'status', 'environmentId', 'agentId', 'hardDeadlineMs')
                local envId, agentId, deadline = row[2], row[3] or '', tonumber(row[4])
                if row[1] ~= 'running' or not envId or (ARGV[1] == '' and not deadline) then
                    redis.call('ZREM', KEYS[3], ref)
                elseif ARGV[1] == '' and deadline > nowMs then
                    redis.call('ZADD', KEYS[3], deadline, ref)
                else
                    local payload = buildOutboxPayload(ref, meta, KEYS[5], 'killed', nil)
                    redis.call('HSETNX', KEYS[4], ref, payload)
                    redis.call('HSET', meta, 'status', 'killed', 'exitCode', '',
                        'updatedAtMs', ARGV[2], 'expiresAtMs', tostring(expireAt))
                    redis.call('PEXPIRE', meta, retentionMs)
                    redis.call('PEXPIRE', prefix .. ':buf:' .. ref, retentionMs)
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

        private val LUA_REAP_LEASE = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local score = redis.call('ZSCORE', KEYS[4], ARGV[1])
            local nowMs = tonumber(ARGV[2])
            if not score or tonumber(score) > nowMs then return nil end
            local status = redis.call('HGET', KEYS[1], 'status')
            if status == 'exited' or status == 'killed' then
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('ZREM', KEYS[5], ARGV[1])
                return nil
            end
            local rawProv = redis.call('HGET', KEYS[6], ARGV[1])
            if not rawProv then
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('ZREM', KEYS[5], ARGV[1])
                return nil
            end
            local p = cjson.decode(rawProv)
            if p.ticketState ~= 'dispatching' then
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('ZREM', KEYS[5], ARGV[1])
                return nil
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
            return envId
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
                redis.call('HDEL', KEYS[2], ARGV[1])
                redis.call('ZREM', KEYS[3], ARGV[1])
                redis.call('ZREM', KEYS[4], ARGV[1])
            end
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

internal suspend fun confirmTerminalStartedInPg(
    database: PostgresDatabase,
    ref: EnvironmentTerminalRef,
    dispatchTicket: String,
): Boolean = database.suspendTransactionRetryingDrift { confirmTerminalStartedInTx(ref, dispatchTicket) }

internal fun terminalExitBody(ref: EnvironmentTerminalRef, payload: String): DynamicEventBody.TerminalExited {
    val body = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), payload).body
    check(body is DynamicEventBody.TerminalExited && body.terminalId == ref) { "Unexpected exit payload for ${ref.value}" }
    return body
}

/**
 * Immediately retires an un-dispatched terminal preparing ticket in PostgreSQL after Redis has
 * already frozen or rolled back [dispatchTicket]. Expires `deadline` to `pgClockTimestamp()` in
 * Level 6 first, then runs [retireEventsInStrictOrder] with `allowDeleteTerminalPreparing = true`.
 */
internal suspend fun retireTerminalPreparingInPg(
    database: PostgresDatabase,
    ref: EnvironmentTerminalRef,
    dispatchTicket: String,
    reason: String = "TERMINAL_SPAWN_FAILED",
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): Boolean {
    val eventId = DynamicEventId.Exited(ref).encode()
    val markedExpired = database.suspendTransactionRetryingDrift(dispatcher) {
        val row = lockDynamicEventsAscending(listOf(eventId))[eventId] ?: return@suspendTransactionRetryingDrift false
        val rawPayload = row.payloadJson
        if (!row.isTerminalPreparing || rawPayload == null) return@suspendTransactionRetryingDrift false
        val preparing = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), rawPayload)
        if (preparing.dispatchTicket != dispatchTicket) return@suspendTransactionRetryingDrift false
        val pgNow = pgClockTimestamp()
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            UPDATE dynamic_events
            SET deadline = LEAST(deadline, ?)
            WHERE event_id = ? AND occurred_at IS NULL AND deadline IS NOT NULL
            """.trimIndent(),
        ).use { stmt ->
            stmt.setObject(1, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setString(2, eventId)
            stmt.executeUpdate() == 1
        }
    }
    if (!markedExpired) return false
    return database.suspendTransactionRetryingDrift(dispatcher) {
        retireEventsInStrictOrder(
            schema = database.config.schema,
            retiringEventIds = setOf(eventId),
            reason = reason,
            now = pgClockTimestamp(),
            allowDeleteTerminalPreparing = true,
        )
    }
}
