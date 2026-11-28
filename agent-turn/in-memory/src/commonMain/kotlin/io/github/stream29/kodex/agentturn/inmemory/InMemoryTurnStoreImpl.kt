@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.inmemory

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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid

private class ActiveTurn(
    val turnId: String,
    var state: TurnState,
    var flowId: String?,
)

private class StreamBuffer(
    val flowId: String,
) {
    val chunks: MutableList<String> = mutableListOf()
    val subscribers: MutableList<Channel<String>> = mutableListOf()
    var closed: Boolean = false

    fun closeAll() {
        if (closed) return
        closed = true
        for (ch in subscribers) {
            ch.close()
        }
        subscribers.clear()
    }
}

private class AgentSlot {
    var activeTurn: ActiveTurn? = null
    var activeStream: StreamBuffer? = null
    val controls: MutableList<TurnControlEnvelope> = mutableListOf()
    val turnStateSubscribers: MutableList<Channel<TurnState>> = mutableListOf()
    val controlSubscribers: MutableList<Channel<List<TurnControlEnvelope>>> = mutableListOf()

    fun currentState(): TurnState = activeTurn?.state ?: TurnState.NotActive

    fun closeStreamIfDifferent(nextFlowId: String?) {
        val current = activeStream ?: return
        if (current.flowId != nextFlowId) {
            current.closeAll()
            activeStream = null
        }
    }

    fun closeActiveStream() {
        activeStream?.closeAll()
        activeStream = null
    }

    fun notifyTurnState(state: TurnState) {
        val iterator = turnStateSubscribers.iterator()
        while (iterator.hasNext()) {
            val ch = iterator.next()
            if (ch.trySend(state).isClosed) {
                iterator.remove()
            }
        }
    }

    fun notifyControls() {
        val snapshot = controls.toList()
        val iterator = controlSubscribers.iterator()
        while (iterator.hasNext()) {
            val ch = iterator.next()
            if (ch.trySend(snapshot).isClosed) {
                iterator.remove()
            }
        }
    }

    fun closeAllSubscribers() {
        closeActiveStream()
        for (ch in turnStateSubscribers) {
            ch.close()
        }
        turnStateSubscribers.clear()
        for (ch in controlSubscribers) {
            ch.close()
        }
        controlSubscribers.clear()
    }
}

private data class StoredReply(
    val reply: TurnControlReply,
    val expiresAtMs: Long,
)

