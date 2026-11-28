package io.github.stream29.kodex.agentturn.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnNotLatestException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStateMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnSteeredException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.StaticCredentialsProvider
import io.lettuce.core.XReadArgs
import io.lettuce.core.XReadArgs.StreamOffset
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val logger = KotlinLogging.logger {}

public actual fun RedisTurnStore(
    config: RedisTurnStoreConfig,
    nowMs: () -> Long,
): TurnStore = RedisTurnStoreImpl(config = config, nowMs = nowMs)

@Serializable
private data class RedisTurnStateWire(
    val kind: String,
    val epoch: Long = 0L,
    val latestIndex: Int = -1,
    val streamingType: String? = null,
    val flowId: String? = null,
)

private fun TurnState.toWire(): RedisTurnStateWire = when (this) {
    TurnState.NotActive -> RedisTurnStateWire(kind = TurnState.KIND_NOT_ACTIVE)
    is TurnState.RequestLlm.Streaming -> RedisTurnStateWire(
        kind = TurnState.KIND_REQUEST_LLM_STREAMING,
        epoch = epoch,
        latestIndex = latestIndex,
        streamingType = streamingType?.name,
        flowId = flowId?.takeIf { it.isNotEmpty() },
    )
    is TurnState.RequestLlm.Steered -> RedisTurnStateWire(
        kind = TurnState.KIND_REQUEST_LLM_STEERED,
        epoch = epoch,
        latestIndex = latestIndex,
    )
    is TurnState.RequestLlm.Cancelling -> RedisTurnStateWire(
        kind = TurnState.KIND_REQUEST_LLM_CANCELLING,
        epoch = epoch,
        latestIndex = latestIndex,
    )
    is TurnState.ExecuteTool.Dispatched -> RedisTurnStateWire(
        kind = TurnState.KIND_EXECUTE_TOOL_DISPATCHED,
        epoch = epoch,
        latestIndex = latestIndex,
    )
    is TurnState.ExecuteTool.Executing -> RedisTurnStateWire(
        kind = TurnState.KIND_EXECUTE_TOOL_EXECUTING,
        epoch = epoch,
        latestIndex = latestIndex,
    )
    is TurnState.ExecuteTool.Cancelling -> RedisTurnStateWire(
        kind = TurnState.KIND_EXECUTE_TOOL_CANCELLING,
        epoch = epoch,
        latestIndex = latestIndex,
    )
    is TurnState.Compacting.Running -> RedisTurnStateWire(
        kind = TurnState.KIND_COMPACTING_RUNNING,
        epoch = epoch,
        latestIndex = latestIndex,
    )
    is TurnState.Compacting.Cancelling -> RedisTurnStateWire(
        kind = TurnState.KIND_COMPACTING_CANCELLING,
        epoch = epoch,
        latestIndex = latestIndex,
    )
}

