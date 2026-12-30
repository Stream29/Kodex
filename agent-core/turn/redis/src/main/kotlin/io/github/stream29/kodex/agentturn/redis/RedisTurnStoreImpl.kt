package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStartInvalidatedException
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.RedisBusyException
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.RedisException
import io.lettuce.core.RedisLoadingException
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import java.util.UUID
import kotlin.random.Random
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import kotlin.time.Duration.Companion.seconds

private const val TURN_ERROR_CHANNEL_CAPACITY: Int = 16
private const val MAX_ACTIVE_TURN_HINT_KEYS: Int = 256
private const val COLD_RETRY_MIN_DELAY_MS: Long = 20L
private const val COLD_RETRY_MAX_DELAY_MS: Long = 80L
private const val COLD_TICKET_CLEANUP_TIMEOUT_MS: Long = 500L
private const val DRAIN_ACTIVE_SCAN_LIMIT: Int = 256
private const val LEASE_START_TTL_MS: Long = 60_000L
private const val LEASE_START_INVALIDATION_BATCH_SIZE: Int = 256
private val LEASE_START_INVALIDATION_BATCH_TIMEOUT = 5.seconds

internal class RedisTurnStoreImpl(
    private val sharedClient: SharedRedisClient,
    private val keys: RedisTurnKeys,
    private val leaseTtlMs: Long,
    private val claimTtlMs: Long,
    private val dedupTtlMs: Long,
    private val nowMs: (() -> Long)?,
    private val agentExists: (suspend (AgentId) -> Boolean)? = null,
) : RedisTurnStoreHandle {
    private val closed = CompletableDeferred<Unit>()
    private val pubSubBus = sharedClient.bus

    override val managedRetention: Boolean
        get() = agentExists != null

    override val deduplicationTtlMs: Long
        get() = dedupTtlMs

    override suspend fun currentTimeMs(): Long {
        checkOpen()
        return requireNotNull(
            getConnection().evalLuaScript<String, String, Long>(
                LUA_CURRENT_TIME_MS,
                ScriptOutputType.INTEGER,
                emptyArray(),
                arrayOf(clockOverride()),
            ),
        )
    }

    override suspend fun startTurn(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease = checkNotNull(acquireTurn(agentId, leaseId, requireWatchdogMember = false, verifyBeforeStart = verifyBeforeStart))

    override suspend fun startTurnForWakeup(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease? = acquireTurn(agentId, leaseId, requireWatchdogMember = managedRetention, verifyBeforeStart = verifyBeforeStart)

    private suspend fun acquireTurn(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        requireWatchdogMember: Boolean,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease? {
        checkOpen()
        val encodedState = encodeTurn(TurnState.Active(leaseId))
        val token = prepareLeaseStart(agentId)
        verifyBeforeStart()
        currentCoroutineContext().ensureActive()
        checkOpen()
        val deadline = runTurnScript<Long>(
            agentId,
            LUA_START_TURN,
            ScriptOutputType.INTEGER,
            encodedState,
            if (requireWatchdogMember) "1" else "0",
            token,
            includeLeaseStart = true,
        )
        if (deadline == -3L) throw TurnStartInvalidatedException()
        if (deadline == -2L) return null
        if (deadline == 0L) throw TurnAlreadyActiveException()
        if (deadline == -1L) throw TurnRecoveryPendingException()
        return TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun acquireParkedStopLease(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long?,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease? {
        require(leaseId.isParkedStopLease()) {
            "Parked stop leaseId must start with '$ParkedStopLeasePrefix', got '${leaseId.value}'."
        }
        checkOpen()
        val state = TurnState.Active(leaseId = leaseId, turnClock = null, phase = TurnPhase.Running)
        val encodedState = encodeTurn(state)
        val token = prepareLeaseStart(agentId)
        verifyBeforeStart()
        currentCoroutineContext().ensureActive()
        checkOpen()
        val deadline = runTurnScript<Long>(
            agentId,
            if (managedRetention) LUA_ACQUIRE_PARKED_STOP_LEASE_MANAGED else LUA_ACQUIRE_PARKED_STOP_LEASE,
            ScriptOutputType.INTEGER,
            encodedState,
            expectedControlsVersion?.toString().orEmpty(),
            token,
            includeLeaseStart = true,
        )
        return when (deadline) {
            -2L -> throw TurnStartInvalidatedException()
            0L -> null
            else -> TurnLease(leaseId, deadline, leaseTtlMs)
        }
    }

    override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease {
        val deadline = runTurnScript<Long>(agentId, LUA_HEARTBEAT_TURN, ScriptOutputType.INTEGER, leaseId.value)
        if (deadline == 0L) throw TurnInvalidException()
        return TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun finishTurnIfIdle(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long,
        preserveSealedStream: Boolean,
    ): Boolean =
        when (val result = runTurnScript<String>(
            agentId, if (managedRetention) LUA_RELEASE_TURN_MANAGED else LUA_RELEASE_TURN, ScriptOutputType.VALUE,
            leaseId.value, "idle", expectedControlsVersion.toString(), if (preserveSealedStream) "1" else "0",
        )) {
            "OK_ACTIVE" -> true
            "PENDING_WORK" -> false
            "INVALID_TURN" -> throw TurnInvalidException()
            "CANCELLING" -> throw TurnCancellingException()
            else -> error("Unexpected finishTurnIfIdle result: $result")
        }

    override suspend fun releaseAndWake(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stopSettled: Boolean,
        wakeEvenIfIdle: Boolean,
        preserveSealedStream: Boolean,
    ): TurnReleasePhase =
        when (val result = runTurnScript<String>(
            agentId, if (managedRetention) LUA_RELEASE_TURN_MANAGED else LUA_RELEASE_TURN, ScriptOutputType.VALUE,
            leaseId.value, "wake", if (stopSettled) "1" else "0", if (wakeEvenIfIdle) "1" else "0",
            if (preserveSealedStream) "1" else "0",
        )) {
            "OK_ACTIVE" -> TurnReleasePhase.Active
            "OK_CANCELLING" -> TurnReleasePhase.Cancelling
            "CANCELLING_UNSETTLED" -> throw TurnCancellingException("Turn is cancelling without durable stop settlement")
            "INVALID_TURN" -> throw TurnInvalidException()
            else -> error("Unexpected releaseAndWake result: $result")
        }

    override suspend fun revokeSealedStream(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        expectedRevertClock: RevertClock?,
        expectedTurnClock: TurnClock?,
        expectedFlowId: String?,
    ): Boolean {
        checkOpen()
        return requireNotNull(
            getConnection().evalLuaScript<String, String, Long>(
                LUA_REVOKE_SEALED_STREAM,
                ScriptOutputType.INTEGER,
                arrayOf(keys.sealedStreamKey(agentId)),
                arrayOf(
                    expectedFlowId.orEmpty(),
                    expectedLeaseId?.value.orEmpty(),
                    expectedRevertClock?.value?.toString().orEmpty(),
                    expectedTurnClock?.value?.toString().orEmpty(),
                ),
            ),
        ) == 1L
    }

    override suspend fun transitionTurnState(agentId: AgentId, expected: TurnState.Active, next: TurnState.Active): Boolean {
        checkOpen()
        if (!canTransitionTurnState(expected, next)) return false
        val expectedRaw = if (expected.phase is TurnPhase.Cancelling) {
            // Cancellation and takeover re-encode with Lua cjson. CAS the exact bytes we validated.
            val raw = liveTurnRaw(agentId) ?: return false
            if (decodeTurn(raw, agentId, keys.turnKey(agentId)) != expected) return false
            raw
        } else encodeTurn(expected)
        return runTurnScript<Long>(
            agentId, LUA_TRANSITION_TURN, ScriptOutputType.INTEGER, expectedRaw, encodeTurn(next),
        ) == 1L
    }

    private suspend fun liveTurnRaw(agentId: AgentId): String? {
        val result = runTurnScript<List<String>>(agentId, LUA_GET_TURN, ScriptOutputType.MULTI)
        return if (result.isEmpty()) null else result.single()
    }

    override suspend fun getTurnState(agentId: AgentId): TurnState {
        val raw = liveTurnRaw(agentId) ?: return TurnState.NotActive
        return decodeTurn(raw, agentId, keys.turnKey(agentId))
    }

    override suspend fun readTurnStreamBatch(
        agentId: AgentId,
        streamKey: String,
        flowId: String,
        next: ULong,
    ): RedisTurnStreamBatch? {
        val turnKey = keys.turnKey(agentId)
        val firstId = if (next == ULong.MAX_VALUE) "" else "1-${next + 1uL}"
        val result = requireNotNull(
            getConnection().evalLuaScript<String, String, List<*>>(
                LUA_READ_TURN_STREAM_BATCH, ScriptOutputType.MULTI,
                arrayOf(turnKey, keys.watchdogKey, streamKey, keys.sealedStreamKey(agentId)),
                arrayOf(clockOverride(), agentId.value.toString(), flowId, firstId),
            ),
        )
        if (result.isEmpty()) return null
        fun decodeRows(rawRows: Any?): List<RedisTurnStreamBatch.Row> = (rawRows as List<*>).map { entry ->
            val row = entry as List<*>
            check(row.size == 2)
            val fields = row[1] as List<*>
            check(fields.size % 2 == 0)
            val index = (fields.indices step 2).first { fields[it] == "delta" }
            RedisTurnStreamBatch.Row(row[0] as String, fields[index + 1] as String)
        }
        return when (val kind = result[0] as String) {
            "ACTIVE" -> {
                val active = decodeTurn(result[1] as String, agentId, turnKey)
                val stream = (active.phase as? TurnPhase.RequestLlm)?.stream ?: return null
                if (stream.flowId != flowId) return null
                val tail = result[2] as String
                if (tail == "MISSING") {
                    RedisTurnStreamBatch(stream, tailOffset = null, sealed = null) { null }
                } else {
                    val tailOffset = parseStreamSequence(tail)
                    RedisTurnStreamBatch(stream, tailOffset = tailOffset, sealed = null) {
                        check(result.size == 4)
                        decodeRows(result[3])
                    }
                }
            }
            "SEALED" -> {
                val stream = TurnStream(
                    revertClock = RevertClock((result[1] as String).toLong()),
                    turnClock = TurnClock((result[2] as String).toLong()),
                    flowId = result[3] as String,
                    mainTrackIndex = (result[4] as String).toLong(),
                )
                if (stream.flowId != flowId) return null
                val commitIndex = (result[5] as String).toLong()
                val sealedThrough = (result[6] as String).toLong()
                val tail = result[7] as String
                if (tail == "MISSING") {
                    RedisTurnStreamBatch(stream, tailOffset = null, sealed = null) { null }
                } else {
                    val tailOffset = parseStreamSequence(tail)
                    val proof = RedisTurnStreamBatch.Sealed(tailOffset, commitIndex, sealedThrough)
                    RedisTurnStreamBatch(stream, tailOffset = tailOffset, sealed = proof) {
                        check(result.size == 9)
                        decodeRows(result[8])
                    }
                }
            }
            else -> throw IllegalStateException("Unexpected stream batch kind: $kind")
        }
    }

    private fun parseStreamSequence(id: String): ULong {
        val value = id.removePrefix("1-").toULong()
        check(id == "1-$value") { "Invalid streaming log ID: $id" }
        return value
    }

    override fun activeAgentInvalidations(): Flow<Unit> = activeAgentIdInvalidations().map { }

    override fun activeAgentIdInvalidations(): Flow<Set<AgentId>?> = flow {
        checkOpen()
        val accLock = Any()
        val pendingIds = LinkedHashSet<AgentId>()
        var overflow = false
        val wake = Channel<Unit>(Channel.CONFLATED)

        fun recordOverflow() {
            synchronized(accLock) {
                pendingIds.clear()
                overflow = true
            }
            wake.trySend(Unit)
        }

        fun recordPayload(payload: String) {
            if (payload.isEmpty() || payload == "*") {
                recordOverflow()
                return
            }
            var bad = false
            synchronized(accLock) {
                if (overflow) return@synchronized
                for (token in payload.split(',')) {
                    val value = token.toIntOrNull()
                    if (value == null || value < 0) {
                        bad = true
                        break
                    }
                    pendingIds.add(AgentId(value))
                    if (pendingIds.size > MAX_ACTIVE_TURN_HINT_KEYS) {
                        bad = true
                        break
                    }
                }
                if (bad) {
                    pendingIds.clear()
                    overflow = true
                }
            }
            wake.trySend(Unit)
        }

        pubSubBus.withSubscription(
            channelName = keys.activeTurnsChannel,
            onEvent = { event ->
                when (event) {
                    is RedisPubSubEvent.Message -> recordPayload(event.payload)
                    RedisPubSubEvent.Reconnected -> recordOverflow()
                }
            },
            onClose = { wake.close() },
            until = closed,
        ) {
            emit(null)
            for (ignored in wake) {
                val batch: Set<AgentId>? = synchronized(accLock) {
                    when {
                        overflow -> {
                            overflow = false
                            pendingIds.clear()
                            null
                        }
                        pendingIds.isEmpty() -> return@synchronized emptySet()
                        else -> LinkedHashSet(pendingIds).also { pendingIds.clear() }
                    }
                }
                if (batch == null || batch.isNotEmpty()) emit(batch)
            }
        }
    }.retryWhen { cause, attempt ->
        currentCoroutineContext().ensureActive()
        if (closed.isCompleted || sharedClient.isClosed || (cause !is RedisConnectionException &&
                cause !is RedisCommandTimeoutException && cause !is TimeoutCancellationException)) {
            false
        } else {
            // An established subscription reconnects on the bus. Only retry transient setup failures.
            withTimeoutOrNull(minOf(attempt + 1, 5L) * 1_000L) { closed.await() }
            !closed.isCompleted && !sharedClient.isClosed
        }
    }

    override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> =
        readActiveAgents(agentIds, firstOnly = false).mapTo(hashSetOf()) { AgentId(it.toInt()) }

    override suspend fun hasAnyActiveAgent(agentIds: Collection<AgentId>): Boolean =
        readActiveAgents(agentIds, firstOnly = true).isNotEmpty()

    internal suspend fun readActiveAgentsForDrain(targets: Set<AgentId>): Set<AgentId> {
        checkOpen()
        if (targets.size < 2 * DRAIN_ACTIVE_SCAN_LIMIT) return listActiveAgents(targets)
        val raw = evalListActiveAgents(
            arrayOf(clockOverride(), keys.prefix, DRAIN_ACTIVE_SCAN_LIMIT.toString()),
        )
        if (raw.size == 1 && raw[0] == ACTIVE_AGENTS_OVERFLOW_MARKER) {
            currentCoroutineContext().ensureActive()
            return listActiveAgents(targets)
        }
        val active = hashSetOf<AgentId>()
        for (member in raw) {
            val id = parseCanonicalAgentId(member) ?: continue
            if (id in targets) active.add(id)
        }
        return active
    }

    private suspend fun readActiveAgents(agentIds: Collection<AgentId>?, firstOnly: Boolean): List<String> {
        checkOpen()
        if (agentIds?.isEmpty() == true) return emptyList()
        val targets = if (agentIds is Set) agentIds else agentIds?.toSet()
        val args = buildList((targets?.size ?: 0) + 3) {
            add(clockOverride())
            add(keys.prefix)
            if (targets != null) {
                add(if (firstOnly) "any" else "all")
                targets.forEach { add(it.value.toString()) }
            }
        }.toTypedArray()
        return evalListActiveAgents(args)
    }

    private suspend fun evalListActiveAgents(args: Array<String>): List<String> =
        requireNotNull(getConnection().evalLuaScript<String, String, List<String>>(
            LUA_LIST_ACTIVE_AGENTS, ScriptOutputType.MULTI,
            arrayOf(keys.watchdogKey),
            args,
        ))

    private fun parseCanonicalAgentId(member: String): AgentId? {
        val value = member.toIntOrNull() ?: return null
        if (value < 0 || value.toString() != member) return null
        return AgentId(value)
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> =
        subscribeSnapshot(keys.turnChannel(agentId)) { getTurnState(agentId) }

    override suspend fun signalCancel(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason,
    ): StopResult = StopResult.valueOf(
        runTurnScript(
            agentId, LUA_SIGNAL_CANCEL, ScriptOutputType.VALUE, expectedLeaseId?.value.orEmpty(),
            TurnControlJson.encodeToString(TurnStopReason.serializer(), reason),
        ),
    )

    private suspend fun ackEntries(
        agentId: AgentId, leaseId: TurnLeaseId, expectedVersion: Long?, vararg pairs: String,
    ): Int {
        val count = runTurnScript<Long>(
            agentId, if (managedRetention) LUA_ACK_CONTROL_MANAGED else LUA_ACK_CONTROL, ScriptOutputType.INTEGER, leaseId.value, expectedVersion?.toString().orEmpty(), *pairs,
        )
        if (count < 0) throw TurnInvalidException()
        return count.toInt()
    }

    override suspend fun hasControlAdmission(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): Boolean {
        val fingerprint = controlFingerprint(control)
        val key = keys.admissionKey(agentId, deduplicationScope, control.commandId)
        return commands().get(key).awaitRedisCancellable() == fingerprint
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission =
        if (managedRetention) {
            enqueueControlManaged(agentId, control, deduplicationScope, notAfterMs)
        } else {
            ControlAdmission.valueOf(
                runTurnScript(
                    agentId, LUA_ENQUEUE_CONTROL, ScriptOutputType.VALUE,
                    encodeControl(control), controlFingerprint(control), notAfterMs?.toString().orEmpty(),
                    commandId = control.commandId,
                    deduplicationScope = deduplicationScope,
                ),
            )
        }

    private suspend fun enqueueControlManaged(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission {
        val encoded = encodeControl(control)
        val fingerprint = controlFingerprint(control)
        val notAfterArg = notAfterMs?.toString().orEmpty()
        val existsReader = checkNotNull(agentExists)
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val ticketId = UUID.randomUUID().toString()
            val first = runTurnScript<String>(
                agentId,
                LUA_ENQUEUE_CONTROL_MANAGED,
                ScriptOutputType.VALUE,
                encoded,
                fingerprint,
                notAfterArg,
                "prepare",
                ticketId,
                commandId = control.commandId,
                deduplicationScope = deduplicationScope,
            )
            when (first) {
                "Accepted", "AlreadyAccepted", "PayloadConflict", "WindowExpired" ->
                    return ControlAdmission.valueOf(first)
                COLD_TICKET_FULL, COLD_TICKET_LOST -> {
                    if (attempt == 0) {
                        delay(Random.nextLong(COLD_RETRY_MIN_DELAY_MS, COLD_RETRY_MAX_DELAY_MS + 1L))
                        continue
                    }
                    throw TurnNotAdmittedException(
                        "Cold control enqueue rejected ($first) after retry with no business write (agentId=${agentId.value}).",
                    )
                }
                COLD_TICKET_ISSUED -> Unit
                else -> error("Unexpected enqueueControl prepare result: $first")
            }
            val exists = try {
                existsReader(agentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                releaseColdTicketBestEffort(agentId, ticketId)
                throw failure
            }
            if (!exists) {
                releaseColdTicketBestEffort(agentId, ticketId)
                throw TurnAgentDeletedException("Agent ${agentId.value} has been deleted.")
            }
            currentCoroutineContext().ensureActive()
            val second = runTurnScript<String>(
                agentId,
                LUA_ENQUEUE_CONTROL_MANAGED,
                ScriptOutputType.VALUE,
                encoded,
                fingerprint,
                notAfterArg,
                "commit",
                ticketId,
                commandId = control.commandId,
                deduplicationScope = deduplicationScope,
            )
            when (second) {
                "Accepted", "AlreadyAccepted", "PayloadConflict", "WindowExpired" ->
                    return ControlAdmission.valueOf(second)
                COLD_TICKET_LOST -> {
                    if (attempt == 0) {
                        delay(Random.nextLong(COLD_RETRY_MIN_DELAY_MS, COLD_RETRY_MAX_DELAY_MS + 1L))
                        continue
                    }
                    throw TurnNotAdmittedException(
                        "Cold control enqueue lost ticket ($second) after retry with no business write (agentId=${agentId.value}).",
                    )
                }
                else -> error("Unexpected enqueueControl commit result: $second")
            }
        }
        error("Unreachable cold enqueue retry state for agentId=${agentId.value}.")
    }

    private suspend fun releaseColdTicketBestEffort(agentId: AgentId, ticketId: String) {
        try {
            withTimeoutOrNull(COLD_TICKET_CLEANUP_TIMEOUT_MS) {
                commands().srem(keys.coldTicketsKey(agentId), ticketId).awaitRedisCancellable()
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (_: Exception) {
            // Best-effort cleanup only; the 30s PEXPIRE bounds ticket lifetime.
        }
    }

    override suspend fun ackControl(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        rawToken: String,
        expectedVersion: Long?,
        expectedIndex: Int?,
    ): Boolean = ackEntries(agentId, leaseId, expectedVersion, expectedIndex?.toString().orEmpty(), rawToken) == 1

    private suspend fun listControlsWithGuard(agentId: AgentId): Pair<Long, List<String>> {
        val script = if (managedRetention) LUA_LIST_CONTROLS_MANAGED else LUA_LIST_CONTROLS
        val result = runTurnScript<List<String>>(agentId, script, ScriptOutputType.MULTI)
        val versionRaw = result.firstOrNull()
            ?: throw TurnNotAdmittedException("Controls list returned empty reply (agentId=${agentId.value}).")
        val items = result.drop(1)
        if (managedRetention && versionRaw.isEmpty()) {
            if (items.isNotEmpty()) {
                throw TurnNotAdmittedException("Controls version is missing for non-empty queue (agentId=${agentId.value}).")
            }
            val exists = checkNotNull(agentExists).invoke(agentId)
            if (!exists) {
                throw TurnAgentDeletedException("Agent ${agentId.value} has been deleted.")
            }
            return 0L to emptyList()
        }
        val version = versionRaw.toLongOrNull()?.takeIf { it >= 0L && it.toString() == versionRaw }
            ?: throw TurnNotAdmittedException("Controls version is corrupted or non-canonical (agentId=${agentId.value}).")
        return version to items
    }

    override suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot {
        val (version, items) = listControlsWithGuard(agentId)
        val key = keys.controlsKey(agentId)
        return ControlsSnapshot(version, items.map { decodeControl(it, agentId, key) })
    }

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
        val (version, items) = listControlsWithGuard(agentId)
        val key = keys.controlsKey(agentId)
        val entries = items.mapIndexed { idx, raw -> decodeQueuedControlEntry(raw, idx, agentId, key) }
        return RawControlsSnapshot(version = version, entries = entries)
    }

    override suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus {
        val result = runTurnScript<List<String>>(agentId, LUA_INSPECT_TURN_RECOVERY_STATE, ScriptOutputType.MULTI)
        val live = result[0].takeIf { it.isNotEmpty() }?.let { decodeTurn(it, agentId, keys.turnKey(agentId)) }
        val retained = result[1].takeIf { it.isNotEmpty() }?.let { decodeTurn(it, agentId, keys.watchdogStatesKey) }
        val claimed = result[2] == "1"
        return TurnRecoveryStatus(liveTurn = live, retainedState = retained, hasActiveClaim = claimed)
    }

    override fun subscribeControls(agentId: AgentId): Flow<ControlsSnapshot> =
        subscribeSnapshot(keys.controlsChannel(agentId), distinct = false) {
            val raw = listRawControlsWithVersion(agentId)
            ControlsSnapshot(raw.version, raw.entries.mapNotNull { (it as? QueuedControlEntry.Valid)?.control })
        }

    override suspend fun pruneControls(agentId: AgentId, oldRevertClock: RevertClock): List<TurnControl> {
        while (true) {
            currentCoroutineContext().ensureActive()
            val (version, items) = listControlsWithGuard(agentId)
            val key = keys.controlsKey(agentId)
            val entries = items.mapIndexed { index, token -> decodeValidEntry(token, index, agentId, key) }
            val removed = mutableListOf<TurnControl>()
            val keep = buildString(entries.size) {
                for (entry in entries) {
                    val control = entry.control
                    val targetRevertClock = control.targetRevertClock
                    if (targetRevertClock != null && targetRevertClock.value <= oldRevertClock.value) {
                        removed += control
                        append('0')
                    } else {
                        append('1')
                    }
                }
            }
            if (removed.isEmpty()) return emptyList()
            val applied = runTurnScript<Long>(
                agentId, if (managedRetention) LUA_PRUNE_CONTROLS_MANAGED else LUA_PRUNE_CONTROLS, ScriptOutputType.INTEGER,
                version.toString(), keep,
                *entries.map { it.rawToken }.toTypedArray(),
            )
            if (applied == 1L) return removed
        }
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        val payload = TurnControlJson.encodeToString(AgentTurnError.serializer(), AgentTurnError(agentId, error))
        commands().publish(keys.errorChannel(currentUser()), payload).awaitRedisCancellable()
    }

    override fun subscribeTurnErrors(): Flow<AgentTurnError> = flow {
        checkOpen()
        pubSubBus.withSubscription(
            keys.errorChannel(currentUser()),
            TURN_ERROR_CHANNEL_CAPACITY,
            BufferOverflow.DROP_OLDEST,
            until = closed,
        ) { events ->
            for (event in events) {
                if (event is RedisPubSubEvent.Message) {
                    emit(TurnControlJson.decodeFromString(AgentTurnError.serializer(), event.payload))
                }
            }
        }
    }

    override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
        if (managedRetention) {
            publishHeadManaged(agentId, head)
            return
        }
        getConnection().evalLuaScript<String, String, Long>(
            LUA_PUBLISH_HEAD, ScriptOutputType.INTEGER,
            arrayOf(keys.headKey(agentId), keys.headChannel(agentId)),
            arrayOf(head.revertClock.value.toString(), head.headIndex.toString()),
        )
    }

    private suspend fun publishHeadManaged(agentId: AgentId, head: TimelineHead) {
        val revertClockArg = head.revertClock.value.toString()
        val headIndexArg = head.headIndex.toString()
        val headKeys = arrayOf(keys.headKey(agentId), keys.headChannel(agentId), keys.coldTicketsKey(agentId))
        val existsReader = checkNotNull(agentExists)
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val ticketId = UUID.randomUUID().toString()
            val first = evalHeadManaged(agentId, headKeys, revertClockArg, headIndexArg, "prepare", ticketId)
            when (first) {
                HEAD_PUBLISHED, HEAD_SKIPPED -> return
                COLD_TICKET_FULL, COLD_TICKET_LOST -> {
                    if (attempt == 0) {
                        delay(Random.nextLong(COLD_RETRY_MIN_DELAY_MS, COLD_RETRY_MAX_DELAY_MS + 1L))
                        continue
                    }
                    throw TurnNotAdmittedException(
                        "Cold head publish rejected ($first) after retry with no business write (agentId=${agentId.value}).",
                    )
                }
                COLD_TICKET_ISSUED -> Unit
                else -> error("Unexpected publishHead prepare result: $first")
            }
            val exists = try {
                existsReader(agentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                releaseColdTicketBestEffort(agentId, ticketId)
                throw failure
            }
            if (!exists) {
                releaseColdTicketBestEffort(agentId, ticketId)
                return
            }
            currentCoroutineContext().ensureActive()
            val second = evalHeadManaged(agentId, headKeys, revertClockArg, headIndexArg, "commit", ticketId)
            when (second) {
                HEAD_PUBLISHED, HEAD_SKIPPED -> return
                COLD_TICKET_LOST -> {
                    if (attempt == 0) {
                        delay(Random.nextLong(COLD_RETRY_MIN_DELAY_MS, COLD_RETRY_MAX_DELAY_MS + 1L))
                        continue
                    }
                    throw TurnNotAdmittedException(
                        "Cold head publish lost ticket ($second) after retry with no business write (agentId=${agentId.value}).",
                    )
                }
                else -> error("Unexpected publishHead commit result: $second")
            }
        }
        error("Unreachable cold head publish retry state for agentId=${agentId.value}.")
    }

    private suspend fun evalHeadManaged(
        agentId: AgentId,
        headKeys: Array<String>,
        revertClockArg: String,
        headIndexArg: String,
        phase: String,
        ticketId: String,
    ): String = try {
        requireNotNull(
            getConnection().evalLuaScript<String, String, String>(
                LUA_PUBLISH_HEAD_MANAGED,
                ScriptOutputType.VALUE,
                headKeys,
                arrayOf(revertClockArg, headIndexArg, phase, ticketId),
            ),
        )
    } catch (cause: RedisCommandExecutionException) {
        val message = cause.message ?: throw cause
        if (HEAD_INVALID_ERROR in message) {
            throw TurnNotAdmittedException(
                "Timeline head is corrupted or non-canonical (agentId=${agentId.value}).",
                cause,
            )
        }
        throw cause
    }

    override fun subscribeHead(agentId: AgentId): Flow<TimelineHead> =
        subscribeSnapshot(keys.headChannel(agentId)) {
            commands().get(keys.headKey(agentId)).awaitRedisCancellable()?.let(::decodeHead)
        }

    override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
        checkOpen()
        pubSubBus.withSubscription(keys.headChannel(agentId), capacity = 1, until = closed) { events ->
            emit(Unit)
            for (event in events) emit(Unit)
        }
    }

    // Notifications are invalidations, not a replay log. Always read after subscribing and on reconnect.
    private fun <T : Any> subscribeSnapshot(channel: String, distinct: Boolean = true, read: suspend () -> T?): Flow<T> = flow {
        checkOpen()
        pubSubBus.withSubscription(channel, Channel.CONFLATED, BufferOverflow.SUSPEND, until = closed) { events ->
            while (!closed.isCompleted) {
                read()?.let { emit(it) }
                if (withTimeoutOrNull(30_000L) { events.receiveCatching() }?.isClosed == true) break
            }
        }
    }.let { if (distinct) it.distinctUntilChanged() else it }

    override suspend fun clearWakeup(agentId: AgentId) {
        commands().del(keys.wakeupQueuedKey(agentId)).awaitRedisCancellable()
    }

    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> {
        checkOpen()
        if (limit <= 0) return emptyList()
        val claimId = UUID.randomUUID().toString()
        val result = requireNotNull(getConnection().evalLuaScript<String, String, List<String>>(
            LUA_CLAIM_EXPIRED_WATCHDOG, ScriptOutputType.MULTI,
            arrayOf(keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey, keys.activeTurnsChannel),
            arrayOf(clockOverride(), claimTtlMs.toString(), limit.toString(), keys.prefix, claimId),
        ))
        val deadline = result.first().toLong()
        return result.drop(1).chunked(3).map { (member, present, raw) ->
            val agentId = AgentId(member.toInt())
            val expiredTurn = if (present == "1") decodeTurn(raw, agentId, keys.watchdogStatesKey) else null
            WatchdogEntry(agentId, deadline, claimId, expiredTurn)
        }
    }

    override suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl.Resume?,
        wakeEvenIfIdle: Boolean,
    ): Boolean =
        runTurnScript<Long>(
            entry.agentId, if (managedRetention) LUA_WAKE_WATCHDOG_MANAGED else LUA_WAKE_WATCHDOG, ScriptOutputType.INTEGER, entry.claimId,
            entry.expectedDeadlineMs.toString(), recovery?.let(::encodeControl).orEmpty(),
            recovery?.let(::controlFingerprint).orEmpty(), if (wakeEvenIfIdle) "1" else "0",
            commandId = recovery?.commandId.orEmpty(),
            deduplicationScope = ControlDeduplicationScope.System,
        ) == 1L

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean =
        resolveWatchdog(entry, "remove")

    override suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean =
        resolveWatchdog(entry, "discard")

    override suspend fun clearDeletedAgentWork(agentId: AgentId) {
        val script = if (managedRetention) LUA_CLEAR_DELETED_AGENT_WORK_MANAGED else LUA_CLEAR_DELETED_AGENT_WORK
        runTurnScript<Long>(agentId, script, ScriptOutputType.INTEGER, includeLeaseStart = true)
    }

    override suspend fun invalidateLeaseStarts(agentIds: Set<AgentId>) {
        checkOpen()
        if (agentIds.isEmpty()) return
        val iterator = agentIds.iterator()
        val batch = ArrayList<String>(LEASE_START_INVALIDATION_BATCH_SIZE)
        while (iterator.hasNext()) {
            currentCoroutineContext().ensureActive()
            checkOpen()
            batch.clear()
            while (iterator.hasNext() && batch.size < LEASE_START_INVALIDATION_BATCH_SIZE) {
                batch.add(keys.leaseStartKey(iterator.next()))
            }
            val batchKeys = batch.toTypedArray()
            val deleted = withTimeoutOrNull(LEASE_START_INVALIDATION_BATCH_TIMEOUT) {
                commands().del(*batchKeys).awaitRedisCancellable()
            }
            checkNotNull(deleted) {
                "Timed out invalidating lease-start tokens for batch of ${batchKeys.size} agents."
            }
        }
    }

    override suspend fun scanManagedRetentionCandidates(
        cursor: String,
        countHint: Int,
    ): ManagedRetentionCandidatePage {
        checkOpen()
        require(cursor.isNotBlank()) { "SCAN cursor must not be blank." }
        require(countHint > 0) { "SCAN countHint must be positive, got $countHint." }
        val scanCursor = if (cursor == "0") ScanCursor.INITIAL else ScanCursor.of(cursor)
        val scanArgs = ScanArgs.Builder.matches(keys.managedRetentionScanPattern()).limit(countHint.toLong())
        val page = commands().scan(scanCursor, scanArgs).awaitRedisCancellable()
        val ids = LinkedHashSet<AgentId>()
        var skipped = 0
        for (rawKey in page.keys) {
            val parsed = keys.parseManagedRetentionCandidate(rawKey)
            if (parsed != null) {
                ids.add(parsed)
            } else {
                skipped += 1
            }
        }
        return ManagedRetentionCandidatePage(
            nextCursor = page.cursor,
            finished = page.isFinished,
            agentIds = ids.toList(),
            skippedKeys = skipped,
        )
    }

    override suspend fun inspectManagedRetentionCandidate(
        agentId: AgentId,
    ): ManagedRetentionRedisSnapshot {
        checkOpen()
        val result = requireNotNull(
            getConnection().evalLuaScript<String, String, List<String>>(
                LUA_INSPECT_MANAGED_RETENTION,
                ScriptOutputType.MULTI,
                arrayOf(
                    keys.turnKey(agentId),
                    keys.controlsKey(agentId),
                    keys.controlsVersionKey(agentId),
                    keys.headKey(agentId),
                    keys.watchdogKey,
                    keys.watchdogStatesKey,
                    keys.watchdogClaimsKey,
                ),
                arrayOf(agentId.value.toString()),
            ),
        )
        check(result.size == 11) {
            "Unexpected inspectManagedRetentionCandidate reply size ${result.size} for agentId=${agentId.value}."
        }
        return ManagedRetentionRedisSnapshot(
            agentId = agentId,
            typeMismatch = result[0] == "1",
            hasTurnKey = result[1] == "1",
            hasRetainedState = result[2] == "1",
            hasActiveClaim = result[3] == "1",
            hasWatchdogMember = result[4] == "1",
            controlsLength = result[5].toLong(),
            controlsVersion = if (result[6] == "1") result[7] else null,
            versionCorrupt = result[8] == "1",
            headValue = if (result[9] == "1") result[10] else null,
        )
    }

    override suspend fun sliceManagedRetentionControls(
        agentId: AgentId,
        offset: Long,
        limit: Int,
        expectedVersion: String?,
    ): ManagedRetentionControlsSlice {
        checkOpen()
        require(offset >= 0L) { "offset must be non-negative, got $offset." }
        require(limit in 1..ManagedRetentionControlsSliceMaxLimit) {
            "limit must be in 1..$ManagedRetentionControlsSliceMaxLimit, got $limit."
        }
        val result = requireNotNull(
            getConnection().evalLuaScript<String, String, List<String>>(
                LUA_SLICE_MANAGED_CONTROLS,
                ScriptOutputType.MULTI,
                arrayOf(keys.controlsKey(agentId), keys.controlsVersionKey(agentId)),
                arrayOf(expectedVersion.orEmpty(), offset.toString(), limit.toString()),
            ),
        )
        check(result.size >= 4) {
            "Unexpected sliceManagedRetentionControls reply size ${result.size} for agentId=${agentId.value}."
        }
        val status = result[0]
        val version = if (result[1] == "1") result[2] else null
        val totalLength = result[3].toLong()
        return when (status) {
            "TYPE_MISMATCH" -> ManagedRetentionControlsSlice(
                version = null,
                totalLength = 0L,
                nextOffset = offset,
                entries = emptyList(),
                typeMismatch = true,
            )
            "VERSION_CORRUPT" -> ManagedRetentionControlsSlice(
                version = version,
                totalLength = totalLength,
                nextOffset = offset,
                entries = emptyList(),
                versionCorrupt = true,
            )
            "VERSION_CHANGED" -> ManagedRetentionControlsSlice(
                version = version,
                totalLength = totalLength,
                nextOffset = offset,
                entries = emptyList(),
                versionChanged = true,
            )
            "OK" -> {
                val key = keys.controlsKey(agentId)
                val baseIndex = offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val rawItems = result.drop(4)
                val entries = rawItems.mapIndexed { i, raw ->
                    decodeQueuedControlEntry(raw, baseIndex + i, agentId, key)
                }
                ManagedRetentionControlsSlice(
                    version = version,
                    totalLength = totalLength,
                    nextOffset = offset + rawItems.size,
                    entries = entries,
                )
            }
            else -> error("Unexpected sliceManagedRetentionControls status '$status' for agentId=${agentId.value}.")
        }
    }

    override suspend fun wakeOrphanedControlsIfUnchanged(
        agentId: AgentId,
        expectedVersion: String,
    ): ManagedRetentionWakeResult {
        checkOpen()
        val result = requireNotNull(
            getConnection().evalLuaScript<String, String, String>(
                LUA_WAKE_ORPHANED_CONTROLS,
                ScriptOutputType.VALUE,
                arrayOf(
                    keys.turnKey(agentId),
                    keys.controlsKey(agentId),
                    keys.controlsVersionKey(agentId),
                    keys.watchdogKey,
                    keys.watchdogStatesKey,
                    keys.watchdogClaimsKey,
                ),
                arrayOf(clockOverride(), agentId.value.toString(), expectedVersion),
            ),
        )
        return when (result) {
            "WOKEN" -> ManagedRetentionWakeResult.Woken
            "SKIPPED" -> ManagedRetentionWakeResult.Skipped
            "VERSION_CHANGED" -> ManagedRetentionWakeResult.VersionChanged
            "TYPE_OR_VERSION_ERROR" -> ManagedRetentionWakeResult.TypeOrVersionError
            else -> error("Unexpected wakeOrphanedControlsIfUnchanged result '$result' for agentId=${agentId.value}.")
        }
    }

    override suspend fun retireDeletedWatermarksIfUnchanged(
        agentId: AgentId,
        expectedControlsVersion: String?,
        expectedHead: String?,
    ): ManagedRetentionRetireResult {
        checkOpen()
        val result = requireNotNull(
            getConnection().evalLuaScript<String, String, String>(
                LUA_RETIRE_DELETED_WATERMARKS,
                ScriptOutputType.VALUE,
                arrayOf(
                    keys.turnKey(agentId),
                    keys.controlsKey(agentId),
                    keys.controlsVersionKey(agentId),
                    keys.headKey(agentId),
                    keys.coldTicketsKey(agentId),
                    keys.watchdogKey,
                    keys.watchdogStatesKey,
                    keys.watchdogClaimsKey,
                    keys.headChannel(agentId),
                    keys.controlsChannel(agentId),
                ),
                arrayOf(
                    agentId.value.toString(),
                    if (expectedControlsVersion != null) "1" else "0",
                    expectedControlsVersion.orEmpty(),
                    if (expectedHead != null) "1" else "0",
                    expectedHead.orEmpty(),
                ),
            ),
        )
        return when (result) {
            "RETIRED" -> ManagedRetentionRetireResult.Retired
            "SKIPPED" -> ManagedRetentionRetireResult.Skipped
            "VALUE_CHANGED" -> ManagedRetentionRetireResult.ValueChanged
            "TYPE_OR_VERSION_ERROR" -> ManagedRetentionRetireResult.TypeOrVersionError
            else -> error("Unexpected retireDeletedWatermarksIfUnchanged result '$result' for agentId=${agentId.value}.")
        }
    }

    private suspend fun resolveWatchdog(entry: WatchdogEntry, mode: String): Boolean =
        runTurnScript<Long>(
            entry.agentId, if (managedRetention) LUA_RESOLVE_WATCHDOG_MANAGED else LUA_RESOLVE_WATCHDOG, ScriptOutputType.INTEGER,
            entry.claimId, entry.expectedDeadlineMs.toString(), mode,
        ) == 1L

    override suspend fun appendTurnStreamBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        wakeupChannel: String,
        startOffset: ULong,
        payloads: List<String>,
        retentionMs: Long,
    ): RedisTurnStreamAppendResult {
        checkOpen()
        require(flowId.isNotBlank()) { "flowId must not be blank." }
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(wakeupChannel.isNotBlank()) { "wakeupChannel must not be blank." }
        require(retentionMs > 0L) { "retentionMs must be positive, got $retentionMs." }
        if (payloads.isEmpty()) return RedisTurnStreamAppendResult.Appended(startOffset)
        val count = payloads.size.toULong()
        if (startOffset > ULong.MAX_VALUE - count) {
            return RedisTurnStreamAppendResult.GapOrConflict("offset_overflow")
        }
        val args = Array(7 + payloads.size * 2) { "" }
        args[0] = clockOverride()
        args[1] = agentId.value.toString()
        args[2] = leaseId.value
        args[3] = flowId
        args[4] = retentionMs.toString()
        args[5] = "1-$startOffset"
        args[6] = payloads.size.toString()
        for (index in payloads.indices) {
            val base = 7 + index * 2
            args[base] = "1-${startOffset + index.toULong() + 1uL}"
            args[base + 1] = payloads[index]
        }
        val response = try {
            requireNotNull(
                getConnection().evalLuaScript<String, String, List<String>>(
                    LUA_APPEND_TURN_STREAM_BATCH,
                    ScriptOutputType.MULTI,
                    arrayOf(keys.turnKey(agentId), keys.watchdogKey, streamKey, wakeupChannel),
                    args,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: RedisCommandExecutionException) {
            val message = cause.message
            if (message != null && STORED_JSON_DECODE_ERROR in message) {
                throw IllegalStateException("Cannot decode Redis turn data for agentId=${agentId.value}: $message", cause)
            }
            return RedisTurnStreamAppendResult.UnknownTransportFailure(cause)
        } catch (cause: Exception) {
            return RedisTurnStreamAppendResult.UnknownTransportFailure(cause)
        }
        val nextOffset = startOffset + count
        return when (response.firstOrNull()) {
            "APPENDED" -> RedisTurnStreamAppendResult.Appended(nextOffset)
            "DUPLICATE" -> RedisTurnStreamAppendResult.DuplicateIdempotent(nextOffset)
            "FENCED" -> RedisTurnStreamAppendResult.FencedRejected
            "CONFLICT" -> when (val reason = response.getOrNull(1) ?: "conflict") {
                "stream_not_retained" -> RedisTurnStreamAppendResult.StreamNotRetained
                else -> RedisTurnStreamAppendResult.GapOrConflict(reason)
            }
            else -> error("Unexpected stream append result: $response")
        }
    }

    override suspend fun renewTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        retentionMs: Long,
    ): TurnStreamRenewalResult {
        checkOpen()
        require(flowId.isNotBlank()) { "flowId must not be blank." }
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(retentionMs > 0L) { "retentionMs must be positive, got $retentionMs." }
        val response = try {
            getConnection().evalLuaScript<String, String, String>(
                LUA_RENEW_TURN_STREAM,
                ScriptOutputType.VALUE,
                arrayOf(keys.turnKey(agentId), keys.watchdogKey, streamKey),
                arrayOf(clockOverride(), agentId.value.toString(), leaseId.value, flowId, retentionMs.toString()),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            if (cause is RedisCommandExecutionException) {
                val message = cause.message
                if (message != null && STORED_JSON_DECODE_ERROR in message) {
                    throw IllegalStateException(
                        "Cannot decode Redis turn data for agentId=${agentId.value}: $message",
                        cause,
                    )
                }
            }
            if (cause.isUnknownRenewalTransportFailure()) {
                return TurnStreamRenewalResult.Unconfirmed(cause)
            }
            throw cause
        }
        return when (response) {
            "RENEWED" -> TurnStreamRenewalResult.Renewed
            "MISSING" -> TurnStreamRenewalResult.StreamMissing
            "CANCELLING" -> TurnStreamRenewalResult.Cancelling
            "FENCED" -> TurnStreamRenewalResult.FencedRejected
            else -> throw IllegalStateException("Unexpected stream renew result: $response")
        }
    }

    private fun Throwable.isUnknownRenewalTransportFailure(): Boolean {
        val seen = HashSet<Throwable>()
        var current: Throwable? = this
        while (current != null && seen.add(current)) {
            when (current) {
                is ClosedByInterruptException -> return false
                is RedisCommandTimeoutException,
                is RedisBusyException,
                is RedisLoadingException,
                is ClosedChannelException,
                is SocketTimeoutException,
                -> return true
                is SocketException -> return current !is BindException
                is RedisConnectionException -> {
                    val inner = current.cause?.let { if (it is CompletionException) it.cause else it }
                    current = inner ?: return false
                }
                is CompletionException, is ExecutionException -> current = current.cause
                is RedisException -> current = if (current::class == RedisException::class) current.cause else return false
                else -> return false
            }
        }
        return false
    }

    override suspend fun sealTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        streamKey: String,
        wakeupChannel: String,
        expectedState: TurnState.Active,
        nextState: TurnState.Active,
        commitIndex: Long,
        sealedThrough: Long,
        confirmedOffset: ULong,
    ): TurnStreamSealResult {
        checkOpen()
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(wakeupChannel.isNotBlank()) { "wakeupChannel must not be blank." }
        require(commitIndex > stream.mainTrackIndex && sealedThrough >= commitIndex) {
            "Invalid seal range: anchor=${stream.mainTrackIndex}, commitIndex=$commitIndex, sealedThrough=$sealedThrough."
        }
        require(expectedState.leaseId == leaseId && nextState.leaseId == leaseId) {
            "Seal states must match lease $leaseId."
        }
        require(expectedState.turnClock == stream.turnClock && nextState.turnClock == stream.turnClock) {
            "Seal states must match turnClock ${stream.turnClock}."
        }
        require((expectedState.phase as? TurnPhase.RequestLlm)?.stream == stream) {
            "Expected state must point to stream ${stream.flowId}."
        }
        require(nextState.phase == TurnPhase.RequestLlm(null) && canTransitionTurnState(expectedState, nextState)) {
            "Next state must clear only the active RequestLlm stream."
        }
        val response = try {
            getConnection().evalLuaScript<String, String, String>(
                LUA_SEAL_TURN_STREAM,
                ScriptOutputType.VALUE,
                arrayOf(
                    keys.turnKey(agentId),
                    keys.watchdogKey,
                    keys.watchdogStatesKey,
                    keys.turnChannel(agentId),
                    streamKey,
                    wakeupChannel,
                    keys.sealedStreamKey(agentId),
                ),
                arrayOf(
                    clockOverride(),
                    agentId.value.toString(),
                    leaseId.value,
                    encodeTurn(expectedState),
                    encodeTurn(nextState),
                    stream.revertClock.value.toString(),
                    stream.turnClock.value.toString(),
                    stream.flowId,
                    stream.mainTrackIndex.toString(),
                    commitIndex.toString(),
                    sealedThrough.toString(),
                    confirmedOffset.toString(),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            if (cause is RedisCommandExecutionException) {
                val message = cause.message
                if (message != null && STORED_JSON_DECODE_ERROR in message) {
                    throw IllegalStateException(
                        "Cannot decode Redis turn data for agentId=${agentId.value}: $message",
                        cause,
                    )
                }
            }
            if (cause.isUnknownRenewalTransportFailure()) {
                return TurnStreamSealResult.Unconfirmed(cause)
            }
            throw cause
        }
        return when (response) {
            "SEALED" -> TurnStreamSealResult.Sealed
            "ALREADY_SEALED" -> TurnStreamSealResult.AlreadySealed
            "FENCED" -> TurnStreamSealResult.FencedRejected
            "MISSING" -> TurnStreamSealResult.StreamMissing
            "CONFLICT" -> TurnStreamSealResult.Rejected("tail_mismatch")
            "CHANGED" -> TurnStreamSealResult.Rejected("state_changed")
            else -> throw IllegalStateException("Unexpected stream seal result: $response")
        }
    }

    override suspend fun closeTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        wakeupChannel: String,
    ): Boolean {
        checkOpen()
        require(flowId.isNotBlank()) { "flowId must not be blank." }
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(wakeupChannel.isNotBlank()) { "wakeupChannel must not be blank." }
        return try {
            requireNotNull(
                getConnection().evalLuaScript<String, String, Long>(
                    LUA_CLOSE_TURN_STREAM,
                    ScriptOutputType.INTEGER,
                    arrayOf(keys.turnKey(agentId), keys.watchdogKey, streamKey, wakeupChannel),
                    arrayOf(clockOverride(), agentId.value.toString(), leaseId.value, flowId),
                ),
            ) == 1L
        } catch (cause: RedisCommandExecutionException) {
            val message = cause.message
            if (message == null || STORED_JSON_DECODE_ERROR !in message) throw cause
            throw IllegalStateException("Cannot decode Redis turn data for agentId=${agentId.value}: $message", cause)
        }
    }

    private fun clockOverride(): String = nowMs?.invoke()?.toString().orEmpty()

    private suspend fun prepareLeaseStart(agentId: AgentId): String {
        val connection = getConnection()
        return requireNotNull(
            connection.evalLuaScript<String, String, String>(
                LUA_PREPARE_LEASE_START,
                ScriptOutputType.VALUE,
                arrayOf(keys.leaseStartKey(agentId), keys.leaseStartSeqKey),
                arrayOf(UUID.randomUUID().toString(), LEASE_START_TTL_MS.toString()),
            ),
        )
    }

    private suspend fun <T : Any> runTurnScript(
        agentId: AgentId,
        script: RedisLuaScript,
        outputType: ScriptOutputType,
        vararg args: String,
        commandId: String = "",
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
        includeLeaseStart: Boolean = false,
    ): T = try {
        val baseKeys = arrayOf(
            keys.turnKey(agentId), keys.controlsKey(agentId), keys.controlsVersionKey(agentId),
            keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey,
            keys.wakeupStreamKey, keys.wakeupQueuedKey(agentId), keys.turnChannel(agentId),
            keys.controlsChannel(agentId), keys.admissionKey(agentId, deduplicationScope, commandId),
            keys.activeTurnsChannel,
            keys.sealedStreamKey(agentId),
            keys.coldTicketsKey(agentId),
        )
        val scriptKeys = if (includeLeaseStart) baseKeys + keys.leaseStartKey(agentId) else baseKeys
        requireNotNull(getConnection().evalLuaScript<String, String, T>(
            script, outputType,
            scriptKeys,
            arrayOf(
                clockOverride(), agentId.value.toString(), leaseTtlMs.toString(), claimTtlMs.toString(),
                RedisTurnWakeups.DEFAULT_MAX_STREAM_LENGTH.toString(), dedupTtlMs.toString(), *args,
            ),
        ))
    } catch (cause: RedisCommandExecutionException) {
        val message = cause.message ?: throw cause
        when {
            STORED_JSON_DECODE_ERROR in message ->
                throw IllegalStateException("Cannot decode Redis turn data for agentId=${agentId.value}: $message", cause)
            CONTROLS_VER_MISSING_NONEMPTY_ERROR in message ->
                throw TurnNotAdmittedException("Controls version is missing for non-empty queue (agentId=${agentId.value}).", cause)
            CONTROLS_VER_MISSING_ERROR in message ->
                throw TurnNotAdmittedException("Controls version is missing before queue mutation (agentId=${agentId.value}).", cause)
            CONTROLS_VER_INVALID_ERROR in message ->
                throw TurnNotAdmittedException("Controls version is corrupted or non-canonical (agentId=${agentId.value}).", cause)
            CONTROLS_VER_OVERFLOW_ERROR in message ->
                throw TurnNotAdmittedException("Controls version reached Long.MAX_VALUE and cannot increment (agentId=${agentId.value}).", cause)
            else -> throw cause
        }
    }

    private suspend fun commands() = getConnection().async()

    private suspend fun getConnection(): StatefulRedisConnection<String, String> {
        checkOpen()
        return sharedClient.connectStrings()
    }

    private fun checkOpen() {
        check(!closed.isCompleted) { "RedisTurnStore is closed." }
    }

    override fun close() {
        closed.complete(Unit)
    }
}