public actual class InMemoryTurnStore actual constructor(
    private val leaseTtlMs: Long,
    private val claimTtlMs: Long,
    private val nowMs: () -> Long,
    private val replyTtlMs: Long,
) : TurnStore {
    init {
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs" }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs" }
        require(replyTtlMs > 0L) { "replyTtlMs must be positive, got $replyTtlMs" }
    }

    private val mutex = Mutex()
    private val agents = mutableMapOf<AgentId, AgentSlot>()
    private val watchdog = mutableMapOf<AgentId, Long>()
    private val replies = mutableMapOf<String, StoredReply>()
    private val replyWaiters = mutableMapOf<String, MutableList<CompletableDeferred<TurnControlReply>>>()

    @Volatile
    private var closed: Boolean = false

    private fun checkNotClosed() {
        check(!closed) { "InMemoryTurnStore is closed." }
    }

    private fun slotFor(agentId: AgentId): AgentSlot =
        agents.getOrPut(agentId) { AgentSlot() }

    private fun encodeControl(control: TurnControl): String =
        TurnControlJson.encodeToString(TurnControl.serializer(), control)

    public actual override suspend fun startTurn(
        agentId: AgentId,
        turnId: String,
        initialState: TurnState,
    ): TurnLease {
        require(turnId.isNotBlank()) { "turnId must not be blank" }
        require(initialState.isActive) { "initialState must be active, got NotActive" }
        return mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            if (slot.activeTurn != null) {
                throw TurnAlreadyActiveException("Active turn already exists for agent ${agentId.value}")
            }
            val initialFlowId = (initialState as? TurnState.RequestLlm.Streaming)?.flowId?.takeIf { it.isNotEmpty() }
            slot.activeTurn = ActiveTurn(
                turnId = turnId,
                state = initialState,
                flowId = initialFlowId,
            )
            slot.activeStream = initialFlowId?.let { StreamBuffer(it) }
            val deadlineMs = nowMs() + leaseTtlMs
            watchdog[agentId] = deadlineMs
            slot.notifyTurnState(initialState)
            TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
        }
    }

    public actual override suspend fun heartbeatTurn(agentId: AgentId, turnId: String): TurnLease =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            val deadlineMs = nowMs() + leaseTtlMs
            watchdog[agentId] = deadlineMs
            TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
        }

    public actual override suspend fun getTurnState(agentId: AgentId): TurnState =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.currentState() ?: TurnState.NotActive
        }

    public actual override suspend fun checkTurn(agentId: AgentId, turnId: String): TurnState =
        mutex.withLock {
            checkNotClosed()
            val active = agents[agentId]?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            active.state
        }

    public actual override suspend fun listActiveAgentIds(): Set<AgentId> =
        mutex.withLock {
            checkNotClosed()
            agents.entries
                .asSequence()
                .filter { it.value.activeTurn != null }
                .map { it.key }
                .toSet()
        }

    public actual override suspend fun transitionTurnState(
        agentId: AgentId,
        turnId: String,
        expectedKind: String?,
        nextState: TurnState,
    ) {
        require(nextState.isActive) { "Use finishTurn to transition to NotActive" }
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            val curKind = active.state.stateKind
            if (active.state.isCancelling) {
                throw TurnCancellingException("Turn $turnId is cancelling ($curKind)")
            }
            if (!expectedKind.isNullOrEmpty() && curKind != expectedKind) {
                if (curKind == TurnState.KIND_REQUEST_LLM_STEERED) {
                    throw TurnSteeredException("Turn $turnId was steered while expecting $expectedKind")
                }
                throw TurnStateMismatchException("Expected $expectedKind but found $curKind")
            }
            val nextFlowId = (nextState as? TurnState.RequestLlm.Streaming)?.flowId?.takeIf { it.isNotEmpty() }
            slot.closeStreamIfDifferent(nextFlowId)
            if (nextFlowId != null && slot.activeStream == null) {
                slot.activeStream = StreamBuffer(nextFlowId)
            }
            active.state = nextState
            active.flowId = nextFlowId
            slot.notifyTurnState(nextState)
        }
    }

    public actual override suspend fun openStreaming(
        agentId: AgentId,
        turnId: String,
        epoch: Long,
        latestIndex: Int,
        streamingType: TurnStreamingType,
    ): String {
        val flowId = Uuid.random().toString()
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            if (active.state.isCancelling) {
                throw TurnCancellingException("Turn $turnId is cancelling")
            }
            val curKind = active.state.stateKind
            if (curKind == TurnState.KIND_REQUEST_LLM_STEERED) {
                throw TurnSteeredException("Turn $turnId was steered")
            }
            if (curKind != TurnState.KIND_REQUEST_LLM_STREAMING) {
                throw TurnStateMismatchException("Expected RequestLlm.Streaming but found $curKind")
            }
            slot.closeActiveStream()
            val nextState = TurnState.RequestLlm.Streaming(
                epoch = epoch,
                latestIndex = latestIndex,
                streamingType = streamingType,
                flowId = flowId,
            )
            active.state = nextState
            active.flowId = flowId
            slot.activeStream = StreamBuffer(flowId)
            slot.notifyTurnState(nextState)
        }
        return flowId
    }

    public actual override suspend fun appendStreamChunk(
        agentId: AgentId,
        turnId: String,
        flowId: String,
        chunk: String,
    ) {
        if (chunk.isEmpty()) {
            checkNotClosed()
            return
        }
        if (flowId.isBlank()) {
            checkNotClosed()
            throw TurnNotLatestException("Blank flowId")
        }
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            if (active.state.isCancelling) {
                throw TurnCancellingException("Turn $turnId is cancelling")
            }
            if (active.state is TurnState.RequestLlm.Steered) {
                throw TurnSteeredException("Turn $turnId was steered")
            }
            val curState = active.state
            if (curState !is TurnState.RequestLlm.Streaming || active.flowId != flowId) {
                throw TurnNotLatestException("Flow $flowId is not latest (active=${active.flowId})")
            }
            val buffer = slot.activeStream?.takeIf { it.flowId == flowId }
                ?: StreamBuffer(flowId).also { slot.activeStream = it }
            buffer.chunks.add(chunk)
            val iterator = buffer.subscribers.iterator()
            while (iterator.hasNext()) {
                val ch = iterator.next()
                if (ch.trySend(chunk).isClosed) {
                    iterator.remove()
                }
            }
        }
    }

    public actual override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> = flow {
        val channel = Channel<TurnState>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val initial = mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            slot.turnStateSubscribers.add(channel)
            slot.currentState()
        }
        try {
            emit(initial)
            for (state in channel) {
                emit(state)
            }
        } finally {
            mutex.withLock {
                agents[agentId]?.turnStateSubscribers?.remove(channel)
            }
            channel.close()
        }
    }

    public actual override fun subscribeStreamChunks(agentId: AgentId, flowId: String): Flow<String> = flow {
        checkNotClosed()
        if (flowId.isBlank()) return@flow

        val channel = Channel<String>(capacity = Channel.UNLIMITED)
        var attachedStream: StreamBuffer? = null
        val snapshot: List<String> = mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            val stream = slot?.activeStream
            if (active == null || active.state !is TurnState.RequestLlm.Streaming || active.flowId != flowId || stream == null || stream.flowId != flowId || stream.closed) {
                return@flow
            }
            attachedStream = stream
            stream.subscribers.add(channel)
            stream.chunks.toList()
        }

        try {
            for (chunk in snapshot) {
                emit(chunk)
            }
            for (chunk in channel) {
                emit(chunk)
            }
        } finally {
            mutex.withLock {
                attachedStream?.subscribers?.remove(channel)
            }
            channel.close()
        }
    }

    public actual override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        interruptMode: TurnControlInterruptMode,
    ): String {
        val raw = encodeControl(control)
        mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            slot.controls.add(TurnControlEnvelope(raw = raw, control = control))
            slot.notifyControls()

            val active = slot.activeTurn
            if (active != null) {
                val nextState = computeInterruptState(active.state, interruptMode)
                if (nextState != null) {
                    slot.closeActiveStream()
                    active.state = nextState
                    active.flowId = null
                    slot.notifyTurnState(nextState)
                }
            }
        }
        return raw
    }

    public actual override suspend fun enqueueControlIfIdle(agentId: AgentId, control: TurnControl): Boolean {
        val raw = encodeControl(control)
        return mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            if (slot.activeTurn != null) {
                return@withLock false
            }
            slot.controls.add(TurnControlEnvelope(raw = raw, control = control))
            slot.notifyControls()
            true
        }
    }

    public actual override suspend fun signalCancel(agentId: AgentId): Boolean =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock false
            val active = slot.activeTurn ?: return@withLock false
            val nextState = computeInterruptState(active.state, TurnControlInterruptMode.Cancel)
                ?: return@withLock false
            slot.closeActiveStream()
            active.state = nextState
            active.flowId = null
            slot.notifyTurnState(nextState)
            true
        }

    public actual override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean) {
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            if (!force && slot.controls.isNotEmpty()) {
                throw TurnHasPendingControlsException(
                    "Cannot finish turn $turnId for agent ${agentId.value}: ${slot.controls.size} pending controls",
                )
            }
            slot.closeActiveStream()
            slot.activeTurn = null
            watchdog.remove(agentId)
            slot.notifyTurnState(TurnState.NotActive)
        }
    }

    public actual override suspend fun peekControl(agentId: AgentId): TurnControlEnvelope? =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.controls?.firstOrNull()
        }

    public actual override suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.controls?.toList().orEmpty()
        }

    public actual override fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>> = flow {
        val channel = Channel<List<TurnControlEnvelope>>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val initial = mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            slot.controlSubscribers.add(channel)
            slot.controls.toList()
        }
        try {
            emit(initial)
            for (snapshot in channel) {
                emit(snapshot)
            }
        } finally {
            mutex.withLock {
                agents[agentId]?.controlSubscribers?.remove(channel)
            }
            channel.close()
        }
    }

    public actual override suspend fun ackControlHead(agentId: AgentId, expectedRaw: String): Boolean =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock false
            val head = slot.controls.firstOrNull() ?: return@withLock false
            if (head.raw != expectedRaw) {
                return@withLock false
            }
            slot.controls.removeAt(0)
            slot.notifyControls()
            true
        }

    public actual override suspend fun removeControlMatching(agentId: AgentId, targetRaw: String): Boolean =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock false
            val idx = slot.controls.indexOfFirst { it.raw == targetRaw }
            if (idx < 0) return@withLock false
            slot.controls.removeAt(idx)
            slot.notifyControls()
            true
        }

    public actual override suspend fun removeControlsBatch(agentId: AgentId, targetsRaw: List<String>): Int {
        if (targetsRaw.isEmpty()) {
            checkNotClosed()
            return 0
        }
        return mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock 0
            var removed = 0
            for (target in targetsRaw) {
                val idx = slot.controls.indexOfFirst { it.raw == target }
                if (idx >= 0) {
                    slot.controls.removeAt(idx)
                    removed++
                }
            }
            if (removed > 0) {
                slot.notifyControls()
            }
            removed
        }
    }

    public actual override suspend fun pruneControls(agentId: AgentId, maxEpoch: Long): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock emptyList()
            if (slot.controls.isEmpty()) return@withLock emptyList()
            val kept = mutableListOf<TurnControlEnvelope>()
            val removed = mutableListOf<TurnControlEnvelope>()
            for (env in slot.controls) {
                val targetEpoch = env.control.targetEpoch
                if (targetEpoch != null && targetEpoch <= maxEpoch) {
                    removed.add(env)
                } else {
                    kept.add(env)
                }
            }
            if (removed.isNotEmpty()) {
                slot.controls.clear()
                slot.controls.addAll(kept)
                slot.notifyControls()
            }
            removed
        }

    public actual override suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock emptyList()
            if (slot.controls.isEmpty()) return@withLock emptyList()
            val drained = slot.controls.toList()
            slot.controls.clear()
            slot.notifyControls()
            drained
        }

    public actual override suspend fun hasPendingControls(agentId: AgentId): Boolean =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.controls?.isNotEmpty() == true
        }

    public actual override suspend fun publishCommandReply(commandId: String, reply: TurnControlReply) {
        if (commandId.isBlank()) {
            checkNotClosed()
            return
        }
        mutex.withLock {
            checkNotClosed()
            pruneExpiredRepliesLocked()
            replies[commandId] = StoredReply(reply = reply, expiresAtMs = nowMs() + replyTtlMs)
            val waiters = replyWaiters.remove(commandId)
            waiters?.forEach { it.complete(reply) }
        }
    }

    public actual override suspend fun awaitCommandReply(commandId: String, timeoutMs: Long): TurnControlReply? {
        if (commandId.isBlank()) {
            checkNotClosed()
            return null
        }
        val deferred: CompletableDeferred<TurnControlReply> = mutex.withLock {
            checkNotClosed()
            pruneExpiredRepliesLocked()
            replies[commandId]?.let { return it.reply }
            if (timeoutMs <= 0L) return null
            val waiter = CompletableDeferred<TurnControlReply>()
            replyWaiters.getOrPut(commandId) { mutableListOf() }.add(waiter)
            waiter
        }
        return try {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            }
        } finally {
            mutex.withLock {
                replyWaiters[commandId]?.let { list ->
                    list.remove(deferred)
                    if (list.isEmpty()) {
                        replyWaiters.remove(commandId)
                    }
                }
            }
        }
    }

    public actual override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> {
        val effectiveLimit = if (limit <= 0) 64 else limit
        return mutex.withLock {
            checkNotClosed()
            val now = nowMs()
            val claimUntilMs = now + claimTtlMs
            val expired = watchdog.entries
                .asSequence()
                .filter { it.value <= now }
                .sortedWith(compareBy<Map.Entry<AgentId, Long>>({ it.value }, { it.key.value }))
                .take(effectiveLimit)
                .map { it.key }
                .toList()

            val result = mutableListOf<WatchdogEntry>()
            for (agentId in expired) {
                watchdog[agentId] = claimUntilMs
                val slot = agents[agentId]
                if (slot != null) {
                    slot.closeActiveStream()
                    if (slot.activeTurn != null) {
                        slot.activeTurn = null
                        slot.notifyTurnState(TurnState.NotActive)
                    }
                }
                result.add(WatchdogEntry(agentId = agentId, expectedDeadlineMs = claimUntilMs))
            }
            result
        }
    }

    public actual override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean =
        mutex.withLock {
            checkNotClosed()
            if (agents[entry.agentId]?.activeTurn != null) {
                return@withLock false
            }
            val currentDeadline = watchdog[entry.agentId] ?: return@withLock false
            if (currentDeadline != entry.expectedDeadlineMs) {
                return@withLock false
            }
            watchdog.remove(entry.agentId)
            true
        }

    public actual override fun close() {
        if (closed) return
        closed = true
        for (slot in agents.values) {
            slot.closeAllSubscribers()
        }
        for (waiters in replyWaiters.values) {
            for (waiter in waiters) {
                waiter.cancel()
            }
        }
        replyWaiters.clear()
    }

    private fun pruneExpiredRepliesLocked() {
        val now = nowMs()
        val iterator = replies.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMs <= now) {
                iterator.remove()
            }
        }
    }
}