private fun RedisTurnStateWire.toTurnState(): TurnState = when (kind) {
    TurnState.KIND_NOT_ACTIVE -> TurnState.NotActive
    TurnState.KIND_REQUEST_LLM_STREAMING -> TurnState.RequestLlm.Streaming(
        epoch = epoch,
        latestIndex = latestIndex,
        streamingType = streamingType?.takeIf { it.isNotEmpty() }?.let { TurnStreamingType.valueOf(it) },
        flowId = flowId?.takeIf { it.isNotEmpty() },
    )
    TurnState.KIND_REQUEST_LLM_STEERED -> TurnState.RequestLlm.Steered(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    TurnState.KIND_REQUEST_LLM_CANCELLING -> TurnState.RequestLlm.Cancelling(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    TurnState.KIND_EXECUTE_TOOL_DISPATCHED -> TurnState.ExecuteTool.Dispatched(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    TurnState.KIND_EXECUTE_TOOL_EXECUTING -> TurnState.ExecuteTool.Executing(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    TurnState.KIND_EXECUTE_TOOL_CANCELLING -> TurnState.ExecuteTool.Cancelling(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    TurnState.KIND_COMPACTING_RUNNING -> TurnState.Compacting.Running(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    TurnState.KIND_COMPACTING_CANCELLING -> TurnState.Compacting.Cancelling(
        epoch = epoch,
        latestIndex = latestIndex,
    )
    else -> throw IllegalStateException("Unknown TurnState kind in Redis: $kind")
}

private fun encodeTurnState(state: TurnState): String =
    TurnControlJson.encodeToString(RedisTurnStateWire.serializer(), state.toWire())

private fun decodeTurnState(raw: String?): TurnState {
    if (raw.isNullOrBlank()) return TurnState.NotActive
    return TurnControlJson.decodeFromString(RedisTurnStateWire.serializer(), raw).toTurnState()
}

private fun encodeControl(control: TurnControl): String =
    TurnControlJson.encodeToString(TurnControl.serializer(), control)

private fun decodeEnvelope(raw: String): TurnControlEnvelope =
    TurnControlEnvelope(
        raw = raw,
        control = TurnControlJson.decodeFromString(TurnControl.serializer(), raw),
    )

private val NOT_ACTIVE_JSON: String = encodeTurnState(TurnState.NotActive)

private class RedisTurnStoreImpl(
    private val config: RedisTurnStoreConfig,
    private val nowMs: () -> Long,
) : TurnStore {
    private val keyPrefix: String = config.keyPrefix.trimEnd(':')
    private val redisUri: RedisURI = buildRedisUri(config)
    private val client: RedisClient = RedisClient.create(redisUri)
    private val closed = AtomicBoolean(false)
    private val sharedConnectionMutex = Mutex()

    @Volatile
    private var sharedConnection: StatefulRedisConnection<String, String>? = null
    private val activeReaderConnections = ConcurrentHashMap.newKeySet<StatefulRedisConnection<String, String>>()
    private val activePubSubConnections = ConcurrentHashMap.newKeySet<StatefulRedisPubSubConnection<String, String>>()

    private fun agentPrefix(agentId: AgentId): String = "$keyPrefix:{${agentId.value}}"
    private fun turnKey(agentId: AgentId): String = "${agentPrefix(agentId)}:turn"
    private fun controlsKey(agentId: AgentId): String = "${agentPrefix(agentId)}:controls"
    private fun controlsPubSubChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:controls_events"
    private fun turnPubSubChannel(agentId: AgentId): String = "${agentPrefix(agentId)}:turn_events"
    private fun streamKeyForFlow(agentId: AgentId, flowId: String): String = "${agentPrefix(agentId)}:stream:$flowId"
    private fun watchdogZSetKey(): String = "$keyPrefix:watchdog:active_turns"
    private fun watchdogMember(agentId: AgentId): String = agentId.value.toString()
    private fun cmdReplyChannel(commandId: String): String = "$keyPrefix:cmd_reply:$commandId"
    private fun cmdReplyKey(commandId: String): String = "$keyPrefix:cmd_reply_val:$commandId"

    override suspend fun startTurn(
        agentId: AgentId,
        turnId: String,
        initialState: TurnState,
    ): TurnLease {
        require(turnId.isNotBlank()) { "turnId must not be blank" }
        require(initialState.isActive) { "initialState must be active, got NotActive" }
        checkNotClosed()
        val deadlineMs = nowMs() + config.leaseTtlMs
        val stateJson = encodeTurnState(initialState)
        val initialFlowId = (initialState as? TurnState.RequestLlm.Streaming)?.flowId.orEmpty()
        val initialStreamKey = if (initialFlowId.isNotEmpty()) streamKeyForFlow(agentId, initialFlowId) else ""
        val result = evalScript<String>(
            script = LUA_START_TURN,
            outputType = ScriptOutputType.VALUE,
            keys = arrayOf(turnKey(agentId), watchdogZSetKey()),
            args = arrayOf(
                watchdogMember(agentId),
                turnId,
                stateJson,
                initialState.stateKind,
                deadlineMs.toString(),
                turnPubSubChannel(agentId),
                initialFlowId,
                initialStreamKey,
            ),
        )
        return when (result) {
            "OK" -> TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
            "ALREADY_ACTIVE" -> throw TurnAlreadyActiveException("Active turn already exists for agent ${agentId.value}")
            else -> throw IllegalStateException("Unexpected startTurn result: $result")
        }
    }

    override suspend fun heartbeatTurn(agentId: AgentId, turnId: String): TurnLease {
        checkNotClosed()
        val deadlineMs = nowMs() + config.leaseTtlMs
        val result = evalScript<String>(
            script = LUA_HEARTBEAT_TURN,
            outputType = ScriptOutputType.VALUE,
            keys = arrayOf(turnKey(agentId), watchdogZSetKey()),
            args = arrayOf(watchdogMember(agentId), turnId, deadlineMs.toString()),
        )
        if (result != "OK") {
            throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        }
        return TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
    }

    override suspend fun getTurnState(agentId: AgentId): TurnState {
        checkNotClosed()
        val raw = getSharedConnection().async().hget(turnKey(agentId), "state_json").awaitCancellable()
        return decodeTurnState(raw)
    }

    override suspend fun checkTurn(agentId: AgentId, turnId: String): TurnState {
        checkNotClosed()
        val vals = getSharedConnection().async().hmget(turnKey(agentId), "turn_id", "state_json").awaitCancellable()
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
        val members = conn.async().zrange(watchdogZSetKey(), 0L, -1L).awaitCancellable()
        if (members.isEmpty()) return emptySet()

        val parsed = members.mapNotNull { member ->
            member.toIntOrNull()?.takeIf { it >= 0 }?.let { AgentId(it) }
        }
        if (parsed.isEmpty()) return emptySet()

        val futures = parsed.map { agentId ->
            agentId to conn.async().exists(turnKey(agentId))
        }
        val active = LinkedHashSet<AgentId>(parsed.size)
        for ((agentId, future) in futures) {
            if (future.awaitCancellable() == 1L) {
                active.add(agentId)
            }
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
        val nextStreamKey = if (nextFlowId.isNotEmpty()) streamKeyForFlow(agentId, nextFlowId) else ""
        val result = evalScript<String>(
            script = LUA_TRANSITION_TURN_STATE,
            outputType = ScriptOutputType.VALUE,
            keys = arrayOf(turnKey(agentId)),
            args = arrayOf(
                turnId,
                nextState.stateKind,
                encodeTurnState(nextState),
                nextFlowId,
                nextStreamKey,
                turnPubSubChannel(agentId),
                expectedKind.orEmpty(),
            ),
        )
        when (result) {
            "OK" -> Unit
            "CANCELLING" -> throw TurnCancellingException("Turn $turnId is cancelling")
            "STEERED" -> throw TurnSteeredException("Turn $turnId was steered")
            "STATE_MISMATCH" -> throw TurnStateMismatchException("Turn state mismatch for agent ${agentId.value}")
            else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        }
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
        val streamKey = streamKeyForFlow(agentId, flowId)
        val result = evalScript<String>(
            script = LUA_OPEN_STREAMING,
            outputType = ScriptOutputType.VALUE,
            keys = arrayOf(turnKey(agentId)),
            args = arrayOf(
                turnId,
                epoch.toString(),
                latestIndex.toString(),
                streamingType.name,
                flowId,
                streamKey,
                turnPubSubChannel(agentId),
            ),
        )
        return when (result) {
            "OK" -> flowId
            "CANCELLING" -> throw TurnCancellingException("Turn $turnId is cancelling")
            "STEERED" -> throw TurnSteeredException("Turn $turnId was steered")
            "STATE_MISMATCH" -> throw TurnStateMismatchException("Turn is not in RequestLlm.Streaming")
            else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        }
    }

    override suspend fun appendStreamChunk(
        agentId: AgentId,
        turnId: String,
        flowId: String,
        chunk: String,
    ) {
        checkNotClosed()
        if (chunk.isEmpty()) return
        if (flowId.isBlank()) throw TurnNotLatestException("Blank flowId")
        val streamKey = streamKeyForFlow(agentId, flowId)
        val result = evalScript<String>(
            script = LUA_APPEND_STREAM_CHUNK,
            outputType = ScriptOutputType.VALUE,
            keys = arrayOf(turnKey(agentId), streamKey),
            args = arrayOf(turnId, flowId, chunk, config.streamTtlMs.toString()),
        )
        when (result) {
            "OK" -> Unit
            "CANCELLING" -> throw TurnCancellingException("Turn $turnId is cancelling")
            "STEERED" -> throw TurnSteeredException("Turn $turnId was steered")
            "NOT_LATEST" -> throw TurnNotLatestException("Streaming flow $flowId is not latest")
            else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        }
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> = flow {
        checkNotClosed()
        val channelName = turnPubSubChannel(agentId)
        val updates = Channel<String>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val pubSub = openPubSubConnection()
        val listener = object : RedisPubSubAdapter<String, String>() {
            override fun message(channel: String, message: String) {
                if (channel == channelName) {
                    updates.trySend(message)
                }
            }
        }
        try {
            pubSub.addListener(listener)
            pubSub.async().subscribe(channelName).awaitCancellable()

            val initial = getTurnState(agentId)
            emit(initial)

            for (raw in updates) {
                currentCoroutineContext().ensureActive()
                emit(decodeTurnState(raw))
            }
        } finally {
            updates.close()
            pubSub.removeListener(listener)
            closePubSubConnection(pubSub)
        }
    }

    override fun subscribeStreamChunks(agentId: AgentId, flowId: String): Flow<String> = channelFlow {
        checkNotClosed()
        if (flowId.isBlank()) return@channelFlow
        val streamKey = streamKeyForFlow(agentId, flowId)

        val initialMatches = CompletableDeferred<Boolean>()
        val invalidated = AtomicBoolean(false)
        val readerJob = AtomicReference<kotlinx.coroutines.Job?>(null)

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
                if (!initialMatches.isCompleted) {
                    initialMatches.complete(false)
                }
            }
        }

        try {
            if (!initialMatches.await()) {
                return@channelFlow
            }

            val job = launch {
                var blockingConn: StatefulRedisConnection<String, String>? = null
                var lastId = "0-0"
                try {
                    while (!invalidated.get()) {
                        currentCoroutineContext().ensureActive()
                        val conn = blockingConn ?: openBlockingConnection().also { blockingConn = it }
                        val messages = conn.async().xread(
                            XReadArgs.Builder.block(config.streamReadBlockMs).count(64),
                            StreamOffset.from(streamKey, lastId),
                        ).awaitCancellable(
                            onCancel = {
                                closeBlockingConnection(conn)
                            },
                        )
                        if (messages.isNullOrEmpty()) {
                            val latest = getTurnState(agentId)
                            if (latest !is TurnState.RequestLlm.Streaming || latest.flowId != flowId) {
                                break
                            }
                            continue
                        }
                        for (msg in messages) {
                            lastId = msg.id
                            val chunk = msg.body["d"]
                            if (chunk != null) {
                                send(chunk)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    if (!invalidated.get()) throw e
                } catch (e: Throwable) {
                    if (!invalidated.get() && !closed.get()) {
                        logger.warn(e) { "Reading stream buffer failed for agent ${agentId.value} flow $flowId" }
                    }
                } finally {
                    blockingConn?.let { closeBlockingConnection(it) }
                }
            }
            readerJob.set(job)
            if (invalidated.get()) {
                job.cancel()
            }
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
        evalScript<Long>(
            script = LUA_ENQUEUE_CONTROL,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(turnKey(agentId), controlsKey(agentId)),
            args = arrayOf(
                raw,
                interruptMode.wireValue,
                turnPubSubChannel(agentId),
                controlsPubSubChannel(agentId),
            ),
        )
        return raw
    }

    override suspend fun enqueueControlIfIdle(agentId: AgentId, control: TurnControl): Boolean {
        checkNotClosed()
        val raw = encodeControl(control)
        val result = evalScript<Long>(
            script = LUA_ENQUEUE_CONTROL_IF_IDLE,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(turnKey(agentId), controlsKey(agentId)),
            args = arrayOf(raw, controlsPubSubChannel(agentId)),
        )
        return result == 1L
    }

    override suspend fun signalCancel(agentId: AgentId): Boolean {
        checkNotClosed()
        val result = evalScript<Long>(
            script = LUA_SIGNAL_CANCEL,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(turnKey(agentId)),
            args = arrayOf(turnPubSubChannel(agentId)),
        )
        return result == 1L
    }

    override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean) {
        checkNotClosed()
        val result = evalScript<String>(
            script = LUA_FINISH_TURN,
            outputType = ScriptOutputType.VALUE,
            keys = arrayOf(turnKey(agentId), controlsKey(agentId), watchdogZSetKey()),
            args = arrayOf(
                watchdogMember(agentId),
                turnId,
                turnPubSubChannel(agentId),
                NOT_ACTIVE_JSON,
                if (force) "1" else "0",
            ),
        )
        when (result) {
            "OK" -> Unit
            "HAS_CONTROLS" -> throw TurnHasPendingControlsException(
                "Pending control commands remain for agent ${agentId.value}",
            )
            else -> throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
        }
    }

    override suspend fun peekControl(agentId: AgentId): TurnControlEnvelope? {
        checkNotClosed()
        val raw = getSharedConnection().async().lindex(controlsKey(agentId), 0L).awaitCancellable() ?: return null
        return decodeEnvelope(raw)
    }

    override suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope> {
        checkNotClosed()
        val rawItems = getSharedConnection().async().lrange(controlsKey(agentId), 0L, -1L).awaitCancellable()
        return rawItems.map { decodeEnvelope(it) }
    }

    override fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>> = flow {
        checkNotClosed()
        val channelName = controlsPubSubChannel(agentId)
        val notifications = Channel<Unit>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val pubSub = openPubSubConnection()
        val listener = object : RedisPubSubAdapter<String, String>() {
            override fun message(channel: String, message: String) {
                if (channel == channelName) {
                    notifications.trySend(Unit)
                }
            }
        }
        try {
            pubSub.addListener(listener)
            pubSub.async().subscribe(channelName).awaitCancellable()

            emit(listControls(agentId))

            for (_signal in notifications) {
                currentCoroutineContext().ensureActive()
                emit(listControls(agentId))
            }
        } finally {
            notifications.close()
            pubSub.removeListener(listener)
            closePubSubConnection(pubSub)
        }
    }

    override suspend fun ackControlHead(agentId: AgentId, expectedRaw: String): Boolean {
        checkNotClosed()
        val result = evalScript<Long>(
            script = LUA_ACK_CONTROL_HEAD,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(controlsKey(agentId)),
            args = arrayOf(expectedRaw, controlsPubSubChannel(agentId)),
        )
        return result == 1L
    }

    override suspend fun removeControlMatching(agentId: AgentId, targetRaw: String): Boolean {
        checkNotClosed()
        val result = evalScript<Long>(
            script = LUA_REMOVE_CONTROL_MATCHING,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(controlsKey(agentId)),
            args = arrayOf(targetRaw, controlsPubSubChannel(agentId)),
        )
        return (result ?: 0L) > 0L
    }

    override suspend fun removeControlsBatch(agentId: AgentId, targetsRaw: List<String>): Int {
        checkNotClosed()
        if (targetsRaw.isEmpty()) return 0
        val args = Array(targetsRaw.size + 1) { index ->
            if (index == 0) controlsPubSubChannel(agentId) else targetsRaw[index - 1]
        }
        val result = evalScript<Long>(
            script = LUA_REMOVE_CONTROLS_BATCH,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(controlsKey(agentId)),
            args = args,
        )
        return (result ?: 0L).toInt()
    }

    override suspend fun pruneControls(agentId: AgentId, maxEpoch: Long): List<TurnControlEnvelope> {
        checkNotClosed()
        val removedRaw = evalScript<List<Any?>>(
            script = LUA_PRUNE_CONTROLS,
            outputType = ScriptOutputType.MULTI,
            keys = arrayOf(controlsKey(agentId)),
            args = arrayOf(maxEpoch.toString(), controlsPubSubChannel(agentId)),
        ).orEmpty()
        return removedRaw.mapNotNull { (it as? String)?.let(::decodeEnvelope) }
    }

    override suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope> {
        checkNotClosed()
        val removedRaw = evalScript<List<Any?>>(
            script = LUA_CLEAR_CONTROLS,
            outputType = ScriptOutputType.MULTI,
            keys = arrayOf(controlsKey(agentId)),
            args = arrayOf(controlsPubSubChannel(agentId)),
        ).orEmpty()
        return removedRaw.mapNotNull { (it as? String)?.let(::decodeEnvelope) }
    }

    override suspend fun hasPendingControls(agentId: AgentId): Boolean {
        checkNotClosed()
        val len = getSharedConnection().async().llen(controlsKey(agentId)).awaitCancellable()
        return len > 0L
    }

    override suspend fun publishCommandReply(commandId: String, reply: TurnControlReply) {
        checkNotClosed()
        if (commandId.isBlank()) return
        val payload = TurnControlJson.encodeToString(TurnControlReply.serializer(), reply)
        evalScript<Long>(
            script = LUA_PUBLISH_COMMAND_REPLY,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(cmdReplyKey(commandId)),
            args = arrayOf(cmdReplyChannel(commandId), payload, config.replyTtlMs.toString()),
        )
    }

    override suspend fun awaitCommandReply(commandId: String, timeoutMs: Long): TurnControlReply? {
        checkNotClosed()
        if (commandId.isBlank()) return null

        // Fast path: check cached reply before opening a Pub/Sub connection.
        getSharedConnection().async().get(cmdReplyKey(commandId)).awaitCancellable()?.let { raw ->
            return TurnControlJson.decodeFromString(TurnControlReply.serializer(), raw)
        }
        if (timeoutMs <= 0L) return null

        val channelName = cmdReplyChannel(commandId)
        val received = CompletableDeferred<String>()
        val pubSub = openPubSubConnection()
        val listener = object : RedisPubSubAdapter<String, String>() {
            override fun message(channel: String, message: String) {
                if (channel == channelName) {
                    received.complete(message)
                }
            }
        }
        return try {
            pubSub.addListener(listener)
            pubSub.async().subscribe(channelName).awaitCancellable()

            // Re-check after subscribing to close the race window between initial GET and SUBSCRIBE.
            getSharedConnection().async().get(cmdReplyKey(commandId)).awaitCancellable()?.let { raw ->
                return TurnControlJson.decodeFromString(TurnControlReply.serializer(), raw)
            }

            val payload = withTimeoutOrNull(timeoutMs) {
                received.await()
            } ?: return null
            TurnControlJson.decodeFromString(TurnControlReply.serializer(), payload)
        } finally {
            pubSub.removeListener(listener)
            closePubSubConnection(pubSub)
        }
    }

    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> {
        checkNotClosed()
        val effectiveLimit = if (limit <= 0) 64 else limit
        val now = nowMs()
        val claimUntilMs = now + config.claimTtlMs
        val members = evalScript<List<Any?>>(
            script = LUA_CLAIM_EXPIRED_WATCHDOG,
            outputType = ScriptOutputType.MULTI,
            keys = arrayOf(watchdogZSetKey()),
            args = arrayOf(
                now.toString(),
                claimUntilMs.toString(),
                effectiveLimit.toString(),
                keyPrefix,
                NOT_ACTIVE_JSON,
            ),
        ).orEmpty()
        return members.mapNotNull { item ->
            val member = item as? String ?: return@mapNotNull null
            val id = member.toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            WatchdogEntry(agentId = AgentId(id), expectedDeadlineMs = claimUntilMs)
        }
    }

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean {
        checkNotClosed()
        val result = evalScript<Long>(
            script = LUA_REMOVE_WATCHDOG_IF_CLAIMED,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(turnKey(entry.agentId), watchdogZSetKey()),
            args = arrayOf(watchdogMember(entry.agentId), entry.expectedDeadlineMs.toString()),
        )
        return result == 1L
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        logger.debug { "Closing RedisTurnStore ($config)" }
        val readerSnapshot = activeReaderConnections.toList()
        activeReaderConnections.clear()
        for (conn in readerSnapshot) {
            runCatching { conn.closeAsync() }
        }
        val pubSubSnapshot = activePubSubConnections.toList()
        activePubSubConnections.clear()
        for (conn in pubSubSnapshot) {
            runCatching { conn.closeAsync() }
        }
        sharedConnection?.let { conn ->
            sharedConnection = null
            runCatching { conn.close() }
        }
        runCatching { client.shutdown(Duration.ZERO, SHUTDOWN_TIMEOUT) }
    }

    private suspend fun getSharedConnection(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        sharedConnection?.takeIf { it.isOpen }?.let { return it }
        return sharedConnectionMutex.withLock {
            checkNotClosed()
            sharedConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = client.connectAsync(StringCodec.UTF8, redisUri).awaitCancellable()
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
        val conn = client.connectAsync(StringCodec.UTF8, redisUri).awaitCancellable()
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
        if (activeReaderConnections.remove(conn) && conn.isOpen) {
            conn.closeAsync()
        }
    }

    private suspend fun openPubSubConnection(): StatefulRedisPubSubConnection<String, String> {
        checkNotClosed()
        val conn = client.connectPubSubAsync(StringCodec.UTF8, redisUri).awaitCancellable()
        if (closed.get()) {
            conn.closeAsync()
            throw IllegalStateException("RedisTurnStore is closed.")
        }
        activePubSubConnections.add(conn)
        if (closed.get()) {
            activePubSubConnections.remove(conn)
            conn.closeAsync()
            throw IllegalStateException("RedisTurnStore is closed.")
        }
        return conn
    }

    private fun closePubSubConnection(conn: StatefulRedisPubSubConnection<String, String>) {
        if (activePubSubConnections.remove(conn) && conn.isOpen) {
            conn.closeAsync()
        }
    }

    private suspend fun <T> evalScript(
        script: LuaScript,
        outputType: ScriptOutputType,
        keys: Array<String>,
        args: Array<String>,
    ): T? {
        val conn = getSharedConnection()
        return try {
            conn.async().evalsha<T>(script.sha1, outputType, keys, *args).awaitCancellable()
        } catch (_: RedisNoScriptException) {
            conn.async().eval<T>(script.source, outputType, keys, *args).awaitCancellable()
        }
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisTurnStore is closed." }
    }
}

private class StreamInvalidatedSignal : CancellationException("Streaming flow invalidated")

private class LuaScript(val source: String) {
    val sha1: String = MessageDigest.getInstance("SHA-1")
        .digest(source.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
}

private fun buildRedisUri(config: RedisTurnStoreConfig): RedisURI {
    val uri = RedisURI.create(config.uri)
    if (config.username != null || config.password != null) {
        uri.credentialsProvider = StaticCredentialsProvider(
            config.username,
            config.password?.toCharArray(),
        )
    }
    return uri
}

private suspend fun <T> CompletionStage<T>.awaitCancellable(
    onCancel: (() -> Unit)? = null,
): T = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        if (this is Future<*>) {
            cancel(false)
        }
        onCancel?.invoke()
    }
    whenComplete { value, error ->
        if (cont.isActive) {
            if (error != null) {
                cont.resumeWithException(unwrapFutureError(error))
            } else {
                cont.resume(value)
            }
        }
    }
}

private fun unwrapFutureError(error: Throwable): Throwable {
    var current = error
    while ((current is CompletionException || current is ExecutionException) && current.cause != null) {
        current = current.cause!!
    }
    return current
}

private val SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(2)

private val LUA_START_TURN = LuaScript(
    """
    local turnKey = KEYS[1]
    local watchdogKey = KEYS[2]
    local member, turnId, stateJson, stateKind = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
    local deadlineMs, pubChannel, flowId, streamKey = tonumber(ARGV[5]), ARGV[6], ARGV[7], ARGV[8]

    if redis.call('EXISTS', turnKey) == 1 then return 'ALREADY_ACTIVE' end

    redis.call('HSET', turnKey, 'turn_id', turnId, 'state_kind', stateKind, 'state_json', stateJson, 'flow_id', flowId, 'stream_key', streamKey)
    redis.call('ZADD', watchdogKey, deadlineMs, member)
    redis.call('PUBLISH', pubChannel, stateJson)
    return 'OK'
    """.trimIndent(),
)

private val LUA_HEARTBEAT_TURN = LuaScript(
    """
    local curTurnId = redis.call('HGET', KEYS[1], 'turn_id')
    if not curTurnId or curTurnId ~= ARGV[2] then return 'INVALID_TURN' end
    redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), ARGV[1])
    return 'OK'
    """.trimIndent(),
)

private val LUA_TRANSITION_TURN_STATE = LuaScript(
    """
    local turnKey = KEYS[1]
    local turnId, nextKind, nextJson, nextFlowId, nextStreamKey, pubChannel, expectedKind = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5], ARGV[6], ARGV[7]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind == 'RequestLlm.Cancelling' or curKind == 'ExecuteTool.Cancelling' or curKind == 'Compacting.Cancelling' then
      return 'CANCELLING'
    end
    if expectedKind ~= '' and curKind ~= expectedKind then
      if curKind == 'RequestLlm.Steered' then return 'STEERED' end
      return 'STATE_MISMATCH'
    end
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' and prevStreamKey ~= nextStreamKey then
      redis.call('DEL', prevStreamKey)
    end
    redis.call('HSET', turnKey, 'state_kind', nextKind, 'state_json', nextJson, 'flow_id', nextFlowId, 'stream_key', nextStreamKey)
    redis.call('PUBLISH', pubChannel, nextJson)
    return 'OK'
    """.trimIndent(),
)

private val LUA_OPEN_STREAMING = LuaScript(
    """
    local turnKey = KEYS[1]
    local turnId, epoch, latestIndex, streamingType, flowId, streamKey, pubChannel = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[4], ARGV[5], ARGV[6], ARGV[7]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind == 'RequestLlm.Cancelling' or curKind == 'ExecuteTool.Cancelling' or curKind == 'Compacting.Cancelling' then
      return 'CANCELLING'
    end
    if curKind == 'RequestLlm.Steered' then return 'STEERED' end
    if curKind ~= 'RequestLlm.Streaming' then return 'STATE_MISMATCH' end
    local state = cjson.decode(redis.call('HGET', turnKey, 'state_json'))
    state.kind = 'RequestLlm.Streaming'
    state.epoch = epoch
    state.latestIndex = latestIndex
    state.streamingType = streamingType
    state.flowId = flowId
    local nextJson = cjson.encode(state)
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' and prevStreamKey ~= streamKey then
      redis.call('DEL', prevStreamKey)
    end
    redis.call('HSET', turnKey, 'state_kind', 'RequestLlm.Streaming', 'state_json', nextJson, 'flow_id', flowId, 'stream_key', streamKey)
    redis.call('PUBLISH', pubChannel, nextJson)
    return 'OK'
    """.trimIndent(),
)

private val LUA_ENQUEUE_CONTROL = LuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local cmdJson, interruptMode, turnPubChannel, controlsPubChannel = ARGV[1], ARGV[2], ARGV[3], ARGV[4]

    redis.call('RPUSH', controlsKey, cmdJson)
    redis.call('PUBLISH', controlsPubChannel, 'changed')

    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind then
      local nextKind = nil
      if interruptMode == 'steer' and curKind == 'RequestLlm.Streaming' then
        nextKind = 'RequestLlm.Steered'
      elseif interruptMode == 'cancel' then
        if curKind == 'RequestLlm.Streaming' or curKind == 'RequestLlm.Steered' then
          nextKind = 'RequestLlm.Cancelling'
        elseif curKind == 'ExecuteTool.Dispatched' or curKind == 'ExecuteTool.Executing' then
          nextKind = 'ExecuteTool.Cancelling'
        elseif curKind == 'Compacting.Running' then
          nextKind = 'Compacting.Cancelling'
        end
      end
      if nextKind then
        local state = cjson.decode(redis.call('HGET', turnKey, 'state_json'))
        state.kind = nextKind
        state.flowId = nil
        state.streamingType = nil
        local nextJson = cjson.encode(state)
        local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
        if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
        redis.call('HSET', turnKey, 'state_kind', nextKind, 'state_json', nextJson, 'flow_id', '', 'stream_key', '')
        redis.call('PUBLISH', turnPubChannel, nextJson)
      end
    end
    return 1
    """.trimIndent(),
)

private val LUA_ENQUEUE_CONTROL_IF_IDLE = LuaScript(
    """
    local turnKey = KEYS[1]
    local controlsKey = KEYS[2]
    local cmdJson, controlsPubChannel = ARGV[1], ARGV[2]
    if redis.call('EXISTS', turnKey) == 1 then return 0 end
    redis.call('RPUSH', controlsKey, cmdJson)
    redis.call('PUBLISH', controlsPubChannel, 'changed')
    return 1
    """.trimIndent(),
)

private val LUA_SIGNAL_CANCEL = LuaScript(
    """
    local turnKey, pubChannel = KEYS[1], ARGV[1]
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if not curKind then return 0 end
    local nextKind = nil
    if curKind == 'RequestLlm.Streaming' or curKind == 'RequestLlm.Steered' then
      nextKind = 'RequestLlm.Cancelling'
    elseif curKind == 'ExecuteTool.Dispatched' or curKind == 'ExecuteTool.Executing' then
      nextKind = 'ExecuteTool.Cancelling'
    elseif curKind == 'Compacting.Running' then
      nextKind = 'Compacting.Cancelling'
    else
      return 0
    end
    local state = cjson.decode(redis.call('HGET', turnKey, 'state_json'))
    state.kind = nextKind
    state.flowId = nil
    state.streamingType = nil
    local nextJson = cjson.encode(state)
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    redis.call('HSET', turnKey, 'state_kind', nextKind, 'state_json', nextJson, 'flow_id', '', 'stream_key', '')
    redis.call('PUBLISH', pubChannel, nextJson)
    return 1
    """.trimIndent(),
)

private val LUA_FINISH_TURN = LuaScript(
    """
    local turnKey, controlsKey, watchdogKey = KEYS[1], KEYS[2], KEYS[3]
    local member, turnId, pubChannel, notActiveJson, force = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5]
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    if force ~= '1' and redis.call('LLEN', controlsKey) > 0 then
      return 'HAS_CONTROLS'
    end
    local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
    if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
    redis.call('DEL', turnKey)
    redis.call('ZREM', watchdogKey, member)
    redis.call('PUBLISH', pubChannel, notActiveJson)
    return 'OK'
    """.trimIndent(),
)

private val LUA_ACK_CONTROL_HEAD = LuaScript(
    """
    local controlsKey = KEYS[1]
    local expected, controlsPubChannel = ARGV[1], ARGV[2]
    local head = redis.call('LINDEX', controlsKey, 0)
    if head and head == expected then
      redis.call('LPOP', controlsKey)
      redis.call('PUBLISH', controlsPubChannel, 'changed')
      return 1
    end
    return 0
    """.trimIndent(),
)

private val LUA_REMOVE_CONTROL_MATCHING = LuaScript(
    """
    local controlsKey = KEYS[1]
    local target, controlsPubChannel = ARGV[1], ARGV[2]
    local n = redis.call('LREM', controlsKey, 1, target)
    if n > 0 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return n
    """.trimIndent(),
)

private val LUA_REMOVE_CONTROLS_BATCH = LuaScript(
    """
    local controlsKey = KEYS[1]
    local controlsPubChannel = ARGV[1]
    local removed = 0
    for i = 2, #ARGV do
      local n = redis.call('LREM', controlsKey, 1, ARGV[i])
      removed = removed + n
    end
    if removed > 0 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return removed
    """.trimIndent(),
)

private val LUA_PRUNE_CONTROLS = LuaScript(
    """
    local controlsKey = KEYS[1]
    local maxEpoch, controlsPubChannel = tonumber(ARGV[1]), ARGV[2]
    local items = redis.call('LRANGE', controlsKey, 0, -1)
    if #items == 0 then return {} end
    local kept = {}
    local removed = {}
    for _, raw in ipairs(items) do
      local ok, obj = pcall(cjson.decode, raw)
      local drop = false
      if ok and type(obj) == 'table' and obj.targetEpoch ~= nil and obj.targetEpoch ~= cjson.null then
        local ep = tonumber(obj.targetEpoch)
        if ep ~= nil and ep <= maxEpoch then
          drop = true
        end
      end
      if drop then
        table.insert(removed, raw)
      else
        table.insert(kept, raw)
      end
    end
    if #removed > 0 then
      redis.call('DEL', controlsKey)
      for _, raw in ipairs(kept) do
        redis.call('RPUSH', controlsKey, raw)
      end
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return removed
    """.trimIndent(),
)

private val LUA_CLEAR_CONTROLS = LuaScript(
    """
    local controlsKey = KEYS[1]
    local controlsPubChannel = ARGV[1]
    local items = redis.call('LRANGE', controlsKey, 0, -1)
    redis.call('DEL', controlsKey)
    if #items > 0 then
      redis.call('PUBLISH', controlsPubChannel, 'changed')
    end
    return items
    """.trimIndent(),
)

private val LUA_APPEND_STREAM_CHUNK = LuaScript(
    """
    local turnKey, streamKey = KEYS[1], KEYS[2]
    local turnId, expectedFlowId, chunk, streamTtlMs = ARGV[1], ARGV[2], ARGV[3], tonumber(ARGV[4])
    local curTurnId = redis.call('HGET', turnKey, 'turn_id')
    if not curTurnId or curTurnId ~= turnId then return 'INVALID_TURN' end
    local curKind = redis.call('HGET', turnKey, 'state_kind')
    if curKind == 'RequestLlm.Cancelling' or curKind == 'ExecuteTool.Cancelling' or curKind == 'Compacting.Cancelling' then
      return 'CANCELLING'
    end
    if curKind == 'RequestLlm.Steered' then return 'STEERED' end
    local curFlowId = redis.call('HGET', turnKey, 'flow_id')
    if curKind ~= 'RequestLlm.Streaming' or curFlowId ~= expectedFlowId then return 'NOT_LATEST' end
    redis.call('XADD', streamKey, '*', 'd', chunk)
    redis.call('PEXPIRE', streamKey, streamTtlMs)
    return 'OK'
    """.trimIndent(),
)

private val LUA_CLAIM_EXPIRED_WATCHDOG = LuaScript(
    """
    local watchdogKey = KEYS[1]
    local nowMs, claimUntilMs, limit, keyPrefix, notActiveJson = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[4], ARGV[5]
    local expired = redis.call('ZRANGEBYSCORE', watchdogKey, '-inf', nowMs, 'LIMIT', 0, limit)
    for _, member in ipairs(expired) do
      redis.call('ZADD', watchdogKey, claimUntilMs, member)
      local base = keyPrefix .. ':{' .. member .. '}'
      local turnKey = base .. ':turn'
      local pubChannel = base .. ':turn_events'
      local prevStreamKey = redis.call('HGET', turnKey, 'stream_key')
      if prevStreamKey and prevStreamKey ~= '' then redis.call('DEL', prevStreamKey) end
      if redis.call('DEL', turnKey) == 1 then redis.call('PUBLISH', pubChannel, notActiveJson) end
    end
    return expired
    """.trimIndent(),
)

private val LUA_REMOVE_WATCHDOG_IF_CLAIMED = LuaScript(
    """
    local turnKey = KEYS[1]
    local watchdogKey = KEYS[2]
    local member, expectedScore = ARGV[1], tonumber(ARGV[2])
    if redis.call('EXISTS', turnKey) == 1 then return 0 end
    local score = redis.call('ZSCORE', watchdogKey, member)
    if not score or tonumber(score) ~= expectedScore then return 0 end
    return redis.call('ZREM', watchdogKey, member)
    """.trimIndent(),
)

private val LUA_PUBLISH_COMMAND_REPLY = LuaScript(
    """
    local replyKey = KEYS[1]
    local replyChannel, payload, ttlMs = ARGV[1], ARGV[2], tonumber(ARGV[3])
    redis.call('SET', replyKey, payload, 'PX', ttlMs)
    redis.call('PUBLISH', replyChannel, payload)
    return 1
    """.trimIndent(),
)
