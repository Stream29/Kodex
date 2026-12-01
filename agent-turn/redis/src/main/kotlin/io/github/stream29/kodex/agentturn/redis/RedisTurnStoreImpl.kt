package io.github.stream29.kodex.agentturn.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnNotLatestException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.utils.stream.redis.RedisLuaScript
import io.github.stream29.kodex.utils.stream.redis.SharedRedisClient
import io.github.stream29.kodex.utils.stream.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.stream.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.XReadArgs
import io.lettuce.core.XReadArgs.StreamOffset
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val logger = KotlinLogging.logger {}

internal class RedisTurnStoreImpl(
    private val sharedClient: SharedRedisClient,
    private val ownsClient: Boolean,
    private val keys: RedisTurnKeys,
    private val leaseTtlMs: Long,
    private val claimTtlMs: Long,
    private val streamTtlMs: Long,
    private val replyTtlMs: Long,
    private val streamReadBlockMs: Long,
    private val nowMs: () -> Long,
) : TurnStore, MultiplexedRedisTurnStore {
    private val closed = AtomicBoolean(false)
    private val sharedConnectionMutex = Mutex()

    @Volatile
    private var sharedConnection: StatefulRedisConnection<String, String>? = null
    private val activeReaderConnections = ConcurrentHashMap.newKeySet<StatefulRedisConnection<String, String>>()
    private val pubSubMultiplexer = RedisPubSubMultiplexer(sharedClient)

    override val activePubSubConnectionCount: Int get() = pubSubMultiplexer.activeConnectionCount
    override val activeSubscribedChannelCount: Int get() = pubSubMultiplexer.activeChannelCount
    override val activeLocalSubscriberCount: Int get() = pubSubMultiplexer.activeSubscriberCount

    override suspend fun startTurn(agentId: AgentId, turnId: String, initialState: TurnState): TurnLease {
        require(turnId.isNotBlank()) { "turnId must not be blank" }
        require(initialState.isActive) { "initialState must be active, got NotActive" }
        checkNotClosed()
        val deadlineMs = nowMs() + leaseTtlMs
        val stateJson = encodeTurnState(initialState)
        val initialFlowId = (initialState as? TurnState.RequestLlm.Streaming)?.flowId.orEmpty()
        val initialStreamKey = if (initialFlowId.isNotEmpty()) keys.streamKeyForFlow(agentId, initialFlowId) else ""
        val result = evalValue(
            LUA_START_TURN,
            arrayOf(keys.turnKey(agentId), keys.watchdogZSetKey()),
            arrayOf(
                keys.watchdogMember(agentId),
                turnId,
                stateJson,
                initialState.stateKind,
                deadlineMs.toString(),
                keys.turnPubSubChannel(agentId),
                initialFlowId,
                initialStreamKey,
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

    override suspend fun getTurnState(agentId: AgentId): TurnState {
        checkNotClosed()
        return decodeTurnState(getSharedConnection().async().hget(keys.turnKey(agentId), "state_json").awaitRedisCancellable())
    }

    override suspend fun checkTurn(agentId: AgentId, turnId: String): TurnState {
        checkNotClosed()
        val vals = getSharedConnection().async().hmget(keys.turnKey(agentId), "turn_id", "state_json").awaitRedisCancellable()
        val curTurnId = vals.getOrNull(0)?.takeIf { it.hasValue() }?.value
        val stateRaw = vals.getOrNull(1)?.takeIf { it.hasValue() }?.value
        if (curTurnId == null || curTurnId != turnId || stateRaw == null) {
            throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        }
        return decodeTurnState(stateRaw)
    }

    override suspend fun listActiveAgentIds(): Set<AgentId> {
        checkNotClosed()
        val conn = getSharedConnection()
        val members = conn.async().zrange(keys.watchdogZSetKey(), 0L, -1L).awaitRedisCancellable()
        if (members.isEmpty()) return emptySet()
        val parsed = members.mapNotNull { it.toIntOrNull()?.takeIf { id -> id >= 0 }?.let(::AgentId) }
        if (parsed.isEmpty()) return emptySet()

        val futures = parsed.map { agentId -> agentId to conn.async().exists(keys.turnKey(agentId)) }
        val active = LinkedHashSet<AgentId>(parsed.size)
        for ((agentId, future) in futures) {
            if (future.awaitRedisCancellable() == 1L) active.add(agentId)
        }
        return active
    }

    override suspend fun transitionTurnState(
        agentId: AgentId,
        turnId: String,
        expectedKind: String?,
        nextState: TurnState,
    ) {
        require(nextState.isActive) { "Use finishTurn to transition to NotActive" }
        checkNotClosed()
        val nextFlowId = (nextState as? TurnState.RequestLlm.Streaming)?.flowId.orEmpty()
        val nextStreamKey = if (nextFlowId.isNotEmpty()) keys.streamKeyForFlow(agentId, nextFlowId) else ""
        val result = evalValue(
            LUA_TRANSITION_TURN_STATE,
            arrayOf(keys.turnKey(agentId)),
            arrayOf(
                turnId,
                nextState.stateKind,
                encodeTurnState(nextState),
                nextFlowId,
                nextStreamKey,
                keys.turnPubSubChannel(agentId),
                expectedKind.orEmpty(),
            ),
        )
        decodeTransitionResult(result, agentId, turnId, "Turn state mismatch for agent ${agentId.value}")
    }

    override suspend fun openStreaming(
        agentId: AgentId,
        turnId: String,
        epoch: Long,
        latestIndex: Int,
        streamingType: TurnStreamingType,
    ): String {
        checkNotClosed()
        val flowId = UUID.randomUUID().toString()
        val result = evalValue(
            LUA_OPEN_STREAMING,
            arrayOf(keys.turnKey(agentId)),
            arrayOf(
                turnId,
                epoch.toString(),
                latestIndex.toString(),
                streamingType.name,
                flowId,
                keys.streamKeyForFlow(agentId, flowId),
                keys.turnPubSubChannel(agentId),
            ),
        )
        decodeTransitionResult(result, agentId, turnId, "Turn is not in RequestLlm.Streaming")
        return flowId
    }

    override suspend fun appendStreamChunk(agentId: AgentId, turnId: String, flowId: String, chunk: String) {
        checkNotClosed()
        if (chunk.isEmpty()) return
        if (flowId.isBlank()) throw TurnNotLatestException("Blank flowId")
        val result = evalValue(
            LUA_APPEND_STREAM_CHUNK,
            arrayOf(keys.turnKey(agentId), keys.streamKeyForFlow(agentId, flowId)),
            arrayOf(turnId, flowId, chunk, streamTtlMs.toString()),
        )
        decodeAppendStreamResult(result, agentId, turnId, flowId)
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> = flow {
        checkNotClosed()
        pubSubMultiplexer.withSubscription(keys.turnPubSubChannel(agentId), 64, BufferOverflow.DROP_OLDEST) { updates ->
            emit(getTurnState(agentId))
            for (raw in updates) {
                currentCoroutineContext().ensureActive()
                emit(decodeTurnState(raw))
            }
        }
    }

    override fun subscribeStreamChunks(agentId: AgentId, flowId: String): Flow<String> = channelFlow {
        checkNotClosed()
        if (flowId.isBlank()) return@channelFlow
        val streamKey = keys.streamKeyForFlow(agentId, flowId)
        val initialMatches = CompletableDeferred<Boolean>()
        val invalidated = AtomicBoolean(false)
        val readerJob = AtomicReference<Job?>(null)

        val watcherJob = launch {
            var first = true
            try {
                subscribeTurnState(agentId).collect { state ->
                    val matches = state is TurnState.RequestLlm.Streaming && state.flowId == flowId
                    if (first) {
                        first = false
                        initialMatches.complete(matches)
                    }
                    if (!matches) {
                        invalidated.set(true)
                        readerJob.get()?.cancel()
                        throw StreamInvalidatedSignal()
                    }
                }
            } catch (_: StreamInvalidatedSignal) {
                // Normal termination once the streaming flow is no longer active.
            } finally {
                if (!initialMatches.isCompleted) initialMatches.complete(false)
            }
        }

        try {
            if (!initialMatches.await()) return@channelFlow
            val job = launch {
                var blockingConn: StatefulRedisConnection<String, String>? = null
                var lastId = "0-0"
                try {
                    while (!invalidated.get()) {
                        currentCoroutineContext().ensureActive()
                        val conn = blockingConn ?: openBlockingConnection().also { blockingConn = it }
                        val messages = conn.async().xread(
                            XReadArgs.Builder.block(streamReadBlockMs).count(64),
                            StreamOffset.from(streamKey, lastId),
                        ).awaitRedisCancellable(onCancel = { closeBlockingConnection(conn) })
                        if (messages.isNullOrEmpty()) {
                            val latest = getTurnState(agentId)
                            if (latest !is TurnState.RequestLlm.Streaming || latest.flowId != flowId) break
                            continue
                        }
                        for (msg in messages) {
                            lastId = msg.id
                            msg.body["d"]?.let { send(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (!invalidated.get()) throw e
                } catch (e: Throwable) {
                    if (!invalidated.get() && !closed.get()) {
                        logger.warn(e) { "Reading stream buffer failed for agent ${agentId.value} flow $flowId" }
                    }
                } finally {
                    blockingConn?.let(::closeBlockingConnection)
                }
            }
            readerJob.set(job)
            if (invalidated.get()) job.cancel()
            job.join()
        } finally {
            watcherJob.cancel()
        }
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        interruptMode: TurnControlInterruptMode,
    ): String {
        checkNotClosed()
        val raw = encodeControl(control)
        evalInt(
            LUA_ENQUEUE_CONTROL,
            arrayOf(keys.turnKey(agentId), keys.controlsKey(agentId)),
            arrayOf(raw, interruptMode.wireValue, keys.turnPubSubChannel(agentId), keys.controlsPubSubChannel(agentId)),
        )
        return raw
    }

    override suspend fun enqueueControlIfIdle(agentId: AgentId, control: TurnControl): Boolean {
        checkNotClosed()
        val raw = encodeControl(control)
        return evalInt(
            LUA_ENQUEUE_CONTROL_IF_IDLE,
            arrayOf(keys.turnKey(agentId), keys.controlsKey(agentId)),
            arrayOf(raw, keys.controlsPubSubChannel(agentId)),
        ) == 1L
    }

    override suspend fun signalCancel(agentId: AgentId): Boolean {
        checkNotClosed()
        return evalInt(LUA_SIGNAL_CANCEL, arrayOf(keys.turnKey(agentId)), arrayOf(keys.turnPubSubChannel(agentId))) == 1L
    }

    override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean) {
        checkNotClosed()
        val result = evalValue(
            LUA_FINISH_TURN,
            arrayOf(keys.turnKey(agentId), keys.controlsKey(agentId), keys.watchdogZSetKey()),
            arrayOf(keys.watchdogMember(agentId), turnId, keys.turnPubSubChannel(agentId), NOT_ACTIVE_JSON, if (force) "1" else "0"),
        )
        decodeFinishTurnResult(result, agentId, turnId)
    }

    override suspend fun peekControl(agentId: AgentId): TurnControlEnvelope? {
        checkNotClosed()
        return getSharedConnection().async().lindex(keys.controlsKey(agentId), 0L).awaitRedisCancellable()?.let(::decodeEnvelope)
    }

    override suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope> {
        checkNotClosed()
        return getSharedConnection().async().lrange(keys.controlsKey(agentId), 0L, -1L).awaitRedisCancellable().map(::decodeEnvelope)
    }

    override fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>> = flow {
        checkNotClosed()
        pubSubMultiplexer.withSubscription(keys.controlsPubSubChannel(agentId), 32, BufferOverflow.DROP_OLDEST) { notifications ->
            emit(listControls(agentId))
            for (_signal in notifications) {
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
        ).mapNotNull { (it as? String)?.let(::decodeEnvelope) }
    }

    override suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope> {
        checkNotClosed()
        return evalMulti(
            LUA_CLEAR_CONTROLS,
            arrayOf(keys.controlsKey(agentId)),
            arrayOf(keys.controlsPubSubChannel(agentId)),
        ).mapNotNull { (it as? String)?.let(::decodeEnvelope) }
    }

    override suspend fun hasPendingControls(agentId: AgentId): Boolean {
        checkNotClosed()
        return getSharedConnection().async().llen(keys.controlsKey(agentId)).awaitRedisCancellable() > 0L
    }

    override suspend fun publishCommandReply(commandId: String, reply: TurnControlReply) {
        checkNotClosed()
        if (commandId.isBlank()) return
        evalInt(
            LUA_PUBLISH_COMMAND_REPLY,
            arrayOf(keys.cmdReplyKey(commandId)),
            arrayOf(keys.cmdReplyChannel(commandId), encodeReply(reply), replyTtlMs.toString()),
        )
    }

    override suspend fun awaitCommandReply(commandId: String, timeoutMs: Long): TurnControlReply? {
        checkNotClosed()
        if (commandId.isBlank()) return null
        getSharedConnection().async().get(keys.cmdReplyKey(commandId)).awaitRedisCancellable()?.let { return decodeReply(it) }
        if (timeoutMs <= 0L) return null

        return pubSubMultiplexer.withSubscription(keys.cmdReplyChannel(commandId), 1, BufferOverflow.DROP_OLDEST) { replies ->
            getSharedConnection().async().get(keys.cmdReplyKey(commandId)).awaitRedisCancellable()?.let {
                return@withSubscription decodeReply(it)
            }
            val payload = withTimeoutOrNull(timeoutMs) { replies.receiveCatching().getOrNull() } ?: return@withSubscription null
            decodeReply(payload)
        }
    }

    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> {
        checkNotClosed()
        val effectiveLimit = if (limit <= 0) 64 else limit
        val now = nowMs()
        val claimUntilMs = now + claimTtlMs
        return evalMulti(
            LUA_CLAIM_EXPIRED_WATCHDOG,
            arrayOf(keys.watchdogZSetKey()),
            arrayOf(now.toString(), claimUntilMs.toString(), effectiveLimit.toString(), keys.prefix, NOT_ACTIVE_JSON),
        ).mapNotNull { item ->
            val id = (item as? String)?.toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            WatchdogEntry(agentId = AgentId(id), expectedDeadlineMs = claimUntilMs)
        }
    }

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean {
        checkNotClosed()
        return evalInt(
            LUA_REMOVE_WATCHDOG_IF_CLAIMED,
            arrayOf(keys.turnKey(entry.agentId), keys.watchdogZSetKey()),
            arrayOf(keys.watchdogMember(entry.agentId), entry.expectedDeadlineMs.toString()),
        ) == 1L
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        logger.debug { "Closing RedisTurnStore (${sharedClient.config}, keyPrefix=${keys.prefix})" }
        val readerSnapshot = activeReaderConnections.toList()
        activeReaderConnections.clear()
        for (conn in readerSnapshot) runCatching { conn.closeAsync() }
        runCatching { pubSubMultiplexer.close() }
        sharedConnection?.let { conn ->
            sharedConnection = null
            runCatching { conn.closeAsync() }
        }
        if (ownsClient) runCatching { sharedClient.close() }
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

    private suspend fun openBlockingConnection(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        val conn = sharedClient.connectStrings()
        if (closed.get()) {
            conn.closeAsync()
            throw IllegalStateException("RedisTurnStore is closed.")
        }
        activeReaderConnections.add(conn)
        if (closed.get()) {
            activeReaderConnections.remove(conn)
            conn.closeAsync()
            throw IllegalStateException("RedisTurnStore is closed.")
        }
        return conn
    }

    private fun closeBlockingConnection(conn: StatefulRedisConnection<String, String>) {
        if (activeReaderConnections.remove(conn) && conn.isOpen) conn.closeAsync()
    }

    private suspend fun evalValue(script: RedisLuaScript, keys: Array<String>, args: Array<String>): String? =
        getSharedConnection().evalLuaScript(script, ScriptOutputType.VALUE, keys, args)

    private suspend fun evalInt(script: RedisLuaScript, keys: Array<String>, args: Array<String>): Long? =
        getSharedConnection().evalLuaScript(script, ScriptOutputType.INTEGER, keys, args)

    private suspend fun evalMulti(script: RedisLuaScript, keys: Array<String>, args: Array<String>): List<Any?> {
        val raw: List<Any?>? = getSharedConnection().evalLuaScript(script, ScriptOutputType.MULTI, keys, args)
        return raw.orEmpty()
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisTurnStore is closed." }
    }
}

private class StreamInvalidatedSignal : CancellationException("Streaming flow invalidated")
