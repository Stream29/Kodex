package io.github.stream29.kodex.agentturn.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseState
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.ZAddArgs
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

private val logger = KotlinLogging.logger {}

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
    private val nowMs: () -> Long,
) : RedisTurnStoreHandle, MultiplexedRedisTurnStore {
    private val closed = AtomicBoolean(false)
    private val sharedConnectionMutex = Mutex()

    @Volatile
    private var sharedConnection: StatefulRedisConnection<String, String>? = null
    private val pubSubBus = RedisPubSubBus(sharedClient)

    override val activePubSubConnectionCount: Int get() = pubSubBus.activeConnectionCount
    override val activeSubscribedChannelCount: Int get() = pubSubBus.activeChannelCount
    override val activeLocalSubscriberCount: Int get() = pubSubBus.activeSubscriberCount

    override suspend fun startTurn(agentId: AgentId, turnId: String): TurnLease {
        require(turnId.isNotBlank()) { "turnId must not be blank" }
        checkNotClosed()
        val deadlineMs = nowMs() + leaseTtlMs
        val stateJson = encodeTurnLeaseState(TurnLeaseState(turnId = turnId, cancelling = false))
        val result = evalValue(
            LUA_START_TURN,
            arrayOf(keys.turnKey(agentId), keys.watchdogZSetKey()),
            arrayOf(
                keys.watchdogMember(agentId),
                turnId,
                stateJson,
                deadlineMs.toString(),
                keys.turnPubSubChannel(agentId),
                keys.activeLeasesPubSubChannel(),
            ),
        )
        return decodeStartTurnResult(result, agentId, turnId, deadlineMs)
    }

    override suspend fun heartbeatTurn(agentId: AgentId, turnId: String): TurnLease {
        checkNotClosed()
        val deadlineMs = nowMs() + leaseTtlMs
        val result = evalValue(
            LUA_HEARTBEAT_TURN,
            arrayOf(keys.turnKey(agentId), keys.watchdogZSetKey()),
            arrayOf(keys.watchdogMember(agentId), turnId, deadlineMs.toString()),
        )
        if (result != "OK") throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        return TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
    }

    override suspend fun getTurnState(agentId: AgentId): TurnLeaseState? {
        checkNotClosed()
        val vals = getSharedConnection().async()
            .hmget(keys.turnKey(agentId), "turn_id", "cancelling", "state_kind")
            .awaitRedisCancellable()
        val turnId = vals.getOrNull(0)?.takeIf { it.hasValue() }?.value
        val cancellingRaw = vals.getOrNull(1)?.takeIf { it.hasValue() }?.value
        val legacyStateKind = vals.getOrNull(2)?.takeIf { it.hasValue() }?.value
        return decodeTurnHash(turnId, cancellingRaw, legacyStateKind)
    }

    override suspend fun listActiveAgentIds(): Set<AgentId> {
        checkNotClosed()
        val conn = getSharedConnection()
        val members = conn.async().zrange(keys.watchdogZSetKey(), 0L, -1L).awaitRedisCancellable()
        if (members.isEmpty()) return emptySet()
        val parsed = members.mapNotNull { it.toIntOrNull()?.takeIf { id -> id >= 0 }?.let(::AgentId) }
        if (parsed.isEmpty()) return emptySet()

        val futures = parsed.map { agentId ->
            agentId to conn.async().hget(keys.turnKey(agentId), "turn_id")
        }
        val active = LinkedHashSet<AgentId>(parsed.size)
        for ((agentId, future) in futures) {
            val turnId = future.awaitRedisCancellable()
            if (!turnId.isNullOrBlank()) active.add(agentId)
        }
        return active
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnLeaseState?> = flow {
        checkNotClosed()
        pubSubBus.withSubscription(keys.turnPubSubChannel(agentId), 64, BufferOverflow.DROP_OLDEST) { updates ->
            emit(getTurnState(agentId))
            for (event in updates) {
                currentCoroutineContext().ensureActive()
                when (event) {
                    is RedisPubSubEvent.Message -> emit(decodeTurnLeaseState(event.payload))
                    RedisPubSubEvent.Reconnected -> emit(getTurnState(agentId))
                }
            }
        }
    }

    override fun subscribeActiveTurnAgents(): Flow<Set<AgentId>> = flow {
        checkNotClosed()
        pubSubBus.withSubscription(keys.activeLeasesPubSubChannel(), 32, BufferOverflow.DROP_OLDEST) { updates ->
            var lastValid: Set<AgentId>? = null
            suspend fun refreshAndEmit() {
                try {
                    val snapshot = listActiveAgentIds()
                    if (snapshot != lastValid) {
                        lastValid = snapshot
                        emit(snapshot)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (!closed.get()) {
                        logger.warn(e) { "Failed to read active turn agents; retaining last valid snapshot" }
                    }
                }
            }

            // Subscribe-before-read initial snapshot (retry briefly if initial read transiently fails).
            while (lastValid == null) {
                currentCoroutineContext().ensureActive()
                refreshAndEmit()
                if (lastValid == null) {
                    delay(ACTIVE_LEASES_RETRY_DELAY_MS)
                }
            }

            for (_event in updates) {
                currentCoroutineContext().ensureActive()
                refreshAndEmit()
            }
        }
    }

    override suspend fun enqueueControl(agentId: AgentId, control: TurnControl): String {
        validateControl(control)
        checkNotClosed()
        val raw = encodeControl(control)
        val rearmDeadlineMs = nowMs() + claimTtlMs
        val result = evalValue(
            LUA_ENQUEUE_CONTROL,
            arrayOf(
                keys.turnKey(agentId),
                keys.controlsKey(agentId),
                keys.watchdogZSetKey(),
                keys.wakeupStreamKey,
            ),
            arrayOf(
                keys.watchdogMember(agentId),
                control.commandId,
                raw,
                rearmDeadlineMs.toString(),
                keys.controlsPubSubChannel(agentId),
                RedisTurnWakeups.DEFAULT_MAX_STREAM_LENGTH.toString(),
            ),
        )
        return result ?: raw
    }

    override suspend fun enqueueControlIfIdle(agentId: AgentId, control: TurnControl): Boolean {
        validateControl(control)
        checkNotClosed()
        val raw = encodeControl(control)
        val rearmDeadlineMs = nowMs() + claimTtlMs
        return evalInt(
            LUA_ENQUEUE_CONTROL_IF_IDLE,
            arrayOf(
                keys.turnKey(agentId),
                keys.controlsKey(agentId),
                keys.watchdogZSetKey(),
                keys.wakeupStreamKey,
            ),
            arrayOf(
                keys.watchdogMember(agentId),
                control.commandId,
                raw,
                rearmDeadlineMs.toString(),
                keys.controlsPubSubChannel(agentId),
                RedisTurnWakeups.DEFAULT_MAX_STREAM_LENGTH.toString(),
            ),
        ) == 1L
    }

    override suspend fun enqueueScheduleTriggerIfNotRecorded(
        agentId: AgentId,
        receiptKey: String,
        control: TurnControl.Steer,
    ): Boolean {
        require(receiptKey.isNotBlank()) { "receiptKey must not be blank." }
        validateControl(control)
        checkNotClosed()
        val raw = encodeControl(control)
        val rearmDeadlineMs = nowMs() + claimTtlMs
        return evalInt(
            LUA_ENQUEUE_SCHEDULE_TRIGGER,
            arrayOf(
                keys.turnKey(agentId),
                keys.controlsKey(agentId),
                keys.watchdogZSetKey(),
                keys.wakeupStreamKey,
                keys.scheduleReceiptsKey(agentId),
            ),
            arrayOf(
                keys.watchdogMember(agentId),
                control.commandId,
                raw,
                rearmDeadlineMs.toString(),
                keys.controlsPubSubChannel(agentId),
                RedisTurnWakeups.DEFAULT_MAX_STREAM_LENGTH.toString(),
                receiptKey,
            ),
        ) == 1L
    }

    override suspend fun clearScheduleTriggerReceipt(
        agentId: AgentId,
        receiptKey: String,
    ) {
        checkNotClosed()
        getSharedConnection().async().srem(keys.scheduleReceiptsKey(agentId), receiptKey).awaitRedisCancellable()
    }

    override suspend fun signalCancel(agentId: AgentId, expectedTurnId: String?): Boolean {
        checkNotClosed()
        return evalInt(
            LUA_SIGNAL_CANCEL,
            arrayOf(keys.turnKey(agentId)),
            arrayOf(expectedTurnId.orEmpty(), keys.turnPubSubChannel(agentId)),
        ) == 1L
    }

    override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean) =
        releaseTurn(agentId, turnId, if (force) "force" else "idle", nowMs() + claimTtlMs)

    override suspend fun finishTurnAndWake(agentId: AgentId, turnId: String) =
        releaseTurn(agentId, turnId, "wake", nowMs() + claimTtlMs)

    override suspend fun releaseTurnForRecovery(agentId: AgentId, turnId: String) =
        releaseTurn(agentId, turnId, "recover", nowMs())

    private suspend fun releaseTurn(agentId: AgentId, turnId: String, mode: String, deadlineMs: Long) {
        checkNotClosed()
        val result = evalValue(
            LUA_FINISH_TURN,
            arrayOf(
                keys.turnKey(agentId),
                keys.controlsKey(agentId),
                keys.watchdogZSetKey(),
                keys.wakeupStreamKey,
            ),
            arrayOf(
                keys.watchdogMember(agentId),
                turnId,
                keys.turnPubSubChannel(agentId),
                keys.activeLeasesPubSubChannel(),
                mode,
                deadlineMs.toString(),
                RedisTurnWakeups.DEFAULT_MAX_STREAM_LENGTH.toString(),
            ),
        )
        decodeFinishTurnResult(result, agentId, turnId)
    }

    override suspend fun peekControl(agentId: AgentId): TurnControlEnvelope? {
        checkNotClosed()
        val raw = getSharedConnection().async().lindex(keys.controlsKey(agentId), 0L).awaitRedisCancellable()
            ?: return null
        return decodeEnvelopeOrNull(raw)
    }

    override suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope> {
        checkNotClosed()
        return getSharedConnection().async().lrange(keys.controlsKey(agentId), 0L, -1L)
            .awaitRedisCancellable()
            .mapNotNull(::decodeEnvelopeOrNull)
    }

    override fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>> = flow {
        checkNotClosed()
        pubSubBus.withSubscription(keys.controlsPubSubChannel(agentId), 32, BufferOverflow.DROP_OLDEST) { notifications ->
            emit(listControls(agentId))
            for (_event in notifications) {
                currentCoroutineContext().ensureActive()
                emit(listControls(agentId))
            }
        }
    }

    override suspend fun ackControlHead(agentId: AgentId, expectedRaw: String): Boolean {
        checkNotClosed()
        return evalInt(
            LUA_ACK_CONTROL_HEAD,
            arrayOf(keys.controlsKey(agentId)),
            arrayOf(expectedRaw, keys.controlsPubSubChannel(agentId)),
        ) == 1L
    }

    override suspend fun removeControlMatching(agentId: AgentId, targetRaw: String): Boolean {
        checkNotClosed()
        return (evalInt(
            LUA_REMOVE_CONTROL_MATCHING,
            arrayOf(keys.controlsKey(agentId)),
            arrayOf(targetRaw, keys.controlsPubSubChannel(agentId)),
        ) ?: 0L) > 0L
    }

    override suspend fun removeControlsBatch(agentId: AgentId, targetsRaw: List<String>): Int {
        checkNotClosed()
        if (targetsRaw.isEmpty()) return 0
        val args = Array(targetsRaw.size + 1) { if (it == 0) keys.controlsPubSubChannel(agentId) else targetsRaw[it - 1] }
        return (evalInt(LUA_REMOVE_CONTROLS_BATCH, arrayOf(keys.controlsKey(agentId)), args) ?: 0L).toInt()
    }

    override suspend fun pruneControls(agentId: AgentId, maxEpoch: Long): List<TurnControlEnvelope> {
        checkNotClosed()
        return evalMulti(
            LUA_PRUNE_CONTROLS,
            arrayOf(keys.controlsKey(agentId)),
            arrayOf(maxEpoch.toString(), keys.controlsPubSubChannel(agentId)),
        ).mapNotNull { (it as? String)?.let(::decodeEnvelopeOrNull) }
    }

    override suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope> {
        checkNotClosed()
        return evalMulti(
            LUA_CLEAR_CONTROLS,
            arrayOf(keys.controlsKey(agentId)),
            arrayOf(keys.controlsPubSubChannel(agentId)),
        ).mapNotNull { (it as? String)?.let(::decodeEnvelopeOrNull) }
    }

    override suspend fun hasPendingControls(agentId: AgentId): Boolean {
        checkNotClosed()
        return getSharedConnection().async().llen(keys.controlsKey(agentId)).awaitRedisCancellable() > 0L
    }

    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> {
        checkNotClosed()
        val effectiveLimit = if (limit <= 0) 64 else limit
        val now = nowMs()
        val claimUntilMs = now + claimTtlMs
        return evalMulti(
            LUA_CLAIM_EXPIRED_WATCHDOG,
            arrayOf(keys.watchdogZSetKey()),
            arrayOf(
                now.toString(),
                claimUntilMs.toString(),
                effectiveLimit.toString(),
                keys.prefix,
                keys.activeLeasesPubSubChannel(),
            ),
        ).mapNotNull { item ->
            val id = (item as? String)?.toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            WatchdogEntry(agentId = AgentId(id), expectedDeadlineMs = claimUntilMs)
        }
    }

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean {
        checkNotClosed()
        return evalInt(
            LUA_REMOVE_WATCHDOG_IF_CLAIMED,
            arrayOf(
                keys.turnKey(entry.agentId),
                keys.controlsKey(entry.agentId),
                keys.watchdogZSetKey(),
            ),
            arrayOf(keys.watchdogMember(entry.agentId), entry.expectedDeadlineMs.toString()),
        ) == 1L
    }

    override suspend fun deleteAgentState(agentId: AgentId) {
        checkNotClosed()
        evalInt(
            LUA_DELETE_AGENT_STATE,
            arrayOf(
                keys.turnKey(agentId),
                keys.controlsKey(agentId),
                keys.watchdogZSetKey(),
                keys.scheduleReceiptsKey(agentId),
            ),
            arrayOf(
                keys.watchdogMember(agentId),
                keys.turnPubSubChannel(agentId),
                keys.controlsPubSubChannel(agentId),
                keys.activeLeasesPubSubChannel(),
            ),
        )
    }

    override suspend fun reconcileLegacyStateOnStartup() {
        checkNotClosed()
        val removedStreams = runCatching { sharedClient.cleanupLegacyStreamKeys() }
            .onFailure { logger.warn(it) { "Failed to clean up legacy kodex:stream:* keys" } }
            .getOrDefault(0L)
        if (removedStreams > 0L) {
            logger.info { "Cleaned up $removedStreams legacy kodex:stream:* Redis key(s) on startup." }
        }

        val conn = getSharedConnection()
        // 1. Clean incompatible/legacy display-only :turn hashes without touching :controls.
        val turnPattern = "${keys.prefix}:{*}:turn"
        var turnCursor: ScanCursor = ScanCursor.INITIAL
        while (!turnCursor.isFinished) {
            val page = conn.async().scan(
                turnCursor,
                ScanArgs.Builder.matches(turnPattern).limit(200L),
            ).awaitRedisCancellable()
            for (turnKey in page.keys) {
                val vals = conn.async().hmget(turnKey, "turn_id", "cancelling", "state_kind", "stream_key")
                    .awaitRedisCancellable()
                val turnId = vals.getOrNull(0)?.takeIf { it.hasValue() }?.value
                val cancellingRaw = vals.getOrNull(1)?.takeIf { it.hasValue() }?.value
                val legacyKind = vals.getOrNull(2)?.takeIf { it.hasValue() }?.value
                val legacyStreamKey = vals.getOrNull(3)?.takeIf { it.hasValue() }?.value
                if (!legacyStreamKey.isNullOrBlank()) {
                    conn.async().del(legacyStreamKey).awaitRedisCancellable()
                }
                if (turnId.isNullOrBlank()) {
                    conn.async().del(turnKey).awaitRedisCancellable()
                } else if (legacyKind != null || cancellingRaw == null) {
                    val cancelling = if (cancellingRaw == "1" || legacyKind?.endsWith(".Cancelling") == true) "1" else "0"
                    conn.async().hset(turnKey, mapOf("turn_id" to turnId, "cancelling" to cancelling))
                        .awaitRedisCancellable()
                    conn.async().hdel(turnKey, "state_kind", "state_json", "flow_id", "stream_key")
                        .awaitRedisCancellable()
                }
            }
            turnCursor = page
        }

        // 2. Re-arm watchdog for any idle :controls queue containing valid Steer/Resume controls.
        val controlsPattern = "${keys.prefix}:{*}:controls"
        var controlsCursor: ScanCursor = ScanCursor.INITIAL
        val rearmDeadline = (nowMs() + claimTtlMs).toDouble()
        while (!controlsCursor.isFinished) {
            val page = conn.async().scan(
                controlsCursor,
                ScanArgs.Builder.matches(controlsPattern).limit(200L),
            ).awaitRedisCancellable()
            for (controlsKey in page.keys) {
                val member = extractAgentMemberFromControlsKey(controlsKey) ?: continue
                val agentId = member.toIntOrNull()?.takeIf { it >= 0 }?.let(::AgentId) ?: continue
                val items = conn.async().lrange(controlsKey, 0L, -1L).awaitRedisCancellable()
                if (items.isEmpty()) continue
                val hasValidControl = items.any { decodeEnvelopeOrNull(it) != null }
                if (!hasValidControl) continue
                val hasTurn = conn.async().exists(keys.turnKey(agentId)).awaitRedisCancellable() == 1L
                if (!hasTurn) {
                    conn.async().zadd(
                        keys.watchdogZSetKey(),
                        ZAddArgs.Builder.nx(),
                        rearmDeadline,
                        member,
                    ).awaitRedisCancellable()
                }
            }
            controlsCursor = page
        }
    }

    private fun extractAgentMemberFromControlsKey(controlsKey: String): String? {
        val openBrace = controlsKey.indexOf('{')
        val closeBrace = controlsKey.indexOf('}', startIndex = openBrace + 1)
        if (openBrace < 0 || closeBrace <= openBrace + 1) return null
        return controlsKey.substring(openBrace + 1, closeBrace)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        logger.debug { "Closing RedisTurnStore (${sharedClient.config}, keyPrefix=${keys.prefix})" }
        runCatching { pubSubBus.close() }
        sharedConnection?.let { conn ->
            sharedConnection = null
            runCatching { conn.closeAsync() }
        }
        if (ownsClient) {
            runCatching { sharedClient.close() }
        }
    }

    private fun validateControl(control: TurnControl) {
        require(control.commandId.isNotBlank()) { "TurnControl.commandId must not be blank." }
        if (control is TurnControl.Steer) {
            require(control.events.isNotEmpty()) { "TurnControl.Steer must contain at least one event." }
        }
    }

    private suspend fun getSharedConnection(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        sharedConnection?.takeIf { it.isOpen }?.let { return it }
        return sharedConnectionMutex.withLock {
            checkNotClosed()
            sharedConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = sharedClient.connectStrings()
            if (closed.get()) {
                conn.closeAsync()
                throw IllegalStateException("RedisTurnStore is closed.")
            }
            sharedConnection = conn
            conn
        }
    }

    private suspend fun evalValue(script: RedisLuaScript, keys: Array<String>, args: Array<String>): String? =
        getSharedConnection().evalLuaScript(script, ScriptOutputType.VALUE, keys, args)

    private suspend fun evalInt(script: RedisLuaScript, keys: Array<String>, args: Array<String>): Long? =
        getSharedConnection().evalLuaScript(script, ScriptOutputType.INTEGER, keys, args)

    private suspend fun evalMulti(script: RedisLuaScript, keys: Array<String>, args: Array<String>): List<Any?> =
        getSharedConnection().evalLuaScript<String, String, List<Any?>>(script, ScriptOutputType.MULTI, keys, args)
            .orEmpty()

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisTurnStore is closed." }
    }

    private companion object {
        private const val ACTIVE_LEASES_RETRY_DELAY_MS: Long = 200L
    }
}
