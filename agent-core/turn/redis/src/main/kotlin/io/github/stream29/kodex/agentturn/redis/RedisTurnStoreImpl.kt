package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PeekedControlEntry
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
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

private const val TURN_ERROR_CHANNEL_CAPACITY: Int = 16

internal interface MultiplexedRedisTurnStore {
    val activePubSubConnectionCount: Int
    val activeSubscribedChannelCount: Int
    val activeLocalSubscriberCount: Int
}

internal class RedisTurnStoreImpl(
    private val sharedClient: SharedRedisClient,
    private val ownsClient: Boolean,
    private val keys: RedisTurnKeys,
    private val leaseTtlMs: Long,
    private val claimTtlMs: Long,
    private val dedupTtlMs: Long,
    private val nowMs: (() -> Long)?,
) : RedisTurnStoreHandle, MultiplexedRedisTurnStore {
    private val closed = CompletableDeferred<Unit>()
    private val pubSubBus = sharedClient.bus

    override val activePubSubConnectionCount: Int get() = pubSubBus.activeConnectionCount
    override val activeSubscribedChannelCount: Int get() = pubSubBus.activeChannelCount
    override val activeLocalSubscriberCount: Int get() = pubSubBus.activeSubscriberCount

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

    override suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease {
        val deadline = runTurnScript<Long>(agentId, LUA_START_TURN, ScriptOutputType.INTEGER, encodeTurn(TurnState.Active(leaseId)))
        if (deadline == 0L) throw TurnAlreadyActiveException()
        if (deadline == -1L) throw TurnRecoveryPendingException()
        return TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun acquireParkedStopLease(agentId: AgentId, leaseId: TurnLeaseId): TurnLease? {
        require(leaseId.isParkedStopLease()) {
            "Parked stop leaseId must start with '$ParkedStopLeasePrefix', got '${leaseId.value}'."
        }
        val state = TurnState.Active(leaseId = leaseId, turnClock = null, phase = TurnPhase.Running)
        val deadline = runTurnScript<Long>(
            agentId,
            LUA_ACQUIRE_PARKED_STOP_LEASE,
            ScriptOutputType.INTEGER,
            encodeTurn(state),
        )
        if (deadline == 0L) return null
        return TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease {
        val deadline = runTurnScript<Long>(agentId, LUA_HEARTBEAT_TURN, ScriptOutputType.INTEGER, leaseId.value)
        if (deadline == 0L) throw TurnInvalidException()
        return TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean =
        when (val result = runTurnScript<String>(agentId, LUA_RELEASE_TURN, ScriptOutputType.VALUE, leaseId.value, "idle")) {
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
    ): TurnReleasePhase =
        when (val result = runTurnScript<String>(
            agentId, LUA_RELEASE_TURN, ScriptOutputType.VALUE,
            leaseId.value, "wake", if (stopSettled) "1" else "0", if (wakeEvenIfIdle) "1" else "0",
        )) {
            "OK_ACTIVE" -> TurnReleasePhase.Active
            "OK_CANCELLING" -> TurnReleasePhase.Cancelling
            "CANCELLING_UNSETTLED" -> throw TurnCancellingException("Turn is cancelling without durable stop settlement")
            "INVALID_TURN" -> throw TurnInvalidException()
            else -> error("Unexpected releaseAndWake result: $result")
        }

    override suspend fun transitionTurnState(agentId: AgentId, expected: TurnState.Active, next: TurnState.Active): Boolean {
        checkOpen()
        if (expected.leaseId != next.leaseId || expected.promptSeq != next.promptSeq ||
            expected.phase is TurnPhase.Cancelling || next.phase is TurnPhase.Cancelling ||
            (expected.turnClock != null && expected.turnClock != next.turnClock)
        ) return false
        return runTurnScript<Long>(
            agentId, LUA_TRANSITION_TURN, ScriptOutputType.INTEGER, encodeTurn(expected), encodeTurn(next),
        ) == 1L
    }

    override suspend fun getTurnState(agentId: AgentId): TurnState {
        val result = runTurnScript<List<String>>(agentId, LUA_GET_TURN, ScriptOutputType.MULTI)
        return if (result.isEmpty()) TurnState.NotActive else decodeTurn(result.single(), agentId, keys.turnKey(agentId))
    }

    override fun activeAgentInvalidations(): Flow<Unit> = flow {
        checkOpen()
        pubSubBus.withSubscription(keys.activeTurnsChannel, Channel.CONFLATED, BufferOverflow.SUSPEND, until = closed) { events ->
            emit(Unit)
            for (event in events) emit(Unit)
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

    override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> {
        checkOpen()
        if (agentIds?.isEmpty() == true) return emptySet()
        val args = buildList((agentIds?.size ?: 0) + 2) {
            add(clockOverride())
            add(keys.prefix)
            agentIds?.forEach { add(it.value.toString()) }
        }.toTypedArray()
        val result = requireNotNull(getConnection().evalLuaScript<String, String, List<String>>(
            LUA_LIST_ACTIVE_AGENTS, ScriptOutputType.MULTI,
            arrayOf(keys.watchdogKey),
            args,
        ))
        return result.mapTo(hashSetOf()) { AgentId(it.toInt()) }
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

    override suspend fun advancePromptSeq(
        agentId: AgentId, leaseId: TurnLeaseId, turnClock: TurnClock, expectedVersion: Long,
    ): Long? {
        val current = getTurnState(agentId) as? TurnState.Active ?: return null
        if (current.leaseId != leaseId || current.turnClock != turnClock || current.phase is TurnPhase.Cancelling ||
            current.promptSeq == Long.MAX_VALUE) return null
        val next = current.copy(promptSeq = current.promptSeq + 1)
        return next.promptSeq.takeIf {
            runTurnScript<Long>(
                agentId, LUA_TRANSITION_TURN, ScriptOutputType.INTEGER,
                encodeTurn(current), encodeTurn(next), expectedVersion.toString(),
            ) == 1L
        }
    }

    private suspend fun ackEntries(
        agentId: AgentId, leaseId: TurnLeaseId, expectedVersion: Long?, vararg pairs: String,
    ): Int {
        val count = runTurnScript<Long>(
            agentId, LUA_ACK_CONTROL, ScriptOutputType.INTEGER, leaseId.value, expectedVersion?.toString().orEmpty(), *pairs,
        )
        if (count < 0) throw TurnInvalidException()
        return count.toInt()
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission =
        ControlAdmission.valueOf(
            runTurnScript(
                agentId, LUA_ENQUEUE_CONTROL, ScriptOutputType.VALUE,
                encodeControl(control), controlFingerprint(control), notAfterMs?.toString().orEmpty(),
                commandId = control.commandId,
                deduplicationScope = deduplicationScope,
            ),
        )

    override suspend fun hasAdmissionRecord(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): Boolean = runTurnScript<Long>(
        agentId,
        LUA_HAS_ADMISSION_RECORD,
        ScriptOutputType.INTEGER,
        commandId = commandId,
        deduplicationScope = deduplicationScope,
    ) == 1L

    override suspend fun peekHeadEntry(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        selection: ControlSelection,
    ): PeekedControlEntry? {
        val result = runTurnScript<List<String>>(
            agentId, LUA_PEEK_HEAD_ENTRY, ScriptOutputType.MULTI,
            leaseId.value, selection.name,
        )
        checkOwnedResult(result.first())
        if (result[2] == "0") return null
        val version = result[1].toLong()
        val index = result[3].toInt()
        val raw = result[4]
        val entry = decodeQueuedControlEntry(raw, index, agentId, keys.controlsKey(agentId))
        return PeekedControlEntry(entry = entry, version = version, selection = selection)
    }

    override suspend fun ackControl(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        rawToken: String,
        expectedVersion: Long?,
        expectedIndex: Int?,
    ): Boolean = ackEntries(agentId, leaseId, expectedVersion, expectedIndex?.toString().orEmpty(), rawToken) == 1

    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean {
        val result = runTurnScript<List<String>>(
            agentId, LUA_DEQUEUE_HEAD, ScriptOutputType.MULTI,
            leaseId.value, claim.selection.name, claim.version.toString(), claim.control.commandId,
            claim.rawToken, claim.index.toString(),
        )
        if (result.single() == "CHANGED") return false
        checkOwnedResult(result.single())
        return true
    }

    private fun checkOwnedResult(result: String?) {
        when (result) {
            "OK" -> Unit
            "INVALID_TURN" -> throw TurnInvalidException()
            "CANCELLING" -> throw TurnCancellingException()
            else -> error("Unexpected owned queue result: $result")
        }
    }

    override suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot {
        val result = runTurnScript<List<String>>(agentId, LUA_LIST_CONTROLS, ScriptOutputType.MULTI)
        val key = keys.controlsKey(agentId)
        return ControlsSnapshot(result.first().toLong(), result.drop(1).map { decodeControl(it, agentId, key) })
    }

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
        val result = runTurnScript<List<String>>(agentId, LUA_LIST_CONTROLS, ScriptOutputType.MULTI)
        val key = keys.controlsKey(agentId)
        val version = result.first().toLong()
        val entries = result.drop(1).mapIndexed { idx, raw -> decodeQueuedControlEntry(raw, idx, agentId, key) }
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
            val raw = runTurnScript<List<String>>(agentId, LUA_LIST_CONTROLS, ScriptOutputType.MULTI)
            val key = keys.controlsKey(agentId)
            val entries = raw.drop(1).mapIndexed { index, token -> decodeValidEntry(token, index, agentId, key) }
            val removed = mutableListOf<TurnControl>()
            val keep = buildString(entries.size) {
                for (entry in entries) {
                    val control = entry.control
                    val epoch = control.targetEpoch
                    if (epoch != null && epoch.value <= oldRevertClock.value) {
                        removed += control
                        append('0')
                    } else {
                        append('1')
                    }
                }
            }
            if (removed.isEmpty()) return emptyList()
            val applied = runTurnScript<Long>(
                agentId, LUA_PRUNE_CONTROLS, ScriptOutputType.INTEGER, raw.first(), keep,
                *entries.map { it.rawToken }.toTypedArray(),
            )
            if (applied == 1L) return removed
        }
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        val payload = TurnControlJson.encodeToString(AgentTurnError.serializer(), AgentTurnError(agentId, error))
        commands().publish(keys.errorChannel, payload).awaitRedisCancellable()
    }

    override fun subscribeTurnErrors(): Flow<AgentTurnError> = flow {
        checkOpen()
        pubSubBus.withSubscription(
            keys.errorChannel,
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
        getConnection().evalLuaScript<String, String, Long>(
            LUA_PUBLISH_HEAD, ScriptOutputType.INTEGER,
            arrayOf(keys.headKey(agentId), keys.headChannel(agentId)),
            arrayOf(head.revertClock.value.toString(), head.headIndex.toString()),
        )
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
            entry.agentId, LUA_WAKE_WATCHDOG, ScriptOutputType.INTEGER, entry.claimId,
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
        runTurnScript<Long>(agentId, LUA_CLEAR_DELETED_AGENT_WORK, ScriptOutputType.INTEGER)
    }

    private suspend fun resolveWatchdog(entry: WatchdogEntry, mode: String): Boolean =
        runTurnScript<Long>(
            entry.agentId, LUA_RESOLVE_WATCHDOG, ScriptOutputType.INTEGER,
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
            "CONFLICT" -> RedisTurnStreamAppendResult.GapOrConflict(response.getOrNull(1) ?: "conflict")
            else -> error("Unexpected stream append result: $response")
        }
    }

    override suspend fun renewTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        retentionMs: Long,
    ): Boolean {
        checkOpen()
        require(flowId.isNotBlank()) { "flowId must not be blank." }
        require(streamKey.isNotBlank()) { "streamKey must not be blank." }
        require(retentionMs > 0L) { "retentionMs must be positive, got $retentionMs." }
        return try {
            requireNotNull(
                getConnection().evalLuaScript<String, String, Long>(
                    LUA_RENEW_TURN_STREAM,
                    ScriptOutputType.INTEGER,
                    arrayOf(keys.turnKey(agentId), keys.watchdogKey, streamKey),
                    arrayOf(clockOverride(), agentId.value.toString(), leaseId.value, flowId, retentionMs.toString()),
                ),
            ) == 1L
        } catch (cause: RedisCommandExecutionException) {
            val message = cause.message
            if (message == null || STORED_JSON_DECODE_ERROR !in message) throw cause
            throw IllegalStateException("Cannot decode Redis turn data for agentId=${agentId.value}: $message", cause)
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

    private suspend fun <T : Any> runTurnScript(
        agentId: AgentId,
        script: RedisLuaScript,
        outputType: ScriptOutputType,
        vararg args: String,
        commandId: String = "",
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
    ): T = try {
        requireNotNull(getConnection().evalLuaScript<String, String, T>(
            script, outputType,
            arrayOf(
                keys.turnKey(agentId), keys.controlsKey(agentId), keys.controlsVersionKey(agentId),
                keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey,
                keys.wakeupStreamKey, keys.wakeupQueuedKey(agentId), keys.turnChannel(agentId),
                keys.controlsChannel(agentId), keys.admissionKey(agentId, deduplicationScope, commandId),
                keys.legacyAdmissionKey(agentId, commandId),
                keys.activeTurnsChannel,
            ),
            arrayOf(
                clockOverride(), agentId.value.toString(), leaseTtlMs.toString(), claimTtlMs.toString(),
                RedisTurnWakeups.DEFAULT_MAX_STREAM_LENGTH.toString(), dedupTtlMs.toString(), *args,
            ),
        ))
    } catch (cause: RedisCommandExecutionException) {
        val message = cause.message
        if (message == null || STORED_JSON_DECODE_ERROR !in message) throw cause
        throw IllegalStateException("Cannot decode Redis turn data for agentId=${agentId.value}: $message", cause)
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
        if (closed.complete(Unit) && ownsClient) sharedClient.close()
    }
}
