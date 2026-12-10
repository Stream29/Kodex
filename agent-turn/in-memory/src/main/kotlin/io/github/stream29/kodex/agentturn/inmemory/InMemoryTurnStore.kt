@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.StopInputPolicy
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseState
import io.github.stream29.kodex.agentturn.contract.TurnReleaseResult
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.uuid.Uuid

private class AgentSlot {
    var activeTurn: TurnLeaseState? = null
    var watchdogClaim: WatchdogEntry? = null
    val controls: MutableList<TurnControlEnvelope> = mutableListOf()
    val stoppedInputs: MutableList<TurnControlEnvelope> = mutableListOf()
    val hasWork: Boolean get() = controls.isNotEmpty() || stoppedInputs.isNotEmpty()
    val scheduleReceipts: MutableSet<String> = mutableSetOf()
    val turnStateSubscribers: MutableList<Channel<TurnLeaseState?>> = mutableListOf()
    val controlSubscribers: MutableList<Channel<List<TurnControlEnvelope>>> = mutableListOf()

    fun notifyTurnState(state: TurnLeaseState?) {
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

/**
 * Process-local in-memory [TurnStore] implementing exact parity with the Redis Lua atomic semantics.
 */
public class InMemoryTurnStore(
    private val leaseTtlMs: Long = 5_000L,
    private val claimTtlMs: Long = 10_000L,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val onWakeup: ((AgentId) -> Unit)? = null,
) : TurnStore {
    init {
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs" }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs" }
    }

    private val mutex = Mutex()
    private val agents = mutableMapOf<AgentId, AgentSlot>()
    private val watchdog = mutableMapOf<AgentId, Long>()
    private val activeAgentsSubscribers = mutableListOf<Channel<Set<AgentId>>>()

    @Volatile
    private var closed: Boolean = false

    private fun checkNotClosed() {
        check(!closed) { "InMemoryTurnStore is closed." }
    }

    private fun slotFor(agentId: AgentId): AgentSlot =
        agents.getOrPut(agentId) { AgentSlot() }

    private fun encodeControl(control: TurnControl): String =
        TurnControlJson.encodeToString(TurnControl.serializer(), control)

    private fun validateControl(control: TurnControl) {
        require(control.commandId.isNotBlank()) { "TurnControl.commandId must not be blank." }
        if (control is TurnControl.Steer) {
            require(control.events.isNotEmpty()) { "TurnControl.Steer must contain at least one event." }
        }
    }

    private fun activeAgentIdsLocked(): Set<AgentId> =
        agents.entries
            .asSequence()
            .filter { it.value.activeTurn != null }
            .map { it.key }
            .toSet()

    private fun notifyActiveAgentsLocked() {
        if (activeAgentsSubscribers.isEmpty()) return
        val snapshot = activeAgentIdsLocked()
        val iterator = activeAgentsSubscribers.iterator()
        while (iterator.hasNext()) {
            val ch = iterator.next()
            if (ch.trySend(snapshot).isClosed) {
                iterator.remove()
            }
        }
    }

    public override suspend fun startTurn(
        agentId: AgentId,
        turnId: String,
    ): TurnLease {
        require(turnId.isNotBlank()) { "turnId must not be blank" }
        return mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            if (slot.activeTurn != null) {
                throw TurnAlreadyActiveException("Active turn already exists for agent ${agentId.value}")
            }
            val state = TurnLeaseState(turnId = turnId, cancelling = false)
            slot.activeTurn = state
            slot.watchdogClaim = null
            val deadlineMs = nowMs() + leaseTtlMs
            watchdog[agentId] = deadlineMs
            slot.notifyTurnState(state)
            notifyActiveAgentsLocked()
            TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
        }
    }

    public override suspend fun heartbeatTurn(agentId: AgentId, turnId: String): TurnLease =
        mutex.withLock {
            checkNotClosed()
            val active = agents[agentId]?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            val deadlineMs = nowMs() + leaseTtlMs
            watchdog[agentId] = deadlineMs
            TurnLease(turnId = turnId, deadlineEpochMs = deadlineMs)
        }