private fun computeInterruptState(
    current: TurnState,
    interruptMode: TurnControlInterruptMode,
): TurnState? = when (interruptMode) {
    TurnControlInterruptMode.None -> null
    TurnControlInterruptMode.Steer -> when (current) {
        is TurnState.RequestLlm.Streaming -> TurnState.RequestLlm.Steered(
            epoch = current.epoch,
            latestIndex = current.latestIndex,
        )
        else -> null
    }
    TurnControlInterruptMode.Cancel -> when (current) {
        is TurnState.RequestLlm.Streaming -> TurnState.RequestLlm.Cancelling(
            epoch = current.epoch,
            latestIndex = current.latestIndex,
        )
        is TurnState.RequestLlm.Steered -> TurnState.RequestLlm.Cancelling(
            epoch = current.epoch,
            latestIndex = current.latestIndex,
        )
        is TurnState.ExecuteTool.Dispatched -> TurnState.ExecuteTool.Cancelling(
            epoch = current.epoch,
            latestIndex = current.latestIndex,
        )
        is TurnState.ExecuteTool.Executing -> TurnState.ExecuteTool.Cancelling(
            epoch = current.epoch,
            latestIndex = current.latestIndex,
        )
        is TurnState.Compacting.Running -> TurnState.Compacting.Cancelling(
            epoch = current.epoch,
            latestIndex = current.latestIndex,
        )
        else -> null
    }
}
