@file:OptIn(
    kotlin.time.ExperimentalTime::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlin.uuid.ExperimentalUuidApi::class,
)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.terminal.TerminalRejected
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.agentstorage.postgres.visibleAgents
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.MaxTerminalOutputSnapshotBytes
import io.github.stream29.kodex.env.protocol.TerminalOutputFollowChunkBytes
import io.github.stream29.kodex.env.protocol.TerminalOutputPullTimeoutMillis
import io.github.stream29.kodex.env.protocol.TerminalOutputPullWaitMillis
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalActiveLease
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRetention
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.*
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.KeyValue
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.select

private val terminalStoreLogger = KotlinLogging.logger {}
private val TerminalKeepalive: Duration = 20.seconds
private val TerminalOutputPullBudget: Duration = TerminalOutputPullTimeoutMillis.milliseconds
private val TerminalOutputPullTransportRetryMinRemaining: Duration = 50.milliseconds
private const val MaxTerminalOutputPullAttempts: Int = 2
private const val ExpiryWakeupSlackMs = 250L

private fun remainingPullDuration(deadline: TimeMark): Duration? {
    if (deadline.hasPassedNow()) return null
    val remaining = -deadline.elapsedNow()
    return remaining.takeIf { it.isPositive() }
}
private const val MinExpiryWakeupMs = 25L
private const val IndexZsetExpiryPaddingMillis: Long = 60_000L
private const val FrozenTicketRetentionMillis: Long = 24L * 60L * 60L * 1000L
private const val ReapBatchSize: Long = 64L
private const val ReapDispatchConcurrency: Int = 16
private const val ProvenanceScanCount: Int = 16
private const val ProvenanceReapLagThresholdMs: Long = 5_000L
private val ProvenanceScanStepInterval: Duration = 1.seconds
private val ProvenanceScanRoundInterval: Duration = 60.seconds
private val ProvenanceReportInterval: Duration = 5.minutes
private const val KillConflictMarkerText: String = "__KODEX_KILL_CONFLICT__"
private val KillConflictMarkerBytes: ByteArray = KillConflictMarkerText.encodeToByteArray()

private val TerminalOutboxJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

private const val TicketField = "dispatchTicket"
private const val TotalByteCountField = "totalByteCount"

private val BaseRegistrationFields = listOf(
    "ref",
    "environmentId",
    "agentId",
    "rootAgentId",
    "status",
    "exitCode",
    "expiresAtMs",
)

private val DisplayRecordFields = listOf(
    "name",
    "command",
    "cwd",
    "shell",
    TotalByteCountField,
    "createdAtMs",
    "updatedAtMs",
    "hardDeadlineMs",
)

internal enum class TerminalMetaProjection(val fields: List<String>) {
    Liveness(
        listOf(
            "status",
            "environmentId",
            "agentId",
        ),
    ),
    Record(
        BaseRegistrationFields + DisplayRecordFields,
    ),
    PullAuth(
        BaseRegistrationFields + TicketField,
    ),
    PullFollow(
        BaseRegistrationFields + TicketField + TotalByteCountField,
    ),
    PullSnapshot(
        BaseRegistrationFields + DisplayRecordFields + TicketField,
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

// A missing or malformed owner is not evidence of an independent CLI terminal.
private fun ScriptRunRef.matchesOwner(agent: AgentId?): Boolean {
    if (value.startsWith("cli:")) return agent == null
    if (agent == null) return false
    val address = parseAgentAddressOrNull()
    return address == null || address.agentId == agent.value
}

internal data class ParsedTerminalRegistration(
    val ref: ScriptRunRef,
    val environmentId: String,
    val agentId: AgentId?,
    val lifecycle: TerminalLifecycle,
    val storageExpireAt: Instant,
)

private fun Map<String, String>.parseTotalByteCount(): ULong =
    get(TotalByteCountField)?.toULongOrNull() ?: 0uL

internal fun parseTerminalRegistration(m: Map<String, String>): ParsedTerminalRegistration? {
    val ref = runCatching { ScriptRunRef(m["ref"] ?: return null) }.getOrNull() ?: return null
    val envId = m["environmentId"] ?: return null
    val owner = m["agentId"] ?: return null
    val agentId = owner.takeIf { it.isNotEmpty() }?.let {
        AgentId(it.toIntOrNull()?.takeIf { id -> id >= 0 && id.toString() == owner } ?: return null)
    }
    if (!ref.matchesOwner(agentId) || (agentId == null && !m["rootAgentId"].isNullOrEmpty())) return null
    val lifecycle = when (m["status"]) {
        "running" -> TerminalLifecycle.Running
        "exited" -> TerminalLifecycle.Exited(m["exitCode"]?.toIntOrNull() ?: return null)
        "killed" -> TerminalLifecycle.Killed
        else -> return null
    }
    val storageExpireAt = Instant.fromEpochMilliseconds(m["expiresAtMs"]?.toLongOrNull() ?: return null)
    return ParsedTerminalRegistration(
        ref = ref,
        environmentId = envId,
        agentId = agentId,
        lifecycle = lifecycle,
        storageExpireAt = storageExpireAt,
    )
}

private fun ParsedTerminalRegistration.toRecord(
    m: Map<String, String>,
    resolveEnvironmentName: (String) -> String,
): TerminalRecord {
    val command = m["command"] ?: ""
    return TerminalRecord(
        summary = EnvironmentTerminalSummary(
            ref = ref,
            environmentId = environmentId,
            environmentName = resolveEnvironmentName(environmentId),
            agentId = agentId,
            name = m["name"]?.takeIf { it.isNotEmpty() } ?: command,
            command = command,
            cwd = m["cwd"] ?: "~",
            shell = m["shell"]?.takeIf { it.isNotEmpty() },
            lifecycle = lifecycle,
            createdAt = Instant.fromEpochMilliseconds(m["createdAtMs"]?.toLongOrNull() ?: 0L),
            hardDeadlineAt = m["hardDeadlineMs"]?.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) },
        ),
        totalByteCount = m.parseTotalByteCount(),
        retainedStartOffset = m["retainedStartOffset"]?.toULongOrNull() ?: 0uL,
        updatedAt = Instant.fromEpochMilliseconds(m["updatedAtMs"]?.toLongOrNull() ?: 0L),
        storageExpireAt = storageExpireAt,
    )
}

internal fun parseTerminalMeta(
    m: Map<String, String>,
    resolveEnvironmentName: (String) -> String,
): TerminalRecord? = parseTerminalRegistration(m)?.toRecord(m, resolveEnvironmentName)

/**
 * Side-effect-free read-only verdict for a terminal `(ref, dispatchTicket)` pair against
 * Redis provenance and the 24h freeze tombstone key.
 *
 * Unlike [TerminalTicketFreezeOutcome], absent/expired 24h tombstones and legacy unfrozen
 * `reserved` entries report [MissingEvidence] without writing Redis or extending any TTL.
 */
public enum class TerminalTicketReadOutcome {
    /** Matching ticket is frozen under the active 24h tombstone (or legacy `frozen` provenance); blocks future dispatch only. */
    Frozen,
    /** Matching ticket currently owns active `dispatching` provenance. */
    Dispatching,
    /** Matching ticket reached `terminated` provenance pending outbox ACK into Postgres. */
    TerminatedPendingAck,
    /** A different non-empty dispatch ticket owns the freeze tombstone or provenance for this ref. */
    ForeignTicket,
    /** No active matching freeze tombstone or finalized provenance exists (absent, 24h-expired, or legacy unfrozen `reserved`). */
    MissingEvidence,
}

/**
 * Preserved stable Redis root for environment terminal metadata, leases, provenance, 24h frozen
 * ticket tombstones, and outbox continuity across Turn execution-root cutovers (§4).
 */
public const val DefaultEnvTerminalKeyPrefix: String = "kodex:turn:env-terminal:v30"

/**
 * Redis-backed store for environment terminal metadata lifecycles, 60s rolling leases,
 * 1m post-exit/kill retention, O(n) ZSET indexes, Pub/Sub lifecycle wakeups, and pull-on-demand
 * output forwarding via [outputPullPort]. No terminal output bytes are stored in Redis.
 */