    public override suspend fun getTurnState(agentId: AgentId): TurnLeaseState? =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.activeTurn
        }

    public override suspend fun listActiveAgentIds(): Set<AgentId> =
        mutex.withLock {
            checkNotClosed()
            activeAgentIdsLocked()
        }

    public override fun subscribeTurnState(agentId: AgentId): Flow<TurnLeaseState?> = flow {
        val channel = Channel<TurnLeaseState?>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val initial = mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            slot.turnStateSubscribers.add(channel)
            slot.activeTurn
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

    public override fun subscribeActiveTurnAgents(): Flow<Set<AgentId>> = flow {
        val channel = Channel<Set<AgentId>>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val initial = mutex.withLock {
            checkNotClosed()
            activeAgentsSubscribers.add(channel)
            activeAgentIdsLocked()
        }
        try {
            emit(initial)
            for (snapshot in channel) {
                emit(snapshot)
            }
        } finally {
            mutex.withLock {
                activeAgentsSubscribers.remove(channel)
            }
            channel.close()
        }
    }

    public override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
    ): String {
        validateControl(control)
        val raw = encodeControl(control)
        val resultRaw = mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            val existing = slot.findCommand(control.commandId)
            if (existing != null) {
                if (slot.activeTurn == null && agentId !in watchdog) {
                    watchdog[agentId] = nowMs() + claimTtlMs
                }
                existing.raw
            } else {
                slot.controls.add(decodeControl(raw))
                if (slot.activeTurn == null && agentId !in watchdog) {
                    watchdog[agentId] = nowMs() + claimTtlMs
                }
                slot.notifyControls()
                raw
            }
        }
        onWakeup?.invoke(agentId)
        return resultRaw
    }

    public override suspend fun enqueueControlIfIdle(
        agentId: AgentId,
        control: TurnControl,
    ): Boolean {
        validateControl(control)
        val raw = encodeControl(control)
        val enqueued = mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            if (slot.activeTurn != null) {
                return@withLock false
            }
            val existing = slot.findCommand(control.commandId)
            if (existing == null) {
                slot.controls.add(decodeControl(raw))
                slot.notifyControls()
            }
            if (agentId !in watchdog) {
                watchdog[agentId] = nowMs() + claimTtlMs
            }
            true
        }
        if (enqueued) {
            onWakeup?.invoke(agentId)
        }
        return enqueued
    }

    public override suspend fun signalCancel(
        agentId: AgentId,
        expectedTurnId: String?,
    ): Boolean = mutex.withLock {
        checkNotClosed()
        val slot = agents[agentId] ?: return@withLock false
        val active = slot.activeTurn ?: return@withLock false
        if (expectedTurnId != null && active.turnId != expectedTurnId) {
            return@withLock false
        }
        if (active.cancelling) {
            return@withLock false
        }
        val next = active.copy(cancelling = true)
        slot.activeTurn = next
        slot.notifyTurnState(next)
        true
    }

    public override suspend fun stop(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        inputPolicy: StopInputPolicy,
    ): StopResult = mutex.withLock {
        checkNotClosed()
        val slot = agents[agentId] ?: return@withLock StopResult.NoActiveLease
        val active = slot.activeTurn ?: return@withLock StopResult.NoActiveLease
        if (active.leaseId != expectedLeaseId) return@withLock StopResult.LeaseChanged
        if (active.cancelling) return@withLock StopResult.AlreadyRequested
        if (inputPolicy == StopInputPolicy.CancelQueuedUserInputs) {
            val scoped = slot.controls.filter {
                val steer = it.control as? TurnControl.Steer
                steer != null && steer.events.isNotEmpty() && steer.events.all { event -> event is StableUserMessage }
            }
            if (scoped.isNotEmpty()) {
                slot.stoppedInputs.addAll(scoped)
                slot.controls.removeAll(scoped.toSet())
                slot.notifyControls()
            }
        }
        slot.activeTurn = active.copy(cancelling = true)
        slot.notifyTurnState(slot.activeTurn)
        StopResult.Requested
    }

    public override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean) {
        releaseTurn(agentId, turnId, if (force) ReleaseMode.Force else ReleaseMode.Idle)
    }

    public override suspend fun finishTurnAndWake(agentId: AgentId, turnId: String) {
        releaseTurn(agentId, turnId, ReleaseMode.Wake)
    }

    public override suspend fun releaseTurnForRecovery(agentId: AgentId, turnId: String) {
        releaseTurn(agentId, turnId, ReleaseMode.Recover)
    }

    public override suspend fun releaseIfIdle(agentId: AgentId, leaseId: TurnLeaseId): TurnReleaseResult =
        releaseTurn(agentId, leaseId.value, ReleaseMode.TryIdle)

    public override suspend fun releaseAndWake(agentId: AgentId, leaseId: TurnLeaseId): TurnReleaseResult =
        releaseTurn(agentId, leaseId.value, ReleaseMode.Force)

    private enum class ReleaseMode { Idle, TryIdle, Wake, Force, Recover }

    private suspend fun releaseTurn(agentId: AgentId, turnId: String, mode: ReleaseMode): TurnReleaseResult {
        val result = mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId]
            val active = slot?.activeTurn
            if (active == null || active.turnId != turnId) {
                throw TurnInvalidException("Turn $turnId is not active for agent ${agentId.value}")
            }
            if (mode != ReleaseMode.Force && active.cancelling) {
                throw TurnCancellingException("Turn $turnId is cancelling for agent ${agentId.value}")
            }
            val hasWork = slot.hasWork
            if (mode == ReleaseMode.TryIdle && hasWork) return@withLock TurnReleaseResult.PendingWork
            if (mode == ReleaseMode.Idle && hasWork) {
                throw TurnHasPendingControlsException("Pending control commands remain for agent ${agentId.value}")
            }
            slot.activeTurn = null
            if (mode == ReleaseMode.Recover) {
                watchdog[agentId] = nowMs()
            } else if (hasWork) {
                watchdog[agentId] = nowMs() + claimTtlMs
            } else {
                watchdog.remove(agentId)
            }
            slot.notifyTurnState(null)
            notifyActiveAgentsLocked()
            if (hasWork && mode != ReleaseMode.Recover) {
                TurnReleaseResult.ReleasedAndWoken
            } else {
                TurnReleaseResult.Released
            }
        }
        if (result == TurnReleaseResult.ReleasedAndWoken) {
            onWakeup?.invoke(agentId)
        }
        return result
    }

    private fun decodeControl(raw: String): TurnControlEnvelope =
        TurnControlEnvelope(raw, TurnControlJson.decodeFromString(TurnControl.serializer(), raw))

    private fun AgentSlot.findCommand(commandId: String): TurnControlEnvelope? =
        controls.firstOrNull { it.control.commandId == commandId }
            ?: stoppedInputs.firstOrNull { it.control.commandId == commandId }

    private fun requireLease(agentId: AgentId, leaseId: TurnLeaseId, allowCancelling: Boolean): AgentSlot {
        val slot = agents[agentId]
        val active = slot?.activeTurn
        if (active == null || active.leaseId != leaseId) throw TurnInvalidException()
        if (!allowCancelling && active.cancelling) throw TurnCancellingException()
        return slot
    }

    public override suspend fun claimHead(agentId: AgentId, leaseId: TurnLeaseId): TurnControlEnvelope? =
        mutex.withLock {
            checkNotClosed()
            requireLease(agentId, leaseId, allowCancelling = false).controls.firstOrNull()
        }

    public override suspend fun claimLeadingSteers(agentId: AgentId, leaseId: TurnLeaseId): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            requireLease(agentId, leaseId, allowCancelling = false).controls.takeWhile { it.control is TurnControl.Steer }
        }

    public override suspend fun peekStoppedInput(agentId: AgentId, leaseId: TurnLeaseId): TurnControlEnvelope? =
        mutex.withLock {
            checkNotClosed()
            requireLease(agentId, leaseId, allowCancelling = true).stoppedInputs.firstOrNull()
        }

    public override suspend fun ackHead(agentId: AgentId, leaseId: TurnLeaseId, commandId: String): Boolean =
        ackOwnedHead(agentId, leaseId, commandId, stopped = false)

    public override suspend fun ackStoppedInput(agentId: AgentId, leaseId: TurnLeaseId, commandId: String): Boolean =
        ackOwnedHead(agentId, leaseId, commandId, stopped = true)

    private suspend fun ackOwnedHead(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        commandId: String,
        stopped: Boolean,
    ): Boolean = mutex.withLock {
        checkNotClosed()
        val slot = agents[agentId] ?: return@withLock false
        if (slot.activeTurn?.leaseId != leaseId) return@withLock false
        val queue = if (stopped) slot.stoppedInputs else slot.controls
        if (queue.firstOrNull()?.control?.commandId != commandId) return@withLock false
        queue.removeAt(0)
        if (!stopped) slot.notifyControls()
        true
    }

    public override suspend fun peekControl(agentId: AgentId): TurnControlEnvelope? =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.controls?.firstOrNull()
        }

    public override suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.controls?.toList().orEmpty()
        }

    public override fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>> = flow {
        val channel = Channel<List<TurnControlEnvelope>>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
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

    public override suspend fun ackControlHead(agentId: AgentId, expectedRaw: String): Boolean =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock false
            val head = slot.controls.firstOrNull() ?: return@withLock false
            if (head.raw != expectedRaw) return@withLock false
            slot.controls.removeAt(0)
            slot.notifyControls()
            true
        }

    public override suspend fun removeControlMatching(agentId: AgentId, targetRaw: String): Boolean =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock false
            val index = slot.controls.indexOfFirst { it.raw == targetRaw }
            if (index < 0) return@withLock false
            slot.controls.removeAt(index)
            slot.notifyControls()
            true
        }

    public override suspend fun removeControlsBatch(agentId: AgentId, targetsRaw: List<String>): Int =
        mutex.withLock {
            checkNotClosed()
            if (targetsRaw.isEmpty()) return@withLock 0
            val slot = agents[agentId] ?: return@withLock 0
            var removed = 0
            for (target in targetsRaw) {
                val index = slot.controls.indexOfFirst { it.raw == target }
                if (index >= 0) {
                    slot.controls.removeAt(index)
                    removed++
                }
            }
            if (removed > 0) {
                slot.notifyControls()
            }
            removed
        }

    public override suspend fun pruneControls(agentId: AgentId, maxEpoch: Long): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock emptyList()
            val removed = mutableListOf<TurnControlEnvelope>()
            val iterator = slot.controls.iterator()
            while (iterator.hasNext()) {
                val env = iterator.next()
                val ep = env.control.targetEpoch
                if (ep != null && ep <= maxEpoch) {
                    removed.add(env)
                    iterator.remove()
                }
            }
            if (removed.isNotEmpty()) {
                slot.notifyControls()
            }
            removed
        }

    public override suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope> =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock emptyList()
            if (slot.controls.isEmpty()) return@withLock emptyList()
            val drained = slot.controls.toList()
            slot.controls.clear()
            slot.notifyControls()
            drained
        }

    public override suspend fun hasPendingControls(agentId: AgentId): Boolean =
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.hasWork == true
        }

    public override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> =
        mutex.withLock {
            checkNotClosed()
            val effectiveLimit = if (limit <= 0) 64 else limit
            val now = nowMs()
            val claimUntil = now + claimTtlMs
            val expiredIds = watchdog.entries
                .asSequence()
                .filter { it.value <= now }
                .sortedBy { it.value }
                .take(effectiveLimit)
                .map { it.key }
                .toList()
            var anyEvicted = false
            val claimed = ArrayList<WatchdogEntry>(expiredIds.size)
            val claimId = Uuid.random().toString()
            for (agentId in expiredIds) {
                val slot = slotFor(agentId)
                val active = slot.activeTurn
                if (active != null) {
                    slot.activeTurn = null
                    slot.notifyTurnState(null)
                    anyEvicted = true
                }
                val wasCancelling = active?.cancelling ?: (slot.watchdogClaim?.wasCancelling == true)
                if (wasCancelling && !slot.hasWork) {
                    watchdog.remove(agentId)
                    slot.watchdogClaim = null
                } else {
                    watchdog[agentId] = claimUntil
                    val entry = WatchdogEntry(agentId, claimUntil, wasCancelling, claimId)
                    slot.watchdogClaim = entry
                    claimed.add(entry)
                }
            }
            if (anyEvicted) {
                notifyActiveAgentsLocked()
            }
            claimed
        }

    public override suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl.Resume?,
    ): Boolean {
        val wake = mutex.withLock {
            checkNotClosed()
            val agentId = entry.agentId
            if (watchdog[agentId] != entry.expectedDeadlineMs) return@withLock false
            val slot = agents[agentId] ?: return@withLock false
            if (slot.activeTurn != null) return@withLock false
            if (slot.watchdogClaim != entry) return@withLock false
            if (recovery != null && !entry.wasCancelling && slot.stoppedInputs.isEmpty() &&
                slot.controls.none {
                    val resume = it.control as? TurnControl.Resume
                    resume != null && (resume.targetEpoch == null || resume.targetEpoch == recovery.targetEpoch)
                }
            ) {
                validateControl(recovery)
                slot.controls.add(decodeControl(encodeControl(recovery)))
                slot.notifyControls()
            }
            slot.hasWork
        }
        if (wake) onWakeup?.invoke(entry.agentId)
        return wake
    }

    public override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean =
        resolveWatchdogWork(entry.agentId, entry, discardWork = false)

    public override suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean =
        resolveWatchdogWork(entry.agentId, entry, discardWork = true)

    public override suspend fun discardTerminalWorkIfIdle(agentId: AgentId) {
        resolveWatchdogWork(agentId, entry = null, discardWork = true)
    }

    private suspend fun resolveWatchdogWork(agentId: AgentId, entry: WatchdogEntry?, discardWork: Boolean): Boolean =
        mutex.withLock {
            checkNotClosed()
            val slot = agents[agentId] ?: return@withLock false
            if (slot.activeTurn != null) return@withLock false
            if (!discardWork && slot.hasWork) return@withLock false
            if (entry != null && (watchdog[agentId] != entry.expectedDeadlineMs || slot.watchdogClaim != entry)) {
                return@withLock false
            }
            if (discardWork) {
                if (slot.controls.isNotEmpty()) {
                    slot.controls.clear()
                    slot.notifyControls()
                }
                slot.stoppedInputs.clear()
            }
            watchdog.remove(agentId)
            slot.watchdogClaim = null
            true
        }

    public override suspend fun enqueueScheduleTriggerIfNotRecorded(
        agentId: AgentId,
        receiptKey: String,
        control: TurnControl.Steer,
    ): Boolean {
        require(receiptKey.isNotBlank()) { "receiptKey must not be blank." }
        validateControl(control)
        val raw = encodeControl(control)
        val enqueued = mutex.withLock {
            checkNotClosed()
            val slot = slotFor(agentId)
            if (!slot.scheduleReceipts.add(receiptKey)) return@withLock false
            if (slot.findCommand(control.commandId) == null) {
                slot.controls.add(decodeControl(raw))
                slot.notifyControls()
            }
            if (slot.activeTurn == null && agentId !in watchdog) {
                watchdog[agentId] = nowMs() + claimTtlMs
            }
            true
        }
        if (enqueued) {
            onWakeup?.invoke(agentId)
        }
        return enqueued
    }

    public override suspend fun clearScheduleTriggerReceipt(
        agentId: AgentId,
        receiptKey: String,
    ) {
        mutex.withLock {
            checkNotClosed()
            agents[agentId]?.scheduleReceipts?.remove(receiptKey)
        }
    }

    public override suspend fun deleteAgentState(agentId: AgentId) {
        mutex.withLock {
            checkNotClosed()
            watchdog.remove(agentId)
            val slot = agents[agentId] ?: return@withLock
            val hadActive = slot.activeTurn != null
            val hadControls = slot.controls.isNotEmpty()
            slot.activeTurn = null
            slot.controls.clear()
            slot.stoppedInputs.clear()
            slot.scheduleReceipts.clear()
            if (hadActive) {
                slot.notifyTurnState(null)
                notifyActiveAgentsLocked()
            }
            if (hadControls) {
                slot.notifyControls()
            }
        }
    }

    public override fun close() {
        if (closed) return
        closed = true
        for (slot in agents.values) {
            slot.closeAllSubscribers()
        }
        agents.clear()
        watchdog.clear()
        for (ch in activeAgentsSubscribers) {
            ch.close()
        }
        activeAgentsSubscribers.clear()
    }
}