public class RedisEnvironmentTerminalStore(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    namespace: String,
    private val inventory: EnvironmentInventory,
    private val database: PostgresDatabase,
    private val activeLease: Duration = EnvironmentTerminalActiveLease,
    private val postTerminalRetention: Duration = EnvironmentTerminalRetention,
    private val clock: Clock? = null,
    private val emptyListRecheck: Duration = TerminalKeepalive,
    private val outputPullPort: TerminalOutputPullPort? = null,
) : TerminalStore, AutoCloseable {
    init {
        require(emptyListRecheck.isFinite() && emptyListRecheck.inWholeMilliseconds > 0L)
        require(activeLease.isPositive())
        require(postTerminalRetention.isPositive())
    }

    private val keyPrefix = namespace.trimEnd(':').also { require(it.isNotBlank()) }
    private val closed = AtomicBoolean(false)
    private val deliveryLock = Mutex()

    private fun metaKey(ref: ScriptRunRef) = "$keyPrefix:meta:${ref.value}".encodeToByteArray()
    private fun envZsetKey(envId: EnvironmentId) = "$keyPrefix:env:${envId.value}:terminals".encodeToByteArray()
    private fun envZsetPrefix() = "$keyPrefix:env:"
    private fun leasesKey() = "$keyPrefix:leases".encodeToByteArray()
    private fun hardDeadlinesKey() = "$keyPrefix:hard-deadlines".encodeToByteArray()
    private fun provenanceKey() = "$keyPrefix:provenance".encodeToByteArray()
    private fun frozenTicketKey(ref: ScriptRunRef) = "$keyPrefix:ticket-frozen:${ref.value}".encodeToByteArray()
    private fun pendingEventsKey() = "$keyPrefix:terminal-event-outbox".encodeToByteArray()
    private fun channel(ref: ScriptRunRef) = "$keyPrefix:ch:${ref.value}"
    private fun changesPrefix() = "$keyPrefix:changes:"
    private fun changesChannel(environmentId: EnvironmentId) = changesPrefix() + "env:${environmentId.value}"

    @Volatile
    private var triggerTerminalEventDrain: () -> Unit = {}

    @Volatile
    public var onTerminalTerminated: suspend (ScriptRunRef) -> Unit = {}

    private suspend fun conn(): StatefulRedisConnection<ByteArray, ByteArray> {
        if (closed.get()) throw TerminalRejected.Closed()
        return redis.connectBytes()
    }

    // A store only borrows its connections and bus. Their lifetime belongs to the Redis owner.
    override fun close() {
        closed.set(true)
    }

    private fun EnvironmentDescriptor.terminalName() = displayName.ifBlank { hostname }.ifBlank { environmentId.value }

    override fun environmentName(id: String): String = inventory.snapshot(currentUser()).firstOrNull { it.environmentId.value == id }
        ?.terminalName() ?: id

    private fun List<EnvironmentDescriptor>.terminalNames(id: EnvironmentId?) =
        filter { it.status != EnvironmentStatus.Revoked && (id == null || id == it.environmentId) }
            .associate { it.environmentId to it.terminalName() }

    private suspend fun visibleEnvironment(ref: ScriptRunRef): EnvironmentId? =
        get(ref)?.environmentId?.let(::EnvironmentId)

    private fun activeCaller() = with(originalAgentCaller()) {
        exists(AuthUsers.select(AuthUsers.userId).where {
            (AuthUsers.userId eq userId.value) and (AuthUsers.tenantId eq tenantId.value) and
                (AuthUsers.role eq role.name.lowercase()) and AuthUsers.isActive()
        }) and exists(AuthTenants.select(AuthTenants.tenantId).where {
            (AuthTenants.tenantId eq tenantId.value) and AuthTenants.deletingAt.isNull()
        })
    }

    private suspend fun visibleTerminalAgents(ids: Set<AgentId>): Set<AgentId> {
        if (ids.isEmpty()) return emptySet()
        return database.suspendTransaction {
            AgentsTable.select(AgentsTable.agentId).where {
                (AgentsTable.agentId inList ids.map { it.value }) and visibleAgents(AgentAction.Terminal) and activeCaller()
            }.mapTo(hashSetOf()) { AgentId(it[AgentsTable.agentId]) }
        }
    }

    private suspend inline fun authorizeTerminalMeta(
        ref: ScriptRunRef,
        metadata: Map<String, String>,
        bind: (UserContext, EnvironmentId) -> Boolean,
    ): ParsedTerminalRegistration? {
        if (metadata["ref"] != ref.value) return null
        val id = metadata["environmentId"]?.let(::EnvironmentId) ?: return null
        if (!bind(originalAgentCaller(), id)) return null
        val registration = parseTerminalRegistration(metadata) ?: return null
        if (!canAccessAgentTerminal(registration.agentId)) return null
        return registration
    }

    private suspend fun visibleRecord(ref: ScriptRunRef, metadata: Map<String, String>): TerminalRecord? {
        var descriptor: EnvironmentDescriptor? = null
        val registration = authorizeTerminalMeta(ref, metadata) { caller, id ->
            descriptor = inventory.bindEnvironment(caller, id)
            descriptor != null
        } ?: return null
        val envName = checkNotNull(descriptor).terminalName()
        return registration.toRecord(metadata) { envName }
    }

    private suspend fun visibleRegistration(
        ref: ScriptRunRef,
        metadata: Map<String, String>,
    ): ParsedTerminalRegistration? = authorizeTerminalMeta(ref, metadata) { caller, id ->
        inventory.canBindEnvironment(caller, id)
    }

    private suspend fun canAccessAgentTerminal(agent: AgentId?): Boolean =
        agent == null || agent in visibleTerminalAgents(setOf(agent))

    override suspend fun requireAccess(summary: EnvironmentTerminalSummary) {
        verifyCaller()
        if (!summary.ref.matchesOwner(summary.agentId) ||
            inventory.bindEnvironment(originalAgentCaller(), EnvironmentId(summary.environmentId)) == null ||
            !canAccessAgentTerminal(summary.agentId)
        ) {
            throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
        }
    }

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
        ref: ScriptRunRef,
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
        if (!ref.matchesOwner(agentId) || (agentId == null && rootAgentId != null)) return null
        val caller = currentUser()
        val environment = inventory.bindEnvironment(caller, environmentId) ?: return null
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        val ttlMs = ttlSeconds?.let { Math.multiplyExact(it, 1000L) }
        val resolvedName = name.takeIf(String::isValidIntentName)
            ?: command.takeIf(String::isValidIntentName) ?: "Script run"
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_CLAIM_DISPATCH_TICKET,
            ScriptOutputType.MULTI,
            arrayOf(
                metaKey(ref),
                envZsetKey(environmentId),
                provenanceKey(),
                frozenTicketKey(ref),
                leasesKey(),
                hardDeadlinesKey(),
                pendingEventsKey(),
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
                Json.encodeToString(caller).encodeToByteArray(),
            ),
        )
        val rc = (raw?.getOrNull(0) as? Number)?.toLong()
        return when (rc) {
            1L -> try {
                val createdAtMs = (raw.getOrNull(1) as? ByteArray)?.decodeToString()?.toLongOrNull()
                    ?: throw IllegalStateException("Missing createdAtMs in Redis ticket claim response for ${ref.value}.")
                val hardDeadlineMs = (raw.getOrNull(2) as? ByteArray)?.decodeToString()?.takeIf(String::isNotEmpty)?.toLongOrNull()
                // Neither CLI nor tool dispatch may start until the ledger can prove the original environment.
                database.bindTerminalEvent(ref, environmentId.value)
                verifyCaller()
                if (!canAccessAgentTerminal(agentId) || !isTerminalRunning(ref, environmentId, agentId)) {
                    throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
                }
                EnvironmentTerminalSummary(
                    ref = ref,
                    environmentId = environmentId.value,
                    environmentName = environment.terminalName(),
                    agentId = agentId,
                    name = resolvedName,
                    command = command,
                    cwd = cwd,
                    shell = shell?.takeIf(String::isNotEmpty),
                    lifecycle = TerminalLifecycle.Running,
                    createdAt = Instant.fromEpochMilliseconds(createdAtMs),
                    hardDeadlineAt = hardDeadlineMs?.let(Instant::fromEpochMilliseconds),
                )
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    try {
                        rollbackSpawn(ref, environmentId, agentId, dispatchTicket)
                    } catch (cleanup: Throwable) {
                        failure.addSuppressed(cleanup)
                    }
                }
                throw failure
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
        ref: ScriptRunRef,
        dispatchTicket: String,
    ): TerminalTicketFreezeOutcome {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val rc = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_FREEZE_PREPARING_TICKET,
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
                FrozenTicketRetentionMillis.toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                envZsetPrefix().encodeToByteArray(),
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
     * Pure read-only inspection of [dispatchTicket] for [ref] on the same Redis provenance hash
     * and 24h freeze tombstone key used by [freezePreparingTicket].
     *
     * Never writes Redis, never creates or extends the 24h freeze TTL, never deletes legacy
     * provenance, and never triggers background outbox draining.
     */
    public suspend fun inspectDispatchTicket(
        ref: ScriptRunRef,
        dispatchTicket: String,
    ): TerminalTicketReadOutcome {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val rc = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_INSPECT_DISPATCH_TICKET,
            ScriptOutputType.INTEGER,
            arrayOf(
                provenanceKey(),
                frozenTicketKey(ref),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                dispatchTicket.encodeToByteArray(),
            ),
        )
        return when (rc) {
            0L -> TerminalTicketReadOutcome.ForeignTicket
            1L -> TerminalTicketReadOutcome.Frozen
            2L -> TerminalTicketReadOutcome.Dispatching
            3L -> TerminalTicketReadOutcome.TerminatedPendingAck
            4L -> TerminalTicketReadOutcome.MissingEvidence
            else -> throw IllegalStateException("Unexpected Redis ticket inspection outcome ($rc) for ${ref.value}.")
        }
    }

    /** Generates a ticket and uses the same claim and event binding as normal dispatch. */
    override suspend fun createPendingRunning(
        ref: ScriptRunRef,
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
        ref: ScriptRunRef,
        environmentId: EnvironmentId,
        agentId: AgentId?,
        dispatchTicket: String?,
    ) {
        val removed = conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_ROLLBACK,
            ScriptOutputType.INTEGER,
            arrayOf(
                metaKey(ref),
                envZsetKey(environmentId),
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
        if (removed == 1L) runBestEffortRevoke(ref)
    }

    /**
     * The authenticated device supplies only its original dispatch ticket and an absolute sample.
     * Returns only the admission verdict; the stored total is not echoed back as a continuation cursor.
     * Forbidden is an identity rejection, not a request to kill the local process.
     */
    override suspend fun acceptMetadataReport(
        callerEnvironmentId: EnvironmentId,
        ref: ScriptRunRef,
        dispatchTicket: String,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalHttpReportResult {
        if (dispatchTicket.isBlank()) return TerminalHttpReportResult.Forbidden
        val activeLeaseMs = activeLease.inWholeMilliseconds.coerceAtLeast(1L)
        val retentionMs = postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L)
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_REPORT,
            ScriptOutputType.MULTI,
            arrayOf(
                metaKey(ref),
                envZsetKey(callerEnvironmentId),
                leasesKey(),
                hardDeadlinesKey(),
                pendingEventsKey(),
                provenanceKey(),
            ),
            arrayOf(
                ref.value.encodeToByteArray(),
                callerEnvironmentId.value.encodeToByteArray(),
                totalByteCount.toString().encodeToByteArray(),
                (exitCode?.toString() ?: "").encodeToByteArray(),
                clockOverrideArg(),
                activeLeaseMs.toString().encodeToByteArray(),
                retentionMs.toString().encodeToByteArray(),
                channel(ref).encodeToByteArray(),
                changesPrefix().encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                dispatchTicket.encodeToByteArray(),
            ),
        ) ?: error("Missing terminal report result.")

        if (raw.size != 2) error("Invalid terminal report result arity: ${raw.size}")
        val statusCode = when (val rawStatus = raw[0]) {
            is Long -> rawStatus
            is Int -> rawStatus.toLong()
            else -> error("Invalid terminal report status type.")
        }
        val justTerminated = when (val rawFlag = raw[1]) {
            is Long -> rawFlag
            is Int -> rawFlag.toLong()
            else -> error("Invalid terminal report termination flag type.")
        }
        val verdict = when (statusCode) {
            200L -> TerminalHttpReportResult.Accepted
            409L -> TerminalHttpReportResult.Conflict
            403L -> TerminalHttpReportResult.Forbidden
            410L -> TerminalHttpReportResult.Gone
            else -> error("Invalid terminal report status: $statusCode")
        }
        when (justTerminated) {
            0L -> Unit
            1L -> {
                triggerTerminalEventDrain()
                runBestEffortRevoke(ref)
            }
            else -> error("Invalid terminal report termination flag: $justTerminated")
        }
        return verdict
    }

    /**
     * Authoritatively transitions a `running` terminal to `killed` with 1m retention tombstone
     * so subsequent HTTP reports immediately receive `410 Gone` and kill the remote process tree,
     * while unconditionally recording the `Killed` fact in `terminal-event-outbox`.
     */
    override suspend fun markKilled(ref: ScriptRunRef): Boolean {
        val summary = get(ref) ?: throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
        if (killBatch(ref, EnvironmentId(summary.environmentId), summary.agentId).isEmpty()) return false
        runBestEffortRevoke(ref)
        return true
    }

    override suspend fun retireAgentTerminals(
        agentId: AgentId,
        environmentId: EnvironmentId,
        dispatchKill: suspend (ScriptRunRef) -> Unit,
    ) {
        // This is an already accepted reconfiguration running as the target's active owner.
        val owner = currentUser()
        if (database.activeAgentOwner(agentId) != owner || inventory.bindEnvironment(owner, environmentId) == null) return
        for (terminal in indexedTerminals(setOf(environmentId.value), agentId)) {
            currentCoroutineContext().ensureActive()
            val ref = terminal.ref
            try {
                withContext(NonCancellable) {
                    if (killBatch(ref, environmentId, agentId).isNotEmpty()) {
                        runBestEffortRevoke(ref)
                        dispatchKill(ref)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                terminalStoreLogger.warn(failure) { "Could not close retired terminal ${ref.value}." }
            }
        }
    }

    private suspend fun runBestEffortRevoke(ref: ScriptRunRef) {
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
        ref: ScriptRunRef,
        caller: String,
        kill: suspend (EnvironmentId, ScriptRunRef) -> Unit,
    ) {
        if (caller.isEmpty()) return
        try {
            withContext(userContextElement(Json.decodeFromString<UserContext>(caller))) { kill(environmentId, ref) }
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
        scope: CoroutineScope, events: PostgresTerminalEvents,
        onStorageHandoff: () -> Unit = {},
        kill: suspend (EnvironmentId, ScriptRunRef) -> Unit,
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
                            currentCoroutineContext().ensureActive()
                            terminalStoreLogger.warn(cancelled) { "Terminal outbox drain cancelled by downstream call" }
                        } catch (_: StorageHandoff) {
                            runCatching { onStorageHandoff() }
                            break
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
                    var hardDeadlineRank = 0L
                    while (isActive) {
                        delay(1.seconds)
                        try {
                            val batch = reapHardDeadlines(hardDeadlineRank)
                            hardDeadlineRank = batch.nextRank
                            if (batch.killed.isNotEmpty()) {
                                val semaphore = Semaphore(ReapDispatchConcurrency)
                                coroutineScope {
                                    for ((ref, env, caller) in batch.killed) {
                                        launch {
                                            semaphore.withPermit {
                                                runBestEffortRevoke(ref)
                                                runBestEffortKill(env, ref, caller, kill)
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            terminalStoreLogger.warn(cancelled) {
                                "Environment terminal hard-deadline reaper iteration cancelled by downstream call"
                            }
                        } catch (_: StorageHandoff) {
                            runCatching { onStorageHandoff() }
                            break
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Environment terminal hard-deadline reaper failed" }
                        }
                    }
                }
                launch(CoroutineName("cloud-env-terminal-lease-reaper-loop")) {
                    var leaseRank = 0L
                    while (isActive) {
                        delay(1.seconds)
                        try {
                            leaseRank = reapExpiredTerminals(leaseRank, kill)
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            terminalStoreLogger.warn(cancelled) {
                                "Environment terminal lease reaper iteration cancelled by downstream call"
                            }
                        } catch (_: StorageHandoff) {
                            runCatching { onStorageHandoff() }
                            break
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Environment terminal lease reaper failed" }
                        }
                    }
                }
                launch(CoroutineName("cloud-env-terminal-provenance-sweeper")) {
                    runProvenanceSweeperLoop()
                }
            }
        } finally {
            triggerTerminalEventDrain = {}
            requests.close()
        }
    }

    private data class KilledTerminal(val ref: ScriptRunRef, val environmentId: EnvironmentId, val caller: String)

    private data class HardDeadlineBatch(val nextRank: Long, val killed: List<KilledTerminal>)

    private fun decodeKilledTuples(raw: List<ByteArray>): List<KilledTerminal> {
        val out = ArrayList<KilledTerminal>(raw.size / 3)
        var i = 0
        while (i + 2 < raw.size) {
            val idStr = runCatching { raw[i].decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            val envStr = runCatching { raw[i + 1].decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            val callerStr = runCatching { raw[i + 2].decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            if (idStr == null || !ScriptRunRef.isValid(idStr) || envStr.isNullOrEmpty() || callerStr == null) {
                terminalStoreLogger.error { "Malformed killed terminal tuple at offset $i; skipping entry." }
            } else {
                out.add(KilledTerminal(ScriptRunRef(idStr), EnvironmentId(envStr), callerStr))
            }
            i += 3
        }
        if (i != raw.size) {
            terminalStoreLogger.error { "Truncated killed terminal tuple tail (${raw.size - i} element(s)); ignoring tail." }
        }
        return out
    }

    private suspend fun reapHardDeadlines(rank: Long): HardDeadlineBatch {
        val safeRank = rank.coerceAtLeast(0L)
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_KILL,
            ScriptOutputType.MULTI,
            arrayOf(leasesKey(), hardDeadlinesKey(), pendingEventsKey(), provenanceKey()),
            arrayOf(
                byteArrayOf(),
                clockOverrideArg(),
                postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L).toString().encodeToByteArray(),
                keyPrefix.encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                ReapBatchSize.toString().encodeToByteArray(),
                byteArrayOf(),
                byteArrayOf(),
                safeRank.toString().encodeToByteArray(),
            ),
        ) ?: throw IllegalStateException("Missing Redis hard-deadline sweep result.")
        if (raw.isEmpty()) throw IllegalStateException("Empty Redis hard-deadline sweep result.")
        val nextRank = raw[0].decodeToString(throwOnInvalidSequence = true).toLongOrNull()
            ?.takeIf { it >= 0L }
            ?: throw IllegalStateException("Invalid nextRank in Redis hard-deadline sweep result.")
        val killed = decodeKilledTuples(raw.subList(1, raw.size))
        if (killed.isNotEmpty()) triggerTerminalEventDrain()
        return HardDeadlineBatch(nextRank = nextRank, killed = killed)
    }

    private suspend fun killBatch(
        ref: ScriptRunRef,
        environment: EnvironmentId,
        agent: AgentId?,
    ): List<KilledTerminal> {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_KILL,
            ScriptOutputType.MULTI,
            arrayOf(leasesKey(), hardDeadlinesKey(), pendingEventsKey(), provenanceKey()),
            arrayOf(
                ref.value.encodeToByteArray(),
                clockOverrideArg(),
                postTerminalRetention.inWholeMilliseconds.coerceAtLeast(1L).toString().encodeToByteArray(),
                keyPrefix.encodeToByteArray(),
                IndexZsetExpiryPaddingMillis.toString().encodeToByteArray(),
                ReapBatchSize.toString().encodeToByteArray(),
                environment.value.encodeToByteArray(),
                (agent?.value?.toString() ?: "").encodeToByteArray(),
            ),
        ) ?: throw IllegalStateException("Missing Redis kill result for ${ref.value}.")
        if (raw.size == 1 && raw[0].contentEquals(KillConflictMarkerBytes)) {
            throw TerminalRejected.Local(
                TerminalReason.UNAVAILABLE,
                "Terminal ${ref.value} could not be killed due to conflicting exit or corrupted provenance.",
            )
        }
        val killed = decodeKilledTuples(raw)
        if (killed.isNotEmpty()) triggerTerminalEventDrain()
        return killed
    }

    /** Suppress Owner notification without suppressing the exit fact or explicit listeners. */
    override suspend fun disableExitNotification(ref: ScriptRunRef) {
        val environment = visibleEnvironment(ref) ?: return
        conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_DISABLE_NOTIFY,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref), provenanceKey()),
            arrayOf(ref.value.encodeToByteArray(), environment.value.encodeToByteArray()),
        )
    }

    /**
     * Executes `LUA_TOUCH_RUNNING` to update `updatedAtMs` only while `status == 'running'`,
     * keeping `terminal details.updatedAt` visible after EOF writes without extending key TTL
     * or storing a `stdinClosed` flag (the Daemon authoritatively enforces `SHELL_STDIN_CLOSED`).
     */
    override suspend fun markStdinClosed(ref: ScriptRunRef): Boolean {
        val environment = visibleEnvironment(ref) ?: return false
        return conn().evalLuaScript<ByteArray, ByteArray, Long>(
            LUA_TOUCH_RUNNING,
            ScriptOutputType.INTEGER,
            arrayOf(metaKey(ref)),
            arrayOf(clockOverrideArg(), environment.value.encodeToByteArray()),
        ) == 1L
    }

    /**
     * Fast Redis liveness check for terminal-bound `AgentCli` credentials.
     */
    override suspend fun isTerminalRunning(
        ref: ScriptRunRef,
        environmentId: EnvironmentId,
        agentId: AgentId?,
    ): Boolean = isTerminalRunningMeta(
        fields = readMeta(ref, TerminalMetaProjection.Liveness),
        environmentId = environmentId,
        agentId = agentId,
    )

    /**
     * Unacknowledged exits visible through both the original environment and any associated
     * Agent. The event reader still verifies reservations and authorizes committed facts.
     */
    public suspend fun pendingExits(refs: Set<ScriptRunRef>): Set<ScriptRunRef> {
        if (refs.isEmpty()) return emptySet()
        // Provenance survives metadata expiry and is removed only after the ledger commits.
        val pending = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_PENDING_EXITS, ScriptOutputType.MULTI, arrayOf(provenanceKey()),
            refs.map { it.value.encodeToByteArray() }.toTypedArray(),
        )
        val bindings = checkNotNull(pending).chunked(2).associate { (ref, env) ->
            ScriptRunRef(ref.decodeToString()) to EnvironmentId(env.decodeToString())
        }
        if (bindings.isEmpty()) return emptySet()
        val environments = activeEnvironments(bindings.values.toSet())
        val candidates = bindings.filterValues { it.value in environments }.keys
        // The Lua projection checks the canonical address against provenance, including
        // ownerAgentId even when notifyOnExit is false. Opaque addresses are not admitted.
        val agents = candidates.associateWith { it.parseAgentAddressOrNull()?.agentId?.let(::AgentId) }
        val visible = visibleTerminalAgents(agents.values.filterNotNullTo(hashSetOf()))
        return agents.filterValues { it == null || it in visible }.keys
    }

    /** Verify the frozen bytes and ticket before delivery, ACK only after PG commits. */
    private suspend fun drainTerminalExitOutbox(
        events: PostgresTerminalEvents,
    ): Unit = deliveryLock.withLock {
        val async = conn().async()
        var cursor: ScanCursor = ScanCursor.INITIAL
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
                        (event.status == StableScriptRunExitedEvent.Status.Exited) != (event.exitCode != null)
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
                            terminalStoreLogger.error { "Exit provenance mismatch for $rawRef; isolated atomically." }
                        }
                        continue
                    }
                    if (events.publish(event)) {
                        ackTerminalOutbox(refBytes, payloadBytes, event)
                    }
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    terminalStoreLogger.warn(cancelled) { "Terminal exit delivery cancelled for $rawRef; remains pending in outbox" }
                } catch (handoff: StorageHandoff) {
                    throw handoff
                } catch (failure: Exception) {
                    terminalStoreLogger.warn(failure) { "Terminal exit event remains pending in outbox for $rawRef" }
                }
            }
            cursor = page
        } while (!cursor.isFinished)
    }

    private data class LeaseReapResult(
        val progressed: Boolean,
        val skipped: Boolean,
        val disconnectedEnvironmentId: EnvironmentId?,
        val caller: String = "",
    )

    private suspend fun scanExpiredLeases(rank: Long): List<ByteArray> =
        conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_SCAN_EXPIRED_LEASES,
            ScriptOutputType.MULTI,
            arrayOf(leasesKey()),
            arrayOf(
                clockOverrideArg(),
                ReapBatchSize.toString().encodeToByteArray(),
                rank.coerceAtLeast(0L).toString().encodeToByteArray(),
            ),
        ) ?: throw IllegalStateException("Missing Redis expired-lease scan result.")

    private suspend fun reapLeaseOnce(ref: ScriptRunRef): LeaseReapResult {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<Any?>>(
            LUA_REAP_LEASE,
            ScriptOutputType.MULTI,
            arrayOf(
                metaKey(ref),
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
                FrozenTicketRetentionMillis.toString().encodeToByteArray(),
            ),
        ) ?: return LeaseReapResult(progressed = false, skipped = true, disconnectedEnvironmentId = null)
        val code = (raw.getOrNull(0) as? Number)?.toLong()
        return when (code) {
            2L -> {
                val envStr = (raw.getOrNull(1) as? ByteArray)?.decodeToString().orEmpty()
                LeaseReapResult(
                    progressed = true,
                    skipped = false,
                    disconnectedEnvironmentId = envStr.takeIf(String::isNotEmpty)?.let(::EnvironmentId),
                    caller = (raw.getOrNull(2) as? ByteArray)?.decodeToString().orEmpty(),
                )
            }
            1L -> LeaseReapResult(progressed = true, skipped = false, disconnectedEnvironmentId = null)
            0L -> LeaseReapResult(progressed = false, skipped = false, disconnectedEnvironmentId = null)
            -1L -> LeaseReapResult(progressed = false, skipped = true, disconnectedEnvironmentId = null)
            else -> LeaseReapResult(progressed = false, skipped = true, disconnectedEnvironmentId = null)
        }
    }

    /**
     * Reaps terminals whose rolling active lease in [leasesKey] has expired, advancing an in-memory
     * rank past still-due corrupted, conflicted, or unknown items so healthy entries behind them
     * are still reached.
     */
    private suspend fun reapExpiredTerminals(
        initialRank: Long,
        dispatchKill: suspend (EnvironmentId, ScriptRunRef) -> Unit,
    ): Long {
        val async = conn().async()
        var rank = initialRank.coerceAtLeast(0L)
        while (true) {
            val due = scanExpiredLeases(rank)
            if (due.isEmpty()) return 0L
            val progressed = AtomicBoolean(false)
            val skipped = AtomicLong(0L)
            val semaphore = Semaphore(ReapDispatchConcurrency)
            coroutineScope {
                for (raw in due) {
                    val rawStr = runCatching { raw.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                    val ref = rawStr?.takeIf(ScriptRunRef::isValid)?.let(::ScriptRunRef)
                    if (ref == null) {
                        val removed = try {
                            async.zrem(leasesKey(), raw).awaitRedisCancellable()
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            terminalStoreLogger.warn(cancelled) { "Malformed lease entry removal cancelled by downstream call." }
                            null
                        } catch (failure: Exception) {
                            terminalStoreLogger.warn(failure) { "Failed to remove malformed lease entry." }
                            null
                        }
                        when {
                            removed == null -> skipped.incrementAndGet()
                            removed > 0L -> progressed.set(true)
                            else -> Unit
                        }
                        continue
                    }
                    launch {
                        semaphore.withPermit {
                            val reaped = try {
                                reapLeaseOnce(ref)
                            } catch (cancelled: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                terminalStoreLogger.warn(cancelled) {
                                    "Reap cancelled by downstream call for expired terminal lease ${ref.value}."
                                }
                                skipped.incrementAndGet()
                                return@withPermit
                            } catch (failure: Exception) {
                                terminalStoreLogger.warn(failure) { "Failed to reap expired terminal lease ${ref.value}." }
                                skipped.incrementAndGet()
                                return@withPermit
                            }
                            if (reaped.progressed) progressed.set(true)
                            if (reaped.skipped) skipped.incrementAndGet()
                            val envId = reaped.disconnectedEnvironmentId
                            if (envId != null) {
                                triggerTerminalEventDrain()
                                runBestEffortKill(envId, ref, reaped.caller, dispatchKill)
                                runBestEffortRevoke(ref)
                            }
                        }
                    }
                }
            }
            if (due.size < ReapBatchSize.toInt()) return 0L
            val nextRank = rank + skipped.get()
            if (!progressed.get()) return nextRank
            rank = nextRank
        }
    }

    private enum class ProvenanceAnomalyKind(val label: String) {
        MalformedRef("malformed_ref"),
        CorruptProvenance("corrupt_provenance"),
        DispatchingNoLease("dispatching_no_lease"),
        TerminatedNoOutbox("terminated_no_outbox"),
        LegacyState("legacy_state"),
        ReapLag("reap_lag"),
    }

    private suspend fun scanProvenancePage(cursor: ByteArray): Pair<ByteArray, List<ByteArray>> {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_SCAN_PROVENANCE_PAGE,
            ScriptOutputType.MULTI,
            arrayOf(provenanceKey()),
            arrayOf(cursor, ProvenanceScanCount.toString().encodeToByteArray()),
        ) ?: throw IllegalStateException("Missing Redis provenance scan result.")
        if (raw.isEmpty()) throw IllegalStateException("Empty Redis provenance scan result.")
        return raw[0] to raw.subList(1, raw.size)
    }

    private suspend fun inspectProvenanceSlice(fields: List<ByteArray>): List<Pair<String, ProvenanceAnomalyKind>> {
        if (fields.isEmpty()) return emptyList()
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_INSPECT_PROVENANCE_BATCH,
            ScriptOutputType.MULTI,
            arrayOf(provenanceKey(), leasesKey(), hardDeadlinesKey(), pendingEventsKey()),
            fields.toTypedArray(),
        ) ?: throw IllegalStateException("Missing Redis provenance inspection result.")
        if (raw.size % 2 != 0) throw IllegalStateException("Odd Redis provenance inspection result arity: ${raw.size}.")
        val out = ArrayList<Pair<String, ProvenanceAnomalyKind>>(raw.size / 2)
        var i = 0
        while (i + 1 < raw.size) {
            val refStr = raw[i].decodeToString(throwOnInvalidSequence = true)
            val code = raw[i + 1].decodeToString(throwOnInvalidSequence = true).toLongOrNull()
            val kind = when (code) {
                1L -> ProvenanceAnomalyKind.CorruptProvenance
                2L -> ProvenanceAnomalyKind.DispatchingNoLease
                3L -> ProvenanceAnomalyKind.TerminatedNoOutbox
                4L -> ProvenanceAnomalyKind.LegacyState
                5L -> ProvenanceAnomalyKind.ReapLag
                else -> null
            }
            if (kind != null) out.add(refStr to kind)
            i += 2
        }
        return out
    }

    /**
     * Read-only direct sweep over [provenanceKey]. Never mutates Redis keys, holds [deliveryLock],
     * or waits on PG/Kill; reports anomalies immediately on first detection and throttles ongoing
     * summaries to once per [ProvenanceReportInterval] using a monotonic clock.
     */
    private suspend fun runProvenanceSweeperLoop() {
        val zeroCursor = "0".encodeToByteArray()
        var cursor = zeroCursor
        var pendingFields: List<ByteArray> = emptyList()
        var pageOffset = 0
        var roundIncomplete = false
        val roundCounts = linkedMapOf<ProvenanceAnomalyKind, Long>()
        val roundSamples = linkedMapOf<ProvenanceAnomalyKind, String>()
        var lastReportedAt: TimeMark? = null
        var anomalyActive = false

        fun resetRound() {
            cursor = zeroCursor
            pendingFields = emptyList()
            pageOffset = 0
            roundIncomplete = false
            roundCounts.clear()
            roundSamples.clear()
        }

        fun recordAnomaly(kind: ProvenanceAnomalyKind, validSample: String?) {
            roundCounts[kind] = (roundCounts[kind] ?: 0L) + 1L
            if (validSample != null && kind !in roundSamples) {
                roundSamples[kind] = validSample
            }
        }

        while (currentCoroutineContext().isActive) {
            var completedRound = false
            try {
                if (pageOffset >= pendingFields.size) {
                    val (nextCursor, fields) = try {
                        scanProvenancePage(cursor)
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        terminalStoreLogger.warn(cancelled) { "Provenance HSCAN step cancelled by downstream call; restarting round." }
                        resetRound()
                        delay(ProvenanceScanStepInterval)
                        continue
                    } catch (failure: Exception) {
                        terminalStoreLogger.warn(failure) { "Provenance HSCAN step failed; discarding partial round and restarting from cursor 0." }
                        resetRound()
                        delay(ProvenanceScanStepInterval)
                        continue
                    }
                    cursor = nextCursor
                    pendingFields = fields
                    pageOffset = 0
                    if (pendingFields.isEmpty()) {
                        if (cursor.contentEquals(zeroCursor)) {
                            completedRound = true
                        } else {
                            delay(ProvenanceScanStepInterval)
                            continue
                        }
                    }
                }
                if (!completedRound) {
                    val end = minOf(pageOffset + ProvenanceScanCount, pendingFields.size)
                    val slice = pendingFields.subList(pageOffset, end)
                    pageOffset = end
                    val validRefs = ArrayList<ByteArray>(slice.size)
                    for (field in slice) {
                        val refStr = runCatching { field.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                        if (refStr == null || !ScriptRunRef.isValid(refStr)) {
                            recordAnomaly(ProvenanceAnomalyKind.MalformedRef, null)
                        } else {
                            validRefs.add(field)
                        }
                    }
                    if (validRefs.isNotEmpty()) {
                        try {
                            for ((refStr, kind) in inspectProvenanceSlice(validRefs)) {
                                recordAnomaly(kind, refStr)
                            }
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            roundIncomplete = true
                            terminalStoreLogger.warn(cancelled) { "Provenance inspect slice cancelled by downstream call; marking round incomplete." }
                        } catch (failure: Exception) {
                            roundIncomplete = true
                            terminalStoreLogger.warn(failure) { "Provenance inspect slice failed; skipping slice and marking round incomplete." }
                        }
                    }
                    if (cursor.contentEquals(zeroCursor) && pageOffset >= pendingFields.size) {
                        completedRound = true
                    }
                }
                if (completedRound) {
                    val total = roundCounts.values.sum()
                    val nowMark = TimeSource.Monotonic.markNow()
                    if (total > 0L) {
                        val shouldReport = !anomalyActive ||
                            lastReportedAt == null ||
                            lastReportedAt.elapsedNow() >= ProvenanceReportInterval
                        if (shouldReport) {
                            val summary = roundCounts.entries.joinToString(", ") { (kind, count) ->
                                val sample = roundSamples[kind]
                                if (sample != null) "${kind.label}=$count(sample=$sample)" else "${kind.label}=$count"
                            }
                            terminalStoreLogger.warn {
                                "Terminal provenance sweep anomalies (incomplete=$roundIncomplete): $summary"
                            }
                            lastReportedAt = nowMark
                            anomalyActive = true
                        }
                    } else if (!roundIncomplete && anomalyActive) {
                        terminalStoreLogger.info { "Terminal provenance sweep returned clean with no anomalies." }
                        anomalyActive = false
                        lastReportedAt = null
                    }
                    resetRound()
                    delay(ProvenanceScanRoundInterval)
                } else {
                    delay(ProvenanceScanStepInterval)
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                roundIncomplete = true
                terminalStoreLogger.warn(cancelled) { "Provenance sweep step cancelled by downstream call." }
                delay(ProvenanceScanStepInterval)
            } catch (failure: Exception) {
                terminalStoreLogger.warn(failure) { "Provenance sweep step failed unexpectedly; restarting round." }
                resetRound()
                delay(ProvenanceScanStepInterval)
            }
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
        ref: ScriptRunRef,
        projection: TerminalMetaProjection,
    ): Map<String, String> =
        decodeTerminalMeta(
            projection.fields,
            conn().async().hmget(metaKey(ref), *projection.encodedKeys).awaitRedisCancellable().orEmpty(),
        )

    override suspend fun get(ref: ScriptRunRef): EnvironmentTerminalSummary? =
        getRecord(ref)?.summary

    override suspend fun getRecord(ref: ScriptRunRef): TerminalRecord? =
        visibleRecord(ref, readMeta(ref, TerminalMetaProjection.Record))

    override suspend fun getDetails(ref: ScriptRunRef): EnvironmentTerminalDetails? =
        getRecord(ref)?.toDetails()

    private data class TerminalListSnapshot(
        val summaries: List<EnvironmentTerminalSummary>,
        val earliestRemainingMs: Long?,
    )

    private val newestFirst = compareByDescending<EnvironmentTerminalSummary> { it.createdAt }.thenBy { it.ref.value }

    override suspend fun list(environmentId: EnvironmentId?, agentId: AgentId?): List<EnvironmentTerminalSummary> =
        listWithEarliestExpiry(inventory.snapshot(originalAgentCaller()).terminalNames(environmentId), agentId).summaries

    private suspend fun activeEnvironments(ids: Set<EnvironmentId>): Set<String> {
        val caller = originalAgentCaller()
        return database.suspendTransaction {
            with(OwnedEnvironments) {
                select(environmentId, ownerKind, tenantId, userId).where {
                    (environmentId inList ids.map { it.value }) and (tenantId eq caller.tenantId.value) and
                        revokedAt.isNull() and activeCaller()
                }.mapNotNullTo(hashSetOf()) { row ->
                    row[environmentId].takeIf { row.environmentOwner().isVisibleTo(caller) }
                }
            }
        }
    }

    private data class IndexedTerminal(val ref: ScriptRunRef, val agent: AgentId?, val remainingMs: Long)

    private suspend fun indexedTerminals(environments: Set<String>, agentId: AgentId?): List<IndexedTerminal> {
        val raw = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray>>(
            LUA_PRUNE_AND_LIST_INDEX,
            ScriptOutputType.MULTI,
            environments.map { envZsetKey(EnvironmentId(it)) }.toTypedArray(),
            arrayOf(clockOverrideArg(), ExpiryWakeupSlackMs.toString().encodeToByteArray(), keyPrefix.encodeToByteArray()),
        ).orEmpty()
        if (raw.isEmpty()) return emptyList()
        val serverNowMs = raw[0].decodeToString().toLong()
        return raw.drop(1).chunked(3).mapNotNull { (key, score, owner) ->
            val ref = runCatching { ScriptRunRef(key.decodeToString()) }.getOrNull() ?: return@mapNotNull null
            val agent = owner.decodeToString().takeIf { it.isNotEmpty() }?.let {
                AgentId(it.toIntOrNull()?.takeIf { id -> id >= 0 } ?: return@mapNotNull null)
            }
            if (agentId != null && agent != agentId) return@mapNotNull null
            if (!ref.matchesOwner(agent)) return@mapNotNull null
            val expiry = score.decodeToString().toDoubleOrNull()?.toLong() ?: return@mapNotNull null
            IndexedTerminal(ref, agent, expiry - serverNowMs)
        }
    }

    private suspend fun listWithEarliestExpiry(names: Map<EnvironmentId, String>, agentId: AgentId?): TerminalListSnapshot {
        if (names.isEmpty()) return TerminalListSnapshot(emptyList(), null)
        // The directory is a cache. Recheck its ACL, then authorize all associations before
        // fetching commands, computing expiry or sorting, including for an unfiltered list.
        val environments = activeEnvironments(names.keys)
        if (environments.isEmpty()) return TerminalListSnapshot(emptyList(), null)
        val candidates = indexedTerminals(environments, agentId)
        val visible = visibleTerminalAgents(candidates.mapNotNullTo(hashSetOf()) { it.agent })
        val allowed = candidates.filter { it.agent == null || it.agent in visible }
        if (allowed.isEmpty()) return TerminalListSnapshot(emptyList(), null)
        val projection = TerminalMetaProjection.Record
        val records = conn().evalLuaScript<ByteArray, ByteArray, List<ByteArray?>>(
            LUA_LIST_RECORDS, ScriptOutputType.MULTI, allowed.map { metaKey(it.ref) }.toTypedArray(), projection.encodedKeys,
        ).orEmpty()
        check(records.size == allowed.size * projection.fields.size) { "Incomplete terminal list response." }
        var earliestRemainingMs: Long? = null
        val out = ArrayList<EnvironmentTerminalSummary>(allowed.size)
        for ((index, candidate) in allowed.withIndex()) {
            val start = index * projection.fields.size
            val fields = buildMap {
                projection.fields.forEachIndexed { i, field ->
                    records[start + i]?.let { put(field, it.decodeToString()) }
                }
            }
            if (fields["ref"] != candidate.ref.value || fields["environmentId"] !in environments) continue
            val name = fields["environmentId"]?.let { names[EnvironmentId(it)] } ?: continue
            val summary = parseTerminalMeta(fields) { name }?.summary ?: continue
            if (summary.agentId != candidate.agent) continue
            earliestRemainingMs = minOf(earliestRemainingMs ?: Long.MAX_VALUE, candidate.remainingMs)
            out += summary
        }
        return TerminalListSnapshot(out.sortedWith(newestFirst), earliestRemainingMs)
    }

    override fun observeList(environmentId: EnvironmentId?, agentId: AgentId?): Flow<List<EnvironmentTerminalSummary>> =
        inventory.observe(originalAgentCaller()).map { it.terminalNames(environmentId) }.distinctUntilChanged().flatMapLatest { names ->
            if (names.isEmpty()) flowOf(emptyList())
            else observeEnvironments(names, agentId)
        }.buffer(0).distinctUntilChanged()

    private fun changes(id: EnvironmentId) = flow {
        bus.withSubscription(changesChannel(id), capacity = 1) { events ->
            emit(Unit)
            for (event in events) emit(Unit)
        }
    }

    private fun observeEnvironments(names: Map<EnvironmentId, String>, agentId: AgentId?) = flow {
        coroutineScope {
            // Subscribe everywhere before reading. Never merge a fresh list with another
            // environment's previously authorized (and possibly revoked) rows.
            val signals = combine(names.keys.map(::changes)) { Unit }.conflate().produceIn(this)
            signals.receive()
            while (true) {
                val (summaries, earliestRemainingMs) = listWithEarliestExpiry(names, agentId)
                emit(summaries)
                // An empty index has no expiry to wake us if the first creation signal is lost.
                val waitMs = earliestRemainingMs?.let(::waitForRemainingExpiry) ?: emptyListRecheck.inWholeMilliseconds
                withTimeoutOrNull(waitMs) { signals.receive() }
            }
        }
    }

    /**
     * Returns a coherent byte slice. A cursor inside a UTF-8 code point rounds forward
     * to the next boundary. A limit smaller than the next code point may return no
     * retained bytes; retry with a larger limit. The skipped retention gap does not
     * consume the limit.
     */
    private fun newTerminalPullDeadline(): TimeMark =
        TimeSource.Monotonic.markNow() + TerminalOutputPullBudget

    private suspend inline fun <T> withPullSliceTimeout(
        deadline: TimeMark,
        crossinline block: suspend () -> T,
    ): T? {
        currentCoroutineContext().ensureActive()
        val remaining = remainingPullDuration(deadline) ?: return null
        val result = withTimeoutOrNull(remaining) { block() }
        currentCoroutineContext().ensureActive()
        return result
    }

    private data class PullIdentity(
        val environmentId: String,
        val agentId: AgentId?,
        val dispatchTicket: String,
    ) {
        fun matches(environmentId: String, agentId: AgentId?, dispatchTicket: String): Boolean =
            this.dispatchTicket == dispatchTicket &&
                this.environmentId == environmentId &&
                this.agentId == agentId

        fun matches(other: PullIdentity): Boolean =
            matches(other.environmentId, other.agentId, other.dispatchTicket)
    }

    private data class PullBefore<out M>(
        val identity: PullIdentity,
        val lifecycle: TerminalLifecycle,
        val meta: M? = null,
    )

    private data class FollowPullMeta(
        val identity: PullIdentity,
        val lifecycle: TerminalLifecycle,
        val sampledTotal: ULong,
    )

    private data class BoundPullIdentity(
        val identity: PullIdentity,
        val lifecycle: TerminalLifecycle,
        val connectionGeneration: ConnectionGeneration?,
    )

    private data class SealedWaitTarget(
        val identity: PullIdentity,
        val generation: ConnectionGeneration,
    )

    private enum class SealedWaitReason {
        GenerationChanged,
        Terminated,
    }

    private sealed interface PullStep<out M> {
        data class NotFound<out M>(val meta: M? = null) : PullStep<M>
        data class Closed<out M>(val meta: M? = null) : PullStep<M>
        data class NotRetained<out M>(val meta: M? = null) : PullStep<M>
        data class Busy<out M>(val meta: M? = null) : PullStep<M>
        data class InvalidCursor<out M>(val meta: M? = null) : PullStep<M>
        data class Unavailable<out M>(val meta: M? = null) : PullStep<M>
        data class RetryableUnavailable<out M>(val meta: M? = null) : PullStep<M>
        data class OffsetOutOfRange(val totalByteCount: ULong) : PullStep<Nothing>
        data class Chunk<out M>(
            val meta: M,
            val outcome: TerminalOutputPullOutcome.Chunk,
        ) : PullStep<M>
    }

    private sealed interface FollowPreflight {
        /** Already-fetched valid first slice; delayed collection still re-verifies binding with 8-slot projection and reuses it. */
        data class Ready(
            val chunk: PullStep.Chunk<FollowPullMeta>,
            val identity: PullIdentity,
        ) : FollowPreflight

        /**
         * Preflight hit the follow end-of-stream mismatch condition that must be handled inside the stream.
         * Retains only the initial identity, observed device total N, and original [retryDeadline] when an attempt remains.
         */
        data class MismatchedTerminal(
            val identity: PullIdentity,
            val observedTotal: ULong,
            val retryDeadline: TimeMark?,
        ) : FollowPreflight
    }

    private data class FollowRoundOutcome(
        val outcome: TerminalOutputPullOutcome.Chunk,
        val shouldEmit: Boolean,
        val emittedLifecycle: TerminalLifecycle,
        val throwAfterEmit: Throwable? = null,
        val done: Boolean = false,
        val waitTarget: SealedWaitTarget? = null,
    )

    private suspend fun verifyCaller() {
        currentCoroutineContext()[TerminalCallerVerifier]?.verify?.invoke()
    }

    private suspend fun readPullBefore(ref: ScriptRunRef): PullBefore<Nothing>? {
        val metadata = readMeta(ref, TerminalMetaProjection.PullAuth)
        val registration = visibleRegistration(ref, metadata) ?: return null
        return PullBefore(
            identity = PullIdentity(
                environmentId = registration.environmentId,
                agentId = registration.agentId,
                dispatchTicket = metadata[TicketField].orEmpty(),
            ),
            lifecycle = registration.lifecycle,
        )
    }

    private suspend fun readBoundPullIdentity(ref: ScriptRunRef): BoundPullIdentity? {
        val metadata = readMeta(ref, TerminalMetaProjection.PullAuth)
        var descriptor: EnvironmentDescriptor? = null
        val registration = authorizeTerminalMeta(ref, metadata) { caller, id ->
            descriptor = inventory.bindEnvironment(caller, id)
            descriptor != null
        } ?: return null
        return BoundPullIdentity(
            identity = PullIdentity(
                environmentId = registration.environmentId,
                agentId = registration.agentId,
                dispatchTicket = metadata[TicketField].orEmpty(),
            ),
            lifecycle = registration.lifecycle,
            connectionGeneration = checkNotNull(descriptor).connectionGeneration,
        )
    }

    private suspend fun readSnapshotPullBefore(ref: ScriptRunRef): PullBefore<TerminalRecord>? {
        val metadata = readMeta(ref, TerminalMetaProjection.PullSnapshot)
        val record = visibleRecord(ref, metadata) ?: return null
        return PullBefore(
            identity = PullIdentity(
                environmentId = record.summary.environmentId,
                agentId = record.summary.agentId,
                dispatchTicket = metadata[TicketField].orEmpty(),
            ),
            lifecycle = record.summary.lifecycle,
            meta = record,
        )
    }

    private suspend inline fun <M : Any> readAuthorizedPullMeta(
        ref: ScriptRunRef,
        expected: PullIdentity,
        projection: TerminalMetaProjection,
        bind: (UserContext, EnvironmentId) -> Boolean,
        project: (ParsedTerminalRegistration, Map<String, String>) -> M,
    ): M? {
        val metadata = readMeta(ref, projection)
        val registration = authorizeTerminalMeta(ref, metadata, bind) ?: return null
        if (!expected.matches(registration.environmentId, registration.agentId, metadata[TicketField].orEmpty())) {
            return null
        }
        return project(registration, metadata)
    }

    private suspend fun readAuthorizedFollowMeta(
        ref: ScriptRunRef,
        expected: PullIdentity,
    ): FollowPullMeta? = readAuthorizedPullMeta(
        ref = ref,
        expected = expected,
        projection = TerminalMetaProjection.PullFollow,
        bind = { caller, id -> inventory.canBindEnvironment(caller, id) },
    ) { registration, metadata ->
        FollowPullMeta(
            identity = expected,
            lifecycle = registration.lifecycle,
            sampledTotal = metadata.parseTotalByteCount(),
        )
    }

    private suspend fun readAuthorizedSnapshotMeta(
        ref: ScriptRunRef,
        expected: PullIdentity,
    ): TerminalRecord? {
        var descriptor: EnvironmentDescriptor? = null
        return readAuthorizedPullMeta(
            ref = ref,
            expected = expected,
            projection = TerminalMetaProjection.PullSnapshot,
            bind = { caller, id ->
                descriptor = inventory.bindEnvironment(caller, id)
                descriptor != null
            },
        ) { registration, metadata ->
            val envName = checkNotNull(descriptor).terminalName()
            registration.toRecord(metadata) { envName }
        }
    }

    private suspend fun <M : Any> pullOnce(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        offset: ULong,
        limit: UInt,
        observedTotal: ULong?,
        deadline: TimeMark,
        readBefore: suspend (ScriptRunRef) -> PullBefore<M>?,
        readAfter: suspend (ScriptRunRef, PullIdentity) -> M?,
        expectedIdentity: PullIdentity? = null,
        latestMeta: M? = null,
        retainFailureMeta: Boolean = false,
        requireTerminal: Boolean = false,
        afterLifecycle: ((M) -> TerminalLifecycle)? = null,
    ): PullStep<M> {
        currentCoroutineContext().ensureActive()
        verifyCaller()
        if (remainingPullDuration(deadline) == null) return PullStep.Unavailable(latestMeta)
        val before = try {
            readBefore(ref)
        } catch (closed: TerminalRejected.Closed) {
            if (latestMeta != null) return PullStep.Closed(latestMeta)
            throw closed
        } ?: return PullStep.NotFound(latestMeta)
        currentCoroutineContext().ensureActive()
        if (expectedIdentity != null && !before.identity.matches(expectedIdentity)) {
            return PullStep.NotFound(latestMeta)
        }
        val currentMeta = before.meta ?: latestMeta
        if (remainingPullDuration(deadline) == null) return PullStep.Unavailable(currentMeta)
        if (requireTerminal && before.lifecycle == TerminalLifecycle.Running) {
            return PullStep.Unavailable(currentMeta)
        }
        if (before.identity.dispatchTicket.isBlank()) {
            return if (before.lifecycle == TerminalLifecycle.Running) {
                PullStep.Unavailable(currentMeta)
            } else {
                PullStep.NotRetained(currentMeta)
            }
        }
        val envId = EnvironmentId(before.identity.environmentId)
        val pulled = pullPort.pull(envId, ref, before.identity.dispatchTicket, offset, limit, observedTotal, deadline)
        currentCoroutineContext().ensureActive()
        verifyCaller()
        if (remainingPullDuration(deadline) == null) return PullStep.Unavailable(currentMeta)
        // Even a cursor error can disclose the current output length.
        val after = try {
            readAfter(ref, before.identity)
        } catch (_: TerminalRejected.Closed) {
            return PullStep.Closed(currentMeta)
        } ?: return PullStep.NotFound(currentMeta)
        currentCoroutineContext().ensureActive()
        val failureMeta = if (retainFailureMeta) after else null
        if (remainingPullDuration(deadline) == null) return PullStep.Unavailable(failureMeta)
        if (afterLifecycle != null &&
            before.lifecycle != TerminalLifecycle.Running &&
            afterLifecycle(after) == TerminalLifecycle.Running
        ) {
            return PullStep.Unavailable(failureMeta)
        }
        return when (pulled) {
            TerminalOutputPullOutcome.Busy -> PullStep.Busy(failureMeta)
            TerminalOutputPullOutcome.InvalidCursor -> PullStep.InvalidCursor(failureMeta)
            TerminalOutputPullOutcome.Unavailable -> PullStep.Unavailable(failureMeta)
            TerminalOutputPullOutcome.RetryableUnavailable -> PullStep.RetryableUnavailable(failureMeta)
            is TerminalOutputPullOutcome.OffsetOutOfRange -> PullStep.OffsetOutOfRange(pulled.totalByteCount)
            TerminalOutputPullOutcome.NotRetained ->
                if (before.lifecycle == TerminalLifecycle.Running) {
                    PullStep.Unavailable(failureMeta)
                } else {
                    PullStep.NotRetained(failureMeta)
                }
            is TerminalOutputPullOutcome.Chunk -> {
                if (observedTotal != null && pulled.slice.totalByteCount < observedTotal) {
                    throw TerminalRejected.Local(TerminalReason.INVALID_REQUEST, "Terminal output total regressed.")
                }
                PullStep.Chunk(meta = after, outcome = pulled)
            }
        }
    }

    private fun canEmitTerminal(
        outcome: TerminalOutputPullOutcome.Chunk,
        lifecycle: TerminalLifecycle,
        sampledTotal: ULong,
    ): Boolean = !outcome.sealIncomplete && (
        (lifecycle is TerminalLifecycle.Exited && outcome.sealed && outcome.slice.totalByteCount == sampledTotal) ||
            (lifecycle == TerminalLifecycle.Killed && outcome.sealed)
        )

    private fun PullStep.Chunk<FollowPullMeta>.canEmitTerminal(): Boolean =
        canEmitTerminal(outcome, meta.lifecycle, meta.sampledTotal)

    private fun canRetryTransport(attemptsUsed: Int, deadline: TimeMark): Boolean {
        if (attemptsUsed >= MaxTerminalOutputPullAttempts) return false
        val remaining = remainingPullDuration(deadline) ?: return false
        return remaining > TerminalOutputPullTransportRetryMinRemaining
    }

    private fun canRetryTerminalMismatch(attemptsUsed: Int, deadline: TimeMark): Boolean =
        attemptsUsed < MaxTerminalOutputPullAttempts && remainingPullDuration(deadline) != null

    private suspend fun pullSingleRead(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        offset: ULong,
        limit: UInt,
        readBefore: suspend (ScriptRunRef) -> PullBefore<TerminalRecord>?,
        retainFailureMeta: Boolean,
    ): PullStep<TerminalRecord> {
        val boundedLimit = minOf(limit, MaxTerminalOutputSnapshotBytes)
        val deadline = newTerminalPullDeadline()
        return withPullSliceTimeout(deadline) {
            pullSingleReadLoop(
                pullPort = pullPort,
                ref = ref,
                offset = offset,
                boundedLimit = boundedLimit,
                deadline = deadline,
                readBefore = readBefore,
                retainFailureMeta = retainFailureMeta,
            )
        } ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
    }

    private suspend fun pullSingleReadLoop(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        offset: ULong,
        boundedLimit: UInt,
        deadline: TimeMark,
        readBefore: suspend (ScriptRunRef) -> PullBefore<TerminalRecord>?,
        retainFailureMeta: Boolean,
    ): PullStep<TerminalRecord> {
        var attemptsUsed = 0
        var expectedIdentity: PullIdentity? = null
        var attemptIdentity: PullIdentity? = null
        var latestMeta: TerminalRecord? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = pullOnce(
                pullPort = pullPort,
                ref = ref,
                offset = offset,
                limit = boundedLimit,
                observedTotal = null,
                deadline = deadline,
                readBefore = { targetRef ->
                    readBefore(targetRef)?.also {
                        if (expectedIdentity == null) attemptIdentity = it.identity
                    }
                },
                readAfter = ::readAuthorizedSnapshotMeta,
                expectedIdentity = expectedIdentity,
                latestMeta = latestMeta,
                retainFailureMeta = retainFailureMeta,
            )
            attemptsUsed++
            if (step is PullStep.RetryableUnavailable) {
                if (canRetryTransport(attemptsUsed, deadline)) {
                    if (expectedIdentity == null) expectedIdentity = checkNotNull(attemptIdentity)
                    if (retainFailureMeta) latestMeta = step.meta
                    continue
                }
                return PullStep.Unavailable(if (retainFailureMeta) step.meta else null)
            }
            if (step is PullStep.Chunk && !step.outcome.sealIncomplete) {
                val record = step.meta
                val lifecycle = record.summary.lifecycle
                if (lifecycle != TerminalLifecycle.Running &&
                    !canEmitTerminal(step.outcome, lifecycle, record.totalByteCount)
                ) {
                    if (canRetryTerminalMismatch(attemptsUsed, deadline)) {
                        if (expectedIdentity == null) expectedIdentity = checkNotNull(attemptIdentity)
                        if (retainFailureMeta) latestMeta = record
                        continue
                    }
                    return PullStep.Unavailable(if (retainFailureMeta) record else null)
                }
            }
            return step
        }
    }

    private suspend fun awaitSealedFollowChange(
        ref: ScriptRunRef,
        expected: PullIdentity,
        expectedGeneration: ConnectionGeneration,
    ): SealedWaitReason = bus.withSubscription(channel(ref)) { wakeups ->
        awaitSealedFollowChangeLoop(ref, expected, expectedGeneration, wakeups)
    }

    private suspend fun awaitSealedFollowChangeLoop(
        ref: ScriptRunRef,
        expected: PullIdentity,
        expectedGeneration: ConnectionGeneration,
        wakeups: ReceiveChannel<RedisPubSubEvent>,
    ): SealedWaitReason {
        while (true) {
            // Subscribe before rechecking metadata so a transition before wait cannot be missed.
            currentCoroutineContext().ensureActive()
            verifyCaller()
            val current = readBoundPullIdentity(ref)
            if (current == null || !current.identity.matches(expected)) {
                throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
            }
            if (current.lifecycle != TerminalLifecycle.Running) {
                return SealedWaitReason.Terminated
            }
            val liveGeneration = current.connectionGeneration
                ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
            if (liveGeneration != expectedGeneration) {
                return SealedWaitReason.GenerationChanged
            }
            val signal = withTimeoutOrNull(TerminalOutputPullWaitMillis.milliseconds) {
                wakeups.receiveCatching()
            }
            if (signal?.isClosed == true) throw signal.exceptionOrNull() ?: TerminalRejected.Closed()
            while (true) {
                val extra = wakeups.tryReceive()
                if (extra.isClosed) throw extra.exceptionOrNull() ?: TerminalRejected.Closed()
                if (!extra.isSuccess) break
            }
        }
    }

    private suspend fun awaitSealedEnd(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        target: SealedWaitTarget,
        cursor: ULong,
    ): EnvironmentTerminalOutputFrame {
        var generation = target.generation
        while (true) {
            val waitReason = awaitSealedFollowChange(ref, target.identity, generation)
            val deadline = newTerminalPullDeadline()
            val step = withPullSliceTimeout(deadline) {
                pullOnce(
                    pullPort = pullPort,
                    ref = ref,
                    offset = cursor,
                    limit = 0u,
                    observedTotal = cursor,
                    deadline = deadline,
                    readBefore = ::readPullBefore,
                    readAfter = ::readAuthorizedFollowMeta,
                    expectedIdentity = target.identity,
                    retainFailureMeta = false,
                    requireTerminal = waitReason == SealedWaitReason.Terminated,
                    afterLifecycle = { it.lifecycle },
                )
            } ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
            val rechecked = step.toChunkOrThrow()
            if (rechecked.outcome.sealIncomplete) {
                throw TerminalRejected.Local(TerminalReason.OUTPUT_INCOMPLETE, "Terminal output ended incompletely.")
            }
            val exactSealedEnd = rechecked.outcome.sealed &&
                rechecked.outcome.slice.offset == cursor &&
                rechecked.outcome.slice.nextOffset == cursor &&
                rechecked.outcome.slice.totalByteCount == cursor
            if (!exactSealedEnd) {
                throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
            }
            if (rechecked.meta.lifecycle == TerminalLifecycle.Running) {
                generation = rechecked.outcome.generation
                continue
            }
            if (!rechecked.canEmitTerminal()) {
                throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
            }
            return EnvironmentTerminalOutputFrame(ref, rechecked.meta.lifecycle, rechecked.outcome.slice)
        }
    }

    private fun <M> PullStep<M>.toChunkOrThrow(): PullStep.Chunk<M> = when (this) {
        is PullStep.NotFound -> throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
        is PullStep.Closed -> throw TerminalRejected.Closed()
        is PullStep.NotRetained -> throw TerminalRejected.Local(TerminalReason.OUTPUT_NOT_RETAINED)
        is PullStep.OffsetOutOfRange -> throw TerminalRejected.Local(TerminalReason.OFFSET_OUT_OF_RANGE)
        is PullStep.Busy -> throw TerminalRejected.Local(TerminalReason.BUSY)
        is PullStep.InvalidCursor -> throw TerminalRejected.Local(TerminalReason.INVALID_REQUEST)
        is PullStep.Unavailable,
        is PullStep.RetryableUnavailable,
        -> throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
        is PullStep.Chunk -> this
    }

    private fun requirePullPort(): TerminalOutputPullPort =
        outputPullPort ?: throw TerminalRejected.Local(
            TerminalReason.UNAVAILABLE,
            "Terminal output pull is unavailable.",
        )

    private fun PullStep.Chunk<TerminalRecord>.toReadChunk(): TerminalReadResult.Chunk = TerminalReadResult.Chunk(
        record = meta.copy(totalByteCount = outcome.slice.totalByteCount),
        slice = outcome.slice,
        incomplete = outcome.sealIncomplete,
    )

    private fun isFollowMismatchedTerminal(step: PullStep.Chunk<FollowPullMeta>, atEnd: Boolean): Boolean =
        !step.outcome.sealIncomplete && atEnd && step.meta.lifecycle != TerminalLifecycle.Running && !step.canEmitTerminal()

    private fun classifyFollowChunk(
        step: PullStep.Chunk<FollowPullMeta>,
        cursor: ULong,
        initialEmitted: Boolean,
    ): FollowRoundOutcome {
        val meta = step.meta
        val outcome = step.outcome
        val slice = outcome.slice
        val advanced = slice.nextOffset > cursor
        val atEnd = slice.nextOffset >= slice.totalByteCount
        val terminalEligible = step.canEmitTerminal() && atEnd
        if (outcome.sealIncomplete && atEnd) {
            return FollowRoundOutcome(
                outcome = outcome,
                shouldEmit = advanced,
                emittedLifecycle = TerminalLifecycle.Running,
                throwAfterEmit = TerminalRejected.Local(
                    TerminalReason.OUTPUT_INCOMPLETE,
                    "Terminal output ended incompletely.",
                ),
            )
        }
        val emittedLifecycle = if (terminalEligible) meta.lifecycle else TerminalLifecycle.Running
        val waitTarget = if (!terminalEligible &&
            outcome.sealed &&
            !outcome.sealIncomplete &&
            meta.lifecycle == TerminalLifecycle.Running &&
            atEnd &&
            slice.nextOffset == slice.totalByteCount
        ) {
            SealedWaitTarget(meta.identity, outcome.generation)
        } else {
            null
        }
        return FollowRoundOutcome(
            outcome = outcome,
            shouldEmit = !initialEmitted || advanced || terminalEligible,
            emittedLifecycle = emittedLifecycle,
            done = terminalEligible,
            waitTarget = waitTarget,
        )
    }

    private suspend fun resolveFollowSliceWithRetry(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        cursor: ULong,
        initialObservedTotal: ULong?,
        initialEmitted: Boolean,
        deadline: TimeMark,
        initialIdentity: PullIdentity?,
        initialAttempts: Int,
    ): FollowRoundOutcome {
        var attemptsUsed = initialAttempts
        var identity = initialIdentity
        var attemptIdentity: PullIdentity? = null
        var observedTotal = initialObservedTotal
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = pullOnce(
                pullPort = pullPort,
                ref = ref,
                offset = cursor,
                limit = TerminalOutputFollowChunkBytes,
                observedTotal = observedTotal,
                deadline = deadline,
                readBefore = { targetRef ->
                    readPullBefore(targetRef)?.also {
                        if (identity == null) attemptIdentity = it.identity
                    }
                },
                readAfter = ::readAuthorizedFollowMeta,
                expectedIdentity = identity,
                retainFailureMeta = false,
            )
            attemptsUsed++
            when (step) {
                is PullStep.RetryableUnavailable -> {
                    if (canRetryTransport(attemptsUsed, deadline)) {
                        if (identity == null) identity = checkNotNull(attemptIdentity)
                        continue
                    }
                    throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                }
                is PullStep.Chunk -> {
                    if (identity == null) {
                        identity = step.meta.identity
                    }
                    val atEnd = step.outcome.slice.nextOffset >= step.outcome.slice.totalByteCount
                    if (isFollowMismatchedTerminal(step, atEnd)) {
                        if (canRetryTerminalMismatch(attemptsUsed, deadline)) {
                            observedTotal = step.outcome.slice.totalByteCount
                            continue
                        }
                        throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                    }
                    return classifyFollowChunk(step, cursor, initialEmitted)
                }
                else -> step.toChunkOrThrow()
            }
        }
    }

    override suspend fun readOutput(ref: ScriptRunRef, offset: ULong, limit: UInt): TerminalReadResult =
        when (val step = pullSingleRead(
            pullPort = requirePullPort(),
            ref = ref,
            offset = offset,
            limit = limit,
            readBefore = ::readPullBefore,
            retainFailureMeta = false,
        )) {
            is PullStep.NotFound -> TerminalReadResult.NotFound
            is PullStep.NotRetained -> TerminalReadResult.NotRetained
            is PullStep.OffsetOutOfRange -> TerminalReadResult.OffsetOutOfRange(step.totalByteCount)
            is PullStep.Busy -> throw TerminalRejected.Local(TerminalReason.BUSY)
            is PullStep.InvalidCursor -> throw TerminalRejected.Local(TerminalReason.INVALID_REQUEST)
            is PullStep.Unavailable,
            is PullStep.RetryableUnavailable,
            -> throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
            is PullStep.Closed -> throw TerminalRejected.Closed()
            is PullStep.Chunk -> step.toReadChunk()
        }

    override suspend fun readOutputSnapshot(ref: ScriptRunRef): TerminalOutputSnapshot =
        when (val step = pullSingleRead(
            pullPort = requirePullPort(),
            ref = ref,
            offset = 0uL,
            limit = UInt.MAX_VALUE,
            readBefore = ::readSnapshotPullBefore,
            retainFailureMeta = true,
        )) {
            is PullStep.NotFound -> {
                val prior = step.meta
                if (prior == null) {
                    TerminalReadResult.NotFound
                } else {
                    requireAccess(prior.summary)
                    TerminalOutputReadFailed(prior, TerminalOutputReadFailure.NotFound)
                }
            }
            is PullStep.Closed -> {
                val prior = checkNotNull(step.meta)
                requireAccess(prior.summary)
                TerminalOutputReadFailed(prior, TerminalOutputReadFailure.Closed)
            }
            is PullStep.NotRetained -> TerminalOutputReadFailed(checkNotNull(step.meta), TerminalOutputReadFailure.NotRetained)
            is PullStep.Busy -> TerminalOutputReadFailed(checkNotNull(step.meta), TerminalOutputReadFailure.Busy)
            is PullStep.InvalidCursor -> TerminalOutputReadFailed(checkNotNull(step.meta), TerminalOutputReadFailure.InvalidCursor)
            is PullStep.Unavailable -> TerminalOutputReadFailed(checkNotNull(step.meta), TerminalOutputReadFailure.Unavailable)
            is PullStep.RetryableUnavailable -> TerminalOutputReadFailed(checkNotNull(step.meta), TerminalOutputReadFailure.Unavailable)
            is PullStep.OffsetOutOfRange -> TerminalReadResult.OffsetOutOfRange(step.totalByteCount)
            is PullStep.Chunk -> step.toReadChunk()
        }

    override suspend fun openFollowOutput(ref: ScriptRunRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> {
        val pullPort = requirePullPort()
        val deadline = newTerminalPullDeadline()
        val preflight: FollowPreflight = withPullSliceTimeout(deadline) {
            openFollowPreflightLoop(pullPort, ref, offset, deadline)
        } ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
        return pullFollowFlow(pullPort, ref, offset, preflight)
    }

    private suspend fun openFollowPreflightLoop(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        offset: ULong,
        deadline: TimeMark,
    ): FollowPreflight {
        var attemptsUsed = 0
        var identity: PullIdentity? = null
        var attemptIdentity: PullIdentity? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = pullOnce(
                pullPort = pullPort,
                ref = ref,
                offset = offset,
                limit = TerminalOutputFollowChunkBytes,
                observedTotal = null,
                deadline = deadline,
                readBefore = { targetRef ->
                    readPullBefore(targetRef)?.also {
                        if (identity == null) attemptIdentity = it.identity
                    }
                },
                readAfter = ::readAuthorizedFollowMeta,
                expectedIdentity = identity,
                retainFailureMeta = false,
            )
            attemptsUsed++
            when (step) {
                is PullStep.RetryableUnavailable -> {
                    if (canRetryTransport(attemptsUsed, deadline)) {
                        if (identity == null) identity = checkNotNull(attemptIdentity)
                        continue
                    }
                    throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                }
                is PullStep.Chunk -> {
                    val resolvedIdentity = identity ?: step.meta.identity
                    val slice = step.outcome.slice
                    val atEnd = slice.nextOffset >= slice.totalByteCount
                    if (step.outcome.sealIncomplete && atEnd && slice.nextOffset == offset) {
                        throw TerminalRejected.Local(TerminalReason.OUTPUT_INCOMPLETE, "Terminal output ended incompletely.")
                    }
                    return if (isFollowMismatchedTerminal(step, atEnd)) {
                        // Keep stream-level mismatch failure inside the flow so CLI emits its cursor before failing.
                        FollowPreflight.MismatchedTerminal(
                            identity = resolvedIdentity,
                            observedTotal = slice.totalByteCount,
                            retryDeadline = if (canRetryTerminalMismatch(attemptsUsed, deadline)) deadline else null,
                        )
                    } else {
                        FollowPreflight.Ready(chunk = step, identity = resolvedIdentity)
                    }
                }
                else -> step.toChunkOrThrow()
            }
        }
    }

    override fun followOutput(ref: ScriptRunRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> =
        pullFollowFlow(requirePullPort(), ref, offset, preflight = null)

    private fun pullFollowFlow(
        pullPort: TerminalOutputPullPort,
        ref: ScriptRunRef,
        offset: ULong,
        preflight: FollowPreflight?,
    ): Flow<EnvironmentTerminalOutputFrame> = flow {
        var cursor = offset
        var observedTotal: ULong? = null
        var initialEmitted = false
        var pending = preflight
        while (true) {
            val round = pending
            pending = null
            val outcome = when (round) {
                is FollowPreflight.Ready -> {
                    // Collection can start well after preflight, including on a resumed CLI stream.
                    currentCoroutineContext().ensureActive()
                    verifyCaller()
                    val current = readPullBefore(ref)
                    if (current == null || !current.identity.matches(round.identity)) {
                        throw TerminalRejected.Local(TerminalReason.SHELL_NOT_REGISTERED)
                    }
                    classifyFollowChunk(round.chunk, cursor, initialEmitted)
                }
                is FollowPreflight.MismatchedTerminal -> {
                    currentCoroutineContext().ensureActive()
                    val retryDeadline = round.retryDeadline
                        ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                    if (remainingPullDuration(retryDeadline) == null) {
                        throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                    }
                    withPullSliceTimeout(retryDeadline) {
                        resolveFollowSliceWithRetry(
                            pullPort = pullPort,
                            ref = ref,
                            cursor = cursor,
                            initialObservedTotal = round.observedTotal,
                            initialEmitted = initialEmitted,
                            deadline = retryDeadline,
                            initialIdentity = round.identity,
                            initialAttempts = 1,
                        )
                    } ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                }
                null -> {
                    val deadline = newTerminalPullDeadline()
                    withPullSliceTimeout(deadline) {
                        resolveFollowSliceWithRetry(
                            pullPort = pullPort,
                            ref = ref,
                            cursor = cursor,
                            initialObservedTotal = observedTotal,
                            initialEmitted = initialEmitted,
                            deadline = deadline,
                            initialIdentity = null,
                            initialAttempts = 0,
                        )
                    } ?: throw TerminalRejected.Local(TerminalReason.UNAVAILABLE)
                }
            }
            val slice = outcome.outcome.slice
            // Downstream emission, backpressure, and post-seal metadata waits run outside the slice deadline.
            if (outcome.shouldEmit) {
                emit(EnvironmentTerminalOutputFrame(ref, outcome.emittedLifecycle, slice))
                initialEmitted = true
                cursor = slice.nextOffset
            }
            observedTotal = slice.totalByteCount
            outcome.throwAfterEmit?.let { throw it }
            if (outcome.done) return@flow
            outcome.waitTarget?.let { target ->
                if (cursor == slice.totalByteCount) {
                    emit(awaitSealedEnd(pullPort, ref, target, cursor))
                    return@flow
                }
            }
        }
    }

    private fun waitForRemainingExpiry(remainingMs: Long): Long =
        (remainingMs + ExpiryWakeupSlackMs)
            .coerceIn(MinExpiryWakeupMs, TerminalKeepalive.inWholeMilliseconds)

    /** Subscribe before the first read so an exit between admission and collection cannot be missed. */
    override fun observe(ref: ScriptRunRef): Flow<EnvironmentTerminalSummary?> = flow {
        bus.withSubscription(channel(ref)) { wakeups ->
            while (true) {
                val summary = get(ref)
                emit(summary)
                if (summary == null || summary.lifecycle != TerminalLifecycle.Running) return@withSubscription
                // Recheck even on a quiet channel: Redis expiry does not publish a terminal update.
                val next = withTimeoutOrNull(TerminalKeepalive) { wakeups.receiveCatching() }
                if (next?.isClosed == true) throw next.exceptionOrNull() ?: TerminalRejected.Closed()
                while (wakeups.tryReceive().isSuccess) { /* coalesce */ }
            }
        }
    }.distinctUntilChanged()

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
            local function publishChanges(prefix, envId)
                if envId ~= '' then redis.call('PUBLISH', prefix .. 'env:' .. envId, '1') end
            end
        """.trimIndent()

        private val LUA_JSON_HELPERS = """
            local function isPresent(v)
                return v ~= nil and v ~= cjson.null and v ~= ''
            end
            local function decodeProvenance(raw)
                if not raw then return nil end
                local ok, decoded = pcall(cjson.decode, raw)
                if not ok or type(decoded) ~= 'table' then return nil end
                return decoded
            end
            local function buildOutboxPayload(ref, metaKey, p, finalStatus, finalExitCode)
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
                local okPay, payload = pcall(cjson.encode, {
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
                if not okPay then return nil, nil end
                local terminatedJson = nil
                if p and p.ticketState == 'dispatching' then
                    local nextProv = {}
                    for k, v in pairs(p) do nextProv[k] = v end
                    nextProv.ticketState = 'terminated'
                    nextProv.exitPayload = payload
                    local okProv, encodedProv = pcall(cjson.encode, nextProv)
                    if not okProv then return nil, nil end
                    terminatedJson = encodedProv
                end
                return payload, terminatedJson
            end
        """.trimIndent()

        private val LUA_DUE_PAGE_HELPERS = """
            local function readDuePage(key, rank, nowMs, limit)
                local raw = redis.call('ZRANGE', key, rank, rank + limit - 1, 'WITHSCORES')
                local due = {}
                for i = 1, #raw, 2 do
                    local score = tonumber(raw[i + 1])
                    if not score or score > nowMs then break end
                    due[#due + 1] = raw[i]
                end
                return due
            end
        """.trimIndent()

        private val LUA_CLAIM_DISPATCH_TICKET = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = resolveNowMs(ARGV[16])
            if ARGV[15] ~= '' and nowMs >= tonumber(ARGV[15]) then return {-4, '', ''} end
            local ttlMs = ARGV[10] ~= '' and math.floor(tonumber(ARGV[10])) or nil
            if ttlMs ~= nil and ttlMs <= 0 then return {-4, '', ''} end
            if redis.call('EXISTS', KEYS[4]) == 1 then return {-1, '', ''} end
            if redis.call('HGET', KEYS[3], ARGV[1]) then return {-2, '', ''} end
            if redis.call('HEXISTS', KEYS[7], ARGV[1]) == 1 then return {-2, '', ''} end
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
                caller = ARGV[17],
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
            redis.call('ZADD', KEYS[5], leaseExpireAt, ARGV[1])
            if hardDeadline ~= nil then
                redis.call('ZADD', KEYS[6], hardDeadline, ARGV[1])
            end
            redis.call('HSET', KEYS[3], ARGV[1], prov)
            redis.call('HSET', KEYS[1],
                'ref', ARGV[1], 'dispatchTicket', ARGV[2],
                'environmentId', ARGV[3],
                'agentId', ARGV[4], 'rootAgentId', ARGV[5],
                'name', ARGV[6], 'command', ARGV[7],
                'cwd', ARGV[8], 'shell', ARGV[9],
                'status', 'running', 'exitCode', '',
                'totalByteCount', 0,
                'createdAtMs', nowStr, 'updatedAtMs', nowStr,
                'expiresAtMs', leaseExpireStr, 'hardDeadlineMs', hardDeadlineStr,
                'notifyOnExit', ARGV[12])
            redis.call('PEXPIRE', KEYS[1], activeLeaseMs)
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', nowMs - paddingMs)
            redis.call('ZADD', KEYS[2], leaseExpireAt, ARGV[1])
            if redis.call('PTTL', KEYS[2]) < keyTtl then redis.call('PEXPIRE', KEYS[2], keyTtl) end
            publishChanges(ARGV[13], ARGV[3])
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
            local p = decodeProvenance(rawProv)
            if not p then return -1 end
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
            local envId = (type(p.environmentId) == 'string' and p.environmentId ~= '') and p.environmentId
                or (redis.call('HGET', KEYS[3], 'environmentId') or '')
            if envId == '' then return -1 end
            redis.call('SET', KEYS[2], ARGV[2], 'PX', frozenTtl)
            redis.call('HDEL', KEYS[1], ARGV[1])
            local removed = redis.call('DEL', KEYS[3])
            if envId ~= '' then removed = removed + redis.call('ZREM', ARGV[6] .. envId .. ':terminals', ARGV[1]) end
            redis.call('ZREM', KEYS[4], ARGV[1])
            redis.call('ZREM', KEYS[5], ARGV[1])
            if removed > 0 then
                redis.call('PUBLISH', ARGV[4], 'removed')
                publishChanges(ARGV[5], envId)
            end
            return 1
            """.trimIndent(),
        )

        private val LUA_INSPECT_DISPATCH_TICKET = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + """
            if ARGV[1] == '' or ARGV[2] == '' then return -1 end
            local frozen = redis.call('GET', KEYS[2])
            local rawProv = redis.call('HGET', KEYS[1], ARGV[1])
            if frozen ~= false and frozen ~= nil then
                if rawProv then return -1 end
                if frozen == '' then return -1 end
                if frozen == ARGV[2] then return 1 end
                return 0
            end
            if not rawProv then return 4 end
            local p = decodeProvenance(rawProv)
            if not p or type(p.dispatchTicket) ~= 'string' or p.dispatchTicket == '' or type(p.ticketState) ~= 'string' then
                return -1
            end
            if p.ticketState ~= 'frozen'
                and p.ticketState ~= 'dispatching'
                and p.ticketState ~= 'terminated'
                and p.ticketState ~= 'reserved' then
                return -1
            end
            if p.dispatchTicket ~= ARGV[2] then return 0 end
            if p.ticketState == 'frozen' then return 1 end
            if p.ticketState == 'dispatching' then return 2 end
            if p.ticketState == 'terminated' then return 3 end
            if p.ticketState == 'reserved' then return 4 end
            return -1
            """.trimIndent(),
        )

        private val LUA_ROLLBACK = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            if redis.call('HEXISTS', KEYS[7], ARGV[1]) == 1 then return 0 end
            if redis.call('HGET', KEYS[1], 'environmentId') ~= ARGV[3] then return 0 end
            if redis.call('HGET', KEYS[1], 'agentId') ~= ARGV[4] then return 0 end
            if ARGV[6] ~= '' then
                local raw = redis.call('HGET', KEYS[5], ARGV[1])
                if not raw then return 0 end
                local p = decodeProvenance(raw)
                if not p then return 0 end
                if p.dispatchTicket ~= ARGV[6] or (p.ticketState ~= 'dispatching' and p.ticketState ~= 'reserved') then
                    return 0
                end
                redis.call('SET', KEYS[6], ARGV[6], 'PX', math.floor(tonumber(ARGV[7])))
            end
            redis.call('HDEL', KEYS[5], ARGV[1])
            local removed = redis.call('DEL', KEYS[1])
            removed = removed + redis.call('ZREM', KEYS[2], ARGV[1])
            redis.call('ZREM', KEYS[3], ARGV[1])
            redis.call('ZREM', KEYS[4], ARGV[1])
            if removed > 0 then
                redis.call('PUBLISH', ARGV[5], 'removed')
                publishChanges(ARGV[2], ARGV[3])
            end
            return 1
            """.trimIndent(),
        )

        private val LUA_REPORT = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local ticket = ARGV[11]
            if ticket == '' then return {403, 0} end
            local row = redis.call('HMGET', KEYS[1], 'status', 'environmentId', 'totalByteCount',
                'ref', 'dispatchTicket', 'exitCode', 'expiresAtMs', 'hardDeadlineMs')
            local status, envId, total = row[1], row[2], row[3]
            if not status then return {410, 0} end
            if envId ~= ARGV[2] or row[4] ~= ARGV[1] or row[5] ~= ticket then return {403, 0} end
            local nowMs = resolveNowMs(ARGV[5])
            if not row[7] or nowMs >= tonumber(row[7]) then return {410, 0} end
            -- RESP integers and Lua numbers cannot carry every ULong. Both operands are canonical decimals.
            if not total or not (total == '0' or total:match('^[1-9][0-9]*$')) or #total > 20
                or (#total == 20 and total > '18446744073709551615') then return {409, 0} end
            if status == 'killed' then return {410, 0} end
            if status == 'exited' then
                -- PG ACK can already have removed provenance. The retained meta still pins this exact exit.
                if ARGV[4] == '' or ARGV[4] ~= row[6] or ARGV[3] ~= total then
                    return {409, 0}
                end
                return {200, 0}
            end
            local raw = redis.call('HGET', KEYS[6], ARGV[1])
            if not raw then return {410, 0} end
            local p = decodeProvenance(raw)
            if not p or type(p.ticketState) ~= 'string' then return {409, 0} end
            if p.ticketState ~= 'dispatching' then return {410, 0} end
            if p.dispatchTicket ~= ticket or p.environmentId ~= envId or p.version ~= 2 then return {403, 0} end
            local lease = redis.call('ZSCORE', KEYS[3], ARGV[1])
            if status ~= 'running' or not lease or tonumber(lease) <= nowMs then return {410, 0} end
            if redis.call('HEXISTS', KEYS[5], ARGV[1]) == 1 then return {409, 0} end
            local nowStr = formatInt(nowMs)
            local activeLeaseMs = math.floor(tonumber(ARGV[6]))
            local retentionMs = math.floor(tonumber(ARGV[7]))
            local paddingMs = math.floor(tonumber(ARGV[10]))
            local function retain(expireAtMs, ttlMs)
                redis.call('PEXPIRE', KEYS[1], ttlMs)
                local keyTtl = ttlMs + paddingMs
                redis.call('ZADD', KEYS[2], expireAtMs, ARGV[1])
                if redis.call('PTTL', KEYS[2]) < keyTtl then redis.call('PEXPIRE', KEYS[2], keyTtl) end
            end
            local function terminate(finalStatus, finalExitCode, newTotal)
                local expireAt = nowMs + retentionMs
                local payload, termJson = buildOutboxPayload(ARGV[1], KEYS[1], p, finalStatus, finalExitCode)
                if not payload or not termJson then return false end
                if redis.call('HSETNX', KEYS[5], ARGV[1], payload) ~= 1 then return false end
                redis.call('HSET', KEYS[6], ARGV[1], termJson)
                if newTotal ~= nil then redis.call('HSET', KEYS[1], 'totalByteCount', newTotal) end
                redis.call('HSET', KEYS[1], 'status', finalStatus, 'exitCode', finalExitCode and ARGV[4] or '',
                    'updatedAtMs', nowStr, 'expiresAtMs', formatInt(expireAt))
                retain(expireAt, retentionMs)
                redis.call('ZREM', KEYS[3], ARGV[1])
                redis.call('ZREM', KEYS[4], ARGV[1])
                redis.call('PUBLISH', ARGV[8], finalStatus)
                publishChanges(ARGV[9], envId)
                return true
            end
            local hardDeadline = tonumber(row[8])
            if hardDeadline and nowMs >= hardDeadline then
                if not terminate('killed', nil, nil) then return {409, 0} end
                return {410, 1}
            end
            local sample = ARGV[3]
            if #sample < #total or (#sample == #total and sample < total) then
                -- An overtaken heartbeat does not extend the lease. A smaller final N is inconsistent.
                return {ARGV[4] == '' and 200 or 409, 0}
            end
            local updatedTotal = sample ~= total and sample or nil
            if ARGV[4] ~= '' then
                if not terminate('exited', tonumber(ARGV[4]), updatedTotal) then return {409, 0} end
                return {200, 1}
            else
                if updatedTotal ~= nil then redis.call('HSET', KEYS[1], 'totalByteCount', updatedTotal) end
                local leaseExpireAt = nowMs + activeLeaseMs
                redis.call('HSET', KEYS[1], 'updatedAtMs', nowStr, 'expiresAtMs', formatInt(leaseExpireAt))
                retain(leaseExpireAt, activeLeaseMs)
                redis.call('ZADD', KEYS[3], leaseExpireAt, ARGV[1])
                return {200, 0}
            end
            """.trimIndent(),
        )

        // Use one bounded transition for both explicit kills and the deadline sweep. Only winners
        // return routing identities; a stale index member cannot revive a missing terminal.
        private val LUA_KILL = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + LUA_DUE_PAGE_HELPERS + "\n" + """
            local nowMs = resolveNowMs(ARGV[2])
            local nowStr = formatInt(nowMs)
            local retentionMs = math.floor(tonumber(ARGV[3]))
            local prefix = ARGV[4]
            local expireAt = nowMs + retentionMs
            local expireAtStr = formatInt(expireAt)
            local keyTtl = retentionMs + math.floor(tonumber(ARGV[5]))
            local explicit = ARGV[1] ~= ''
            local limit = math.floor(tonumber(ARGV[6]))
            local rank = explicit and 0 or math.floor(tonumber(ARGV[9] or '0'))
            if rank < 0 then rank = 0 end
            local refs = explicit and {ARGV[1]} or readDuePage(KEYS[2], rank, nowMs, limit)
            local function retain(key, ref)
                redis.call('ZADD', key, expireAt, ref)
                if redis.call('PTTL', key) < keyTtl then redis.call('PEXPIRE', key, keyTtl) end
            end
            local killed = {}
            local skipped = 0
            for _, ref in ipairs(refs) do
                local meta = prefix .. ':meta:' .. ref
                local row = redis.call('HMGET', meta, 'status', 'environmentId', 'hardDeadlineMs')
                local envId, deadline = row[2], tonumber(row[3])
                local raw = redis.call('HGET', KEYS[4], ref)
                local provenance = decodeProvenance(raw)
                local badProv = (raw ~= false and raw ~= nil) and (not provenance or type(provenance.ticketState) ~= 'string')
                if explicit then
                    local owner = ARGV[8] ~= '' and tonumber(ARGV[8]) or cjson.null
                    local targetMatches = (envId == ARGV[7]
                        and redis.call('HGET', meta, 'agentId') == ARGV[8]
                        and redis.call('HGET', meta, 'ref') == ref)
                    if not targetMatches then return {} end
                    if row[1] ~= 'running' then return {} end
                    if not raw then return {} end
                    if badProv then return {'$KillConflictMarkerText'} end
                    if provenance.environmentId ~= envId or provenance.ownerAgentId ~= owner then return {} end
                    if provenance.ticketState ~= 'dispatching' then return {} end
                    if provenance.caller ~= nil and provenance.caller ~= cjson.null and type(provenance.caller) ~= 'string' then
                        return {'$KillConflictMarkerText'}
                    end
                    if redis.call('HEXISTS', KEYS[3], ref) == 1 then return {'$KillConflictMarkerText'} end
                    local payload, termJson = buildOutboxPayload(ref, meta, provenance, 'killed', nil)
                    if not payload or not termJson then return {'$KillConflictMarkerText'} end
                    if redis.call('HSETNX', KEYS[3], ref, payload) ~= 1 then return {'$KillConflictMarkerText'} end
                    redis.call('HSET', KEYS[4], ref, termJson)
                    redis.call('HSET', meta, 'status', 'killed', 'exitCode', '',
                        'updatedAtMs', nowStr, 'expiresAtMs', expireAtStr)
                    redis.call('PEXPIRE', meta, retentionMs)
                    retain(prefix .. ':env:' .. envId .. ':terminals', ref)
                    redis.call('ZREM', KEYS[1], ref)
                    redis.call('ZREM', KEYS[2], ref)
                    redis.call('PUBLISH', prefix .. ':ch:' .. ref, 'killed')
                    publishChanges(prefix .. ':changes:', envId)
                    table.insert(killed, ref)
                    table.insert(killed, envId)
                    table.insert(killed, provenance.caller or '')
                elseif row[1] ~= 'running' or not envId or not raw or (not badProv and provenance.ticketState ~= 'dispatching')
                    or not deadline then
                    redis.call('ZREM', KEYS[2], ref)
                elseif deadline > nowMs then
                    redis.call('ZADD', KEYS[2], deadline, ref)
                elseif badProv
                    or (provenance.caller ~= nil and provenance.caller ~= cjson.null and type(provenance.caller) ~= 'string')
                    or redis.call('HEXISTS', KEYS[3], ref) == 1 then
                    skipped = skipped + 1
                else
                    local payload, termJson = buildOutboxPayload(ref, meta, provenance, 'killed', nil)
                    if not payload or not termJson or redis.call('HSETNX', KEYS[3], ref, payload) ~= 1 then
                        skipped = skipped + 1
                    else
                        redis.call('HSET', KEYS[4], ref, termJson)
                        redis.call('HSET', meta, 'status', 'killed', 'exitCode', '',
                            'updatedAtMs', nowStr, 'expiresAtMs', expireAtStr)
                        redis.call('PEXPIRE', meta, retentionMs)
                        retain(prefix .. ':env:' .. envId .. ':terminals', ref)
                        redis.call('ZREM', KEYS[1], ref)
                        redis.call('ZREM', KEYS[2], ref)
                        redis.call('PUBLISH', prefix .. ':ch:' .. ref, 'killed')
                        publishChanges(prefix .. ':changes:', envId)
                        table.insert(killed, ref)
                        table.insert(killed, envId)
                        table.insert(killed, provenance.caller or '')
                    end
                end
            end
            if explicit then return killed end
            local nextRank = (#refs < limit) and 0 or (rank + skipped)
            table.insert(killed, 1, formatInt(nextRank))
            return killed
            """.trimIndent(),
        )

        private val LUA_DISABLE_NOTIFY = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + """
            if redis.call('HGET', KEYS[1], 'environmentId') ~= ARGV[2] then return 0 end
            local changed = 0
            if redis.call('HGET', KEYS[1], 'status') == 'running' then
                redis.call('HSET', KEYS[1], 'notifyOnExit', '0')
                changed = 1
            end
            local rawProv = redis.call('HGET', KEYS[2], ARGV[1])
            if rawProv then
                local p = decodeProvenance(rawProv)
                if p and p.ticketState ~= 'terminated' and p.notifyOnExit == true then
                    p.notifyOnExit = false
                    redis.call('HSET', KEYS[2], ARGV[1], cjson.encode(p))
                    changed = 1
                end
            end
            return changed
            """.trimIndent(),
        )

        private val LUA_SCAN_EXPIRED_LEASES = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_DUE_PAGE_HELPERS + "\n" + """
            local nowMs = resolveNowMs(ARGV[1])
            local limit = math.floor(tonumber(ARGV[2]))
            local rank = math.floor(tonumber(ARGV[3] or '0'))
            if rank < 0 then rank = 0 end
            return readDuePage(KEYS[1], rank, nowMs, limit)
            """.trimIndent(),
        )

        private val LUA_REAP_LEASE = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + LUA_JSON_HELPERS + "\n" + LUA_PUBLISH_CHANGES + "\n" + """
            local nowMs = resolveNowMs(ARGV[2])
            local score = redis.call('ZSCORE', KEYS[2], ARGV[1])
            if not score or tonumber(score) > nowMs then return {0, ''} end
            local status = redis.call('HGET', KEYS[1], 'status')
            if status == 'exited' or status == 'killed' then
                redis.call('ZREM', KEYS[2], ARGV[1])
                redis.call('ZREM', KEYS[3], ARGV[1])
                return {1, ''}
            end
            local rawProv = redis.call('HGET', KEYS[4], ARGV[1])
            if not rawProv then
                redis.call('ZREM', KEYS[2], ARGV[1])
                redis.call('ZREM', KEYS[3], ARGV[1])
                return {1, ''}
            end
            local p = decodeProvenance(rawProv)
            if not p or type(p.ticketState) ~= 'string' then return {-1, ''} end
            if p.ticketState ~= 'dispatching' then
                -- Legacy compatibility for pre-convergence writers that could still leave `reserved` tickets;
                -- retire this branch only after all legacy writers have exited and existing `reserved` entries drained.
                if p.ticketState == 'reserved' then
                    if type(p.dispatchTicket) ~= 'string' or p.dispatchTicket == ''
                        or type(p.environmentId) ~= 'string' or p.environmentId == '' then
                        return {-1, ''}
                    end
                    redis.call('SET', KEYS[6], p.dispatchTicket, 'PX', math.floor(tonumber(ARGV[6])))
                    redis.call('HDEL', KEYS[4], ARGV[1])
                    redis.call('DEL', KEYS[1])
                    redis.call('ZREM', ARGV[5] .. p.environmentId .. ':terminals', ARGV[1])
                    redis.call('PUBLISH', ARGV[3], 'removed')
                    publishChanges(ARGV[4], p.environmentId)
                end
                redis.call('ZREM', KEYS[2], ARGV[1])
                redis.call('ZREM', KEYS[3], ARGV[1])
                return {1, ''}
            end
            if p.caller ~= nil and p.caller ~= cjson.null and type(p.caller) ~= 'string' then return {-1, ''} end
            if redis.call('HEXISTS', KEYS[5], ARGV[1]) == 1 then return {-1, ''} end
            local payload, termJson = buildOutboxPayload(ARGV[1], KEYS[1], p, 'disconnected', nil)
            if not payload or not termJson then return {-1, ''} end
            if redis.call('HSETNX', KEYS[5], ARGV[1], payload) ~= 1 then return {-1, ''} end
            redis.call('HSET', KEYS[4], ARGV[1], termJson)
            redis.call('ZREM', KEYS[2], ARGV[1])
            redis.call('ZREM', KEYS[3], ARGV[1])
            local envId = isPresent(p.environmentId) and tostring(p.environmentId) or (redis.call('HGET', KEYS[1], 'environmentId') or '')
            local removed = redis.call('DEL', KEYS[1])
            if envId ~= '' then removed = removed + redis.call('ZREM', ARGV[5] .. envId .. ':terminals', ARGV[1]) end
            redis.call('PUBLISH', ARGV[3], 'disconnected')
            if removed > 0 then publishChanges(ARGV[4], envId) end
            return {2, envId, p.caller or ''}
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
                local raw = redis.call('HGET', KEYS[1], ref)
                if raw then
                    local p = cjson.decode(raw)
                    local creator = string.match(ref, '^(%d+):%d+$')
                    local associated = creator and p.ownerAgentId == tonumber(creator)
                    local standalone = string.sub(ref, 1, 4) == 'cli:' and p.ownerAgentId == cjson.null
                        and p.rootAgentId == cjson.null
                    if (associated or standalone) and type(p.environmentId) == 'string' and p.environmentId ~= ''
                        and (p.ticketState == 'dispatching' or p.ticketState == 'terminated') then
                        pending[#pending + 1] = ref
                        pending[#pending + 1] = p.environmentId
                    end
                end
            end
            return pending
            """.trimIndent(),
        )

        private val LUA_VERIFY_OUTBOX = RedisLuaScript(
            LUA_VERIFY_EXIT + "\n" + """
            if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
            if verified() then return 1 end
            redis.call('HDEL', KEYS[1], ARGV[1])
            return -1
            """.trimIndent(),
        )

        private val LUA_ACK_OUTBOX = RedisLuaScript(
            LUA_VERIFY_EXIT + "\n" + """
            local current = redis.call('HGET', KEYS[1], ARGV[1])
            if current ~= ARGV[2] then return 0 end
            if ARGV[3] == '' then
                redis.call('HDEL', KEYS[1], ARGV[1])
                return 1
            end
            if not verified() then return 0 end
            redis.call('SET', KEYS[5], ARGV[3], 'PX', ARGV[5])
            redis.call('HDEL', KEYS[2], ARGV[1])
            redis.call('ZREM', KEYS[3], ARGV[1])
            redis.call('ZREM', KEYS[4], ARGV[1])
            redis.call('HDEL', KEYS[1], ARGV[1])
            return 1
            """.trimIndent(),
        )

        private val LUA_TOUCH_RUNNING = RedisLuaScript(
            LUA_CLOCK_HELPERS + "\n" + """
            if redis.call('HGET', KEYS[1], 'environmentId') ~= ARGV[2] then return 0 end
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
            local out = {formatInt(nowMs)}
            for _, key in ipairs(KEYS) do
                redis.call('ZREMRANGEBYSCORE', key, '-inf', nowMs - slackMs)
                local entries = redis.call('ZRANGE', key, 0, -1, 'WITHSCORES')
                for i = 1, #entries, 2 do
                    local ref = entries[i]
                    local meta = ARGV[3] .. ':meta:' .. ref
                    local owner = redis.call('HGET', meta, 'agentId')
                    if owner then
                        out[#out + 1] = ref
                        out[#out + 1] = entries[i + 1]
                        out[#out + 1] = owner
                    end
                end
            end
            return out
            """.trimIndent(),
        )

        private val LUA_LIST_RECORDS = RedisLuaScript(
            """
            local out = {}
            for _, key in ipairs(KEYS) do
                local fields = redis.call('HMGET', key, unpack(ARGV))
                for i = 1, #ARGV do out[#out + 1] = fields[i] end
            end
            return out
            """.trimIndent(),
        )
 
        private val LUA_SCAN_PROVENANCE_PAGE = RedisLuaScript(
            """
            local limit = math.floor(tonumber(ARGV[2]))
            local page = redis.call('HSCAN', KEYS[1], ARGV[1], 'COUNT', limit)
            local out = {page[1]}
            local entries = page[2]
            for i = 1, #entries, 2 do
                out[#out + 1] = entries[i]
            end
            return out
            """.trimIndent(),
        )

        private val LUA_INSPECT_PROVENANCE_BATCH = RedisLuaScript(
            LUA_JSON_HELPERS + "\n" + """
            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local lagMs = $ProvenanceReapLagThresholdMs
            local out = {}
            for _, ref in ipairs(ARGV) do
                local raw = redis.call('HGET', KEYS[1], ref)
                if raw then
                    local leaseScore = redis.call('ZSCORE', KEYS[2], ref)
                    local hardScore = redis.call('ZSCORE', KEYS[3], ref)
                    local hasOutbox = (redis.call('HEXISTS', KEYS[4], ref) == 1)
                    local leaseNum = leaseScore and tonumber(leaseScore) or nil
                    local hardNum = hardScore and tonumber(hardScore) or nil
                    local missingTakeover = (leaseNum == nil and not hasOutbox)
                    local leaseExpired = (leaseNum ~= nil and leaseNum <= nowMs)
                    local hardExpired = (hardNum ~= nil and hardNum <= nowMs)
                    if missingTakeover or leaseExpired or hardExpired then
                        local p = decodeProvenance(raw)
                        if not p or type(p.ticketState) ~= 'string' then
                            out[#out + 1] = ref
                            out[#out + 1] = '1'
                        elseif missingTakeover then
                            out[#out + 1] = ref
                            if p.ticketState == 'dispatching' then
                                out[#out + 1] = '2'
                            elseif p.ticketState == 'terminated' then
                                out[#out + 1] = '3'
                            else
                                out[#out + 1] = '4'
                            end
                        elseif (leaseNum ~= nil and (nowMs - leaseNum) >= lagMs)
                            or (hardNum ~= nil and (nowMs - hardNum) >= lagMs) then
                            out[#out + 1] = ref
                            out[#out + 1] = '5'
                        end
                    end
                end
            end
            return out
            """.trimIndent(),
        )
    }
}
