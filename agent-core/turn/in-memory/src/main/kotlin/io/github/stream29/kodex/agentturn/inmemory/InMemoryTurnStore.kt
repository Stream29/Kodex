package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentturn.contract.*
import kotlinx.serialization.json.*
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PeekedControlEntry
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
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
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.candidateIndex
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.PriorityQueue
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TURN_ERROR_CHANNEL_CAPACITY: Int = 16

private class Topic<T : Any>(
    private val capacity: Int = Channel.CONFLATED,
    private val onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
) {
    private val subscribers = mutableSetOf<Channel<T>>()
    private val pending = ArrayDeque<Pair<T, List<Channel<T>>>>()
    private var publishing = false
    val isObserved: Boolean get() = subscribers.isNotEmpty()

    fun subscribe(initial: T?): Channel<T> = Channel<T>(capacity, onBufferOverflow).also {
        if (initial != null) it.trySend(initial)
        subscribers.add(it)
    }

    fun unsubscribe(channel: Channel<T>) {
        subscribers.remove(channel)
        channel.cancel()
    }

    fun publish(value: T) {
        if (!isObserved) return
        // A send can run an unconfined collector inline. Nested publications must wait their
        // turn so all collectors see the same order, and new subscribers start at their snapshot.
        pending.addLast(value to subscribers.toList())
        if (publishing) return
        publishing = true
        try {
            while (pending.isNotEmpty()) {
                val (next, targets) = pending.removeFirst()
                for (channel in targets) channel.trySend(next)
            }
        } finally {
            publishing = false
        }
    }

    fun close() {
        val channels = subscribers.toList()
        subscribers.clear()
        pending.clear()
        channels.forEach { it.close() }
    }
}

private data class StoredQueuedControl(
    val rawToken: String,
    val control: TurnControl?,
    val sealedScope: AcpPromptScope? = null,
    val decodeError: String? = null,
    val commandId: String? = control?.commandId,
    val awaitId: AwaitId? = (control as? TurnControl.BuiltinAwaitEvent)?.awaitId,
    val deliveryId: String? = null,
) {
    fun toEntry(index: Int): QueuedControlEntry = if (control != null) {
        QueuedControlEntry.Valid(rawToken, index, control, sealedScope, deliveryId)
    } else {
        QueuedControlEntry.Corrupted(
            rawToken = rawToken,
            index = index,
            errorMessage = decodeError ?: "Corrupted queued control",
            commandId = commandId,
            awaitId = awaitId,
        )
    }
}

private fun StoredQueuedControl.seal(scope: AcpPromptScope): StoredQueuedControl = copy(
    sealedScope = scope,
    rawToken = buildJsonObject {
        put("type", "sealed_winner")
        putJsonObject("p") {
            put("leaseId", scope.leaseId.value)
            put("turnClock", scope.turnClock.value.toString())
            put("promptSeq", scope.promptSeq.toString())
            put("invocationId", scope.invocationId)
            put("attachmentGeneration", scope.attachmentGeneration.toString())
            put("epoch", scope.epoch.value.toString())
        }
        put("raw", rawToken)
    }.toString(),
)

private fun TurnControl.AcpAwaitEvent.matches(p: AcpPromptScope): Boolean =
    leaseId == p.leaseId && turnClock == p.turnClock && promptSeq == p.promptSeq && targetEpoch == p.epoch

private enum class WaitState { Live, Paused, Winner, Revoked }

private class Wait(
    val scope: AcpPromptScope,
    val ticket: AcpWaitTicket?,
    var state: WaitState,
    var until: Long? = null,
    val version: Long? = ticket?.attachVersion,
    val seq: Long? = ticket?.attachSeq,
) {
    fun live(now: Long) = state == WaitState.Live && now <= checkNotNull(until)
}

private class Prompt(
    val scope: AcpPromptScope,
    var status: AcpScopeStatus = AcpScopeStatus.Open,
    var winner: AwaitId? = null,
    var winnerItem: StoredQueuedControl? = null,
) {
    val sealed get() = status == AcpScopeStatus.SealedEmpty || status == AcpScopeStatus.SealedWinner
}

private class AgentSlot {
    var prompt: Prompt? = null
    val waits = mutableMapOf<AwaitId, Wait>()

    fun promptFor(p: AcpPromptScope) = prompt?.takeIf { it.scope == p }

    fun isWinner(p: AcpPromptScope, id: AwaitId): Boolean = when (val current = promptFor(p)) {
        null -> sealedWinner(p)?.awaitId == id
        else -> when (current.status) {
            AcpScopeStatus.Winner -> current.winner == id
            AcpScopeStatus.SealedWinner -> sealedWinner(p)?.awaitId == id
            else -> false
        }
    }

    fun sealedWinner(p: AcpPromptScope) = controls.firstNotNullOfOrNull {
        if (it.sealedScope == p) it.control as? TurnControl.AcpAwaitEvent else null
    }

    fun decide(prompt: Prompt, status: AcpScopeStatus, winner: AwaitId?, item: StoredQueuedControl? = null) {
        prompt.status = status
        prompt.winner = winner.takeIf { status == AcpScopeStatus.Winner }
        prompt.winnerItem = item
        for ((id, wait) in waits) if (wait.scope == prompt.scope) {
            wait.state = if (id == winner) WaitState.Winner else WaitState.Revoked
            wait.until = null
        }
    }

    fun wakeLive() {
        if (queues.isObserved) queues.publish(snapshot())
    }
    var active: TurnState.Active? = null
    /** Mirrors Redis `watchdog:turn_states`: retained across expiry until Watchdog handoff or release. */
    var retainedState: TurnState.Active? = null
    var claim: WatchdogEntry? = null
    var wakeupUntil: Long? = null
    var head: TimelineHead? = null
    var version = 0L
        private set
    val controls = mutableListOf<StoredQueuedControl>()
    val states = Topic<TurnState>()
    val queues = Topic<ControlsSnapshot>()
    val heads = Topic<TimelineHead>()

    fun validControls(): List<TurnControl> = controls.mapNotNull { it.control }

    fun snapshot() = ControlsSnapshot(version, validControls())

    fun rawSnapshot() = RawControlsSnapshot(version, controls.mapIndexed { idx, item -> item.toEntry(idx) })

    fun selectRawIndex(selection: ControlSelection): Int = when (selection) {
        ControlSelection.Head -> if (controls.isEmpty()) -1 else 0
        ControlSelection.ResumeBehindSteers -> {
            var idx = -1
            for (i in controls.indices) {
                val ctrl = controls[i].control ?: break
                if (ctrl !is TurnControl.Steer && ctrl !is TurnControl.AwaitTimeout && ctrl !is TurnControl.BuiltinAwaitEvent) {
                    if (i > 0 && (ctrl is TurnControl.Resume || ctrl is TurnControl.ClearPending)) idx = i
                    break
                }
            }
            idx
        }
    }

    fun peekHeadEntry(selection: ControlSelection): PeekedControlEntry? {
        val index = selectRawIndex(selection)
        if (index < 0) return null
        return PeekedControlEntry(controls[index].toEntry(index), version, selection)
    }

    fun ackControl(rawToken: String, expectedVersion: Long?, expectedIndex: Int?): Boolean {
        if (expectedVersion != null && version != expectedVersion) return false
        val index = expectedIndex ?: controls.indexOfFirst { it.rawToken == rawToken }
        if (controls.getOrNull(index)?.rawToken != rawToken) return false
        val item = controls.removeAt(index)
        (item.control as? TurnControl.AcpAwaitEvent)?.let { waits.remove(it.awaitId) }
        if (item.sealedScope != null) promptFor(item.sealedScope)?.status = AcpScopeStatus.SealedEmpty
        controlsChanged()
        return true
    }

    fun dequeueHead(claim: ControlClaim): Boolean {
        if (version != claim.version) return false
        val index = selectRawIndex(claim.selection)
        val item = controls.getOrNull(index) ?: return false
        if (index != claim.index || item.rawToken != claim.rawToken || item.sealedScope != null) return false
        if (item.control?.commandId != claim.control.commandId) return false
        controls.removeAt(index)
        controlsChanged()
        return true
    }

    fun verifyFailTurnHead(claim: ControlClaim): Boolean {
        if (version != claim.version) return false
        val head = controls.firstOrNull()?.control as? TurnControl.FailTurn ?: return false
        if (claim.index != 0 || controls.first().rawToken != claim.rawToken) return false
        return head.commandId == claim.control.commandId
    }

    fun controlsChanged() {
        version++
        if (queues.isObserved) queues.publish(snapshot())
    }

    fun close() {
        states.close()
        queues.close()
        heads.close()
    }
}

private data class AdmissionKey(
    val agentId: AgentId,
    /** `null` represents a legacy unscoped cutover deduplication entry. */
    val scope: ControlDeduplicationScope?,
    val commandId: String,
)
private data class Admission(val key: AdmissionKey, val fingerprint: String, val expiresAt: Long)

/** Process-local implementation of the [TurnStore] atomic operations. */
public class InMemoryTurnStore(
    private val leaseTtlMs: Long = 5_000L,
    private val claimTtlMs: Long = 10_000L,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val dedupTtlMs: Long = 86_400_000L,
    private val onWakeup: ((AgentId) -> Unit)? = null,
) : TurnStore, TimelineHeadBus {
    init {
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive." }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive." }
        require(dedupTtlMs > 0L) { "dedupTtlMs must be positive." }
    }

    private val lock = Any()
    private var closed = false
    private val agents = mutableMapOf<AgentId, AgentSlot>()
    private val errors = Topic<AgentTurnError>(TURN_ERROR_CHANNEL_CAPACITY, BufferOverflow.DROP_OLDEST)
    private val activeAgentChanges = Topic<Unit>(Channel.CONFLATED, BufferOverflow.SUSPEND)
    private val watchdog = mutableMapOf<AgentId, Long>()
    private val admissions = mutableMapOf<AdmissionKey, Admission>()
    private val expirations = PriorityQueue(compareBy(Admission::expiresAt))

    private inline fun <T> access(block: () -> T): T = synchronized(lock) {
        check(!closed) { "InMemoryTurnStore is closed." }
        block()
    }

    private fun slotFor(agentId: AgentId): AgentSlot = agents.getOrPut(agentId, ::AgentSlot)

    override val deduplicationTtlMs: Long
        get() = dedupTtlMs

    override suspend fun currentTimeMs(): Long = access { nowMs() }

    private fun liveState(agentId: AgentId, now: Long): TurnState.Active? =
        agents[agentId]?.active?.takeIf { now < watchdog.getValue(agentId) }

    private fun requireLease(agentId: AgentId, leaseId: TurnLeaseId, now: Long): TurnState.Active =
        liveState(agentId, now)?.takeIf { it.leaseId == leaseId } ?: throw TurnInvalidException()

    private fun requireRunningLease(agentId: AgentId, leaseId: TurnLeaseId) {
        if (requireLease(agentId, leaseId, nowMs()).phase is TurnPhase.Cancelling) {
            throw TurnCancellingException()
        }
    }

    override suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease = access {
        val now = nowMs()
        if (liveState(agentId, now) != null) throw TurnAlreadyActiveException()
        val slot = slotFor(agentId)
        if (slot.retainedState != null || slot.claim?.let { now < it.expectedDeadlineMs } == true) {
            throw TurnRecoveryPendingException()
        }
        val state = TurnState.Active(leaseId)
        val deadline = now + leaseTtlMs
        slot.active = state
        slot.retainedState = state
        slot.claim = null
        slot.wakeupUntil = null
        watchdog[agentId] = deadline
        slot.states.publish(state)
        activeAgentChanges.publish(Unit)
        TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease = access {
        val now = nowMs()
        requireLease(agentId, leaseId, now)
        val deadline = now + leaseTtlMs
        watchdog[agentId] = deadline
        TurnLease(leaseId, deadline, leaseTtlMs)
    }

    override suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean = access {
        requireRunningLease(agentId, leaseId)
        val slot = agents.getValue(agentId)
        if (slot.controls.isNotEmpty()) return@access false
        slot.active = null
        disarm(agentId, slot)
        slot.states.publish(TurnState.NotActive)
        activeAgentChanges.publish(Unit)
        true
    }

    override suspend fun releaseAndWake(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stopSettled: Boolean,
        wakeEvenIfIdle: Boolean,
    ): TurnReleasePhase {
        val (phase, wake) = access {
            val now = nowMs()
            val state = requireLease(agentId, leaseId, now)
            val slot = agents.getValue(agentId)
            val cancelling = state.phase is TurnPhase.Cancelling
            if (cancelling && !stopSettled) {
                throw TurnCancellingException("Turn is cancelling without durable stop settlement")
            }
            val releasePhase = if (cancelling) TurnReleasePhase.Cancelling else TurnReleasePhase.Active
            slot.active = null
            disarm(agentId, slot)
            val wake = if (slot.controls.isNotEmpty() || (!cancelling && wakeEvenIfIdle)) {
                watchdog[agentId] = now + claimTtlMs
                slot.requestWakeup(now)
            } else {
                false
            }
            slot.states.publish(TurnState.NotActive)
            activeAgentChanges.publish(Unit)
            releasePhase to wake
        }
        if (wake) onWakeup?.invoke(agentId)
        return phase
    }

    override suspend fun transitionTurnState(
        agentId: AgentId,
        expected: TurnState.Active,
        next: TurnState.Active,
    ): Boolean = access {
        if (liveState(agentId, nowMs()) != expected ||
            expected.phase is TurnPhase.Cancelling || next.phase is TurnPhase.Cancelling ||
            expected.leaseId != next.leaseId ||
            (expected.turnClock != null && expected.turnClock != next.turnClock)
        ) return@access false

        if (expected != next) {
            val slot = agents.getValue(agentId)
            slot.active = next
            slot.retainedState = next
            slot.states.publish(next)
        }
        true
    }

    override suspend fun getTurnState(agentId: AgentId): TurnState =
        access { liveState(agentId, nowMs()) ?: TurnState.NotActive }

    override fun activeAgentInvalidations(): Flow<Unit> = subscribe { activeAgentChanges to Unit }

    override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = access {
        val now = nowMs()
        val filter = agentIds?.toHashSet()
        watchdog.keys.filterTo(hashSetOf()) { (filter == null || it in filter) && liveState(it, now) != null }
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> =
        subscribe(agentId, AgentSlot::states) { liveState(agentId, nowMs()) ?: TurnState.NotActive }

    override suspend fun signalCancel(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason,
    ): StopResult = access {
        val state = liveState(agentId, nowMs()) ?: return@access StopResult.NoActiveLease
        if (state.leaseId != expectedLeaseId) return@access StopResult.LeaseChanged
        if (state.phase is TurnPhase.Cancelling) return@access StopResult.AlreadyRequested
        val slot = agents.getValue(agentId)
        val cancelling = state.copy(phase = TurnPhase.Cancelling(reason))
        slot.active = cancelling
        slot.retainedState = cancelling
        slot.states.publish(cancelling)
        StopResult.Requested
    }

    private fun active(agentId: AgentId, p: AcpPromptScope, now: Long): Boolean {
        val state = liveState(agentId, now) ?: return false
        return state.leaseId == p.leaseId && state.turnClock == p.turnClock && state.promptSeq == p.promptSeq &&
            state.phase !is TurnPhase.Cancelling
    }

    override suspend fun openAcpPromptScope(
        agentId: AgentId, expectedState: TurnState.Active, expectedControlsVersion: Long,
        invocationId: String, attachmentGeneration: Long, epoch: RevertClock,
    ): AcpPromptScope? = access {
        if (expectedState.phase !is TurnPhase.RequestLlm || expectedState.promptSeq == Long.MAX_VALUE) return@access null
        val p = AcpPromptScope(
            expectedState.leaseId, expectedState.turnClock ?: return@access null, expectedState.promptSeq + 1,
            invocationId, attachmentGeneration, epoch,
        )
        val slot = agents[agentId] ?: return@access null
        if (liveState(agentId, nowMs()) != expectedState || slot.version != expectedControlsVersion ||
            slot.prompt?.sealed == false) return@access null
        val next = expectedState.copy(promptSeq = p.promptSeq)
        slot.prompt = Prompt(p)
        slot.active = next
        slot.retainedState = next
        slot.states.publish(next)
        p
    }

    override suspend fun inspectCurrentAcpPromptScope(agentId: AgentId): Pair<AcpPromptScope, AcpScopeStatus>? =
        access { agents[agentId]?.prompt?.let { it.scope to it.status } }

    private fun deadline(now: Long, remaining: Long) =
        if (now > Long.MAX_VALUE - remaining) Long.MAX_VALUE else now + remaining

    override suspend fun armOrResumeAcpWait(
        agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId, ticket: AcpWaitTicket, remainingActiveMs: Long,
    ): AcpWaitArmResult = access {
        require(remainingActiveMs >= 0)
        val now = nowMs()
        val slot = slotFor(agentId)
        if (slot.isWinner(scope, awaitId)) return@access AcpWaitArmResult.RejectedWinner
        val prompt = slot.promptFor(scope)
        val w = slot.waits[awaitId]
        if (prompt == null || !active(agentId, scope, now) || (w != null && w.scope != scope)) {
            return@access AcpWaitArmResult.RejectedScopeInactive
        }
        if (w?.state == WaitState.Revoked) return@access AcpWaitArmResult.RejectedRevoked
        if (prompt.status != AcpScopeStatus.Open) return@access AcpWaitArmResult.RejectedScopeInactive
        if (w != null) {
            if (w.ticket == ticket && w.state == WaitState.Live) return@access AcpWaitArmResult.AlreadyLiveSameTicket
            if (ticket.attachSeq <= checkNotNull(w.seq) || ticket.attachVersion < checkNotNull(w.version)) {
                return@access AcpWaitArmResult.RejectedStaleTicket
            }
        }
        slot.waits[awaitId] = Wait(scope, ticket, WaitState.Live, deadline(now, remainingActiveMs))
        slot.wakeLive()
        AcpWaitArmResult.Armed
    }

    override suspend fun heartbeatAcpWait(
        agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId, ticket: AcpWaitTicket, remainingActiveMs: Long,
    ): AcpWaitHeartbeatResult = access {
        require(remainingActiveMs >= 0)
        val slot = slotFor(agentId)
        val now = nowMs()
        if (slot.isWinner(scope, awaitId)) return@access AcpWaitHeartbeatResult.AlreadyWinner
        val w = slot.waits[awaitId]
        if (slot.promptFor(scope)?.status != AcpScopeStatus.Open || !active(agentId, scope, now) ||
            (w != null && w.scope != scope)) return@access AcpWaitHeartbeatResult.RejectedScopeInactive
        if (w?.ticket != ticket || w.state != WaitState.Live) return@access AcpWaitHeartbeatResult.RejectedNotLive
        val expired = !w.live(now)
        w.until = deadline(now, remainingActiveMs)
        if (expired) slot.wakeLive()
        AcpWaitHeartbeatResult.Renewed
    }

    override suspend fun pauseAcpWait(
        agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId, ticket: AcpWaitTicket,
    ): AcpWaitPauseResult = access {
        val slot = slotFor(agentId)
        if (slot.isWinner(scope, awaitId)) return@access AcpWaitPauseResult.AlreadyWinner
        val prompt = slot.promptFor(scope) ?: return@access AcpWaitPauseResult.ScopeInactive
        val w = slot.waits[awaitId]
        if (prompt.status != AcpScopeStatus.Open || w?.state == WaitState.Revoked) {
            return@access AcpWaitPauseResult.AlreadySealedOrRevoked
        }
        if (w != null) {
            if (w.scope != scope) return@access AcpWaitPauseResult.ScopeInactive
            if (w.ticket != ticket &&
                (w.live(nowMs()) || checkNotNull(w.version) > ticket.attachVersion || checkNotNull(w.seq) > ticket.attachSeq)
            ) {
                return@access AcpWaitPauseResult.Superseded
            }
        }
        slot.waits[awaitId] = Wait(scope, ticket, WaitState.Paused)
        AcpWaitPauseResult.Paused
    }

    override suspend fun revokeAcpWait(
        agentId: AgentId, scope: AcpPromptScope, awaitId: AwaitId, expectedAttachVersion: Long?, expectedAttachSeq: Long?,
    ): AcpWaitRevokeResult = access {
        val slot = slotFor(agentId)
        if (slot.isWinner(scope, awaitId)) {
            return@access AcpWaitRevokeResult.ProtectedWinner
        }
        val w = slot.waits[awaitId]
        if (w == null) {
            if (slot.promptFor(scope)?.status != AcpScopeStatus.Open) return@access AcpWaitRevokeResult.NotMatched
            slot.waits[awaitId] = Wait(scope, null, WaitState.Revoked, null, expectedAttachVersion, expectedAttachSeq)
        } else {
            if (w.scope != scope ||
                (expectedAttachVersion != null && (w.version ?: 0L) > expectedAttachVersion) ||
                (expectedAttachSeq != null && (w.seq ?: 0L) > expectedAttachSeq)
            ) return@access AcpWaitRevokeResult.NotMatched
            w.state = WaitState.Revoked
            w.until = null
        }
        AcpWaitRevokeResult.Revoked
    }

    override suspend fun enqueueAcpAwaitControl(
        agentId: AgentId, control: TurnControl.AcpAwaitEvent, deduplicationScope: ControlDeduplicationScope, notAfterMs: Long?,
    ): AcpControlAdmission = access {
        val slot = slotFor(agentId)
        val now = nowMs()
        val result = appendUnseen(agentId, deduplicationScope, slot, control, fingerprint(control), now, notAfterMs) {
            val p = slot.prompt
            val w = slot.waits[control.awaitId]
            val rejection = when {
                p == null || p.status != AcpScopeStatus.Open || !control.matches(p.scope) ||
                    !active(agentId, p.scope, now) -> AcpNotLiveReason.RevokedOrScopeClosed
                w == null -> AcpNotLiveReason.Unarmed
                w.scope != p.scope || w.state == WaitState.Revoked || w.state == WaitState.Winner ->
                    AcpNotLiveReason.RevokedOrScopeClosed
                !w.live(now) -> AcpNotLiveReason.PausedOrActiveExpired
                else -> null
            }
            if (rejection != null) return@access AcpControlAdmission.NotLiveAwait(rejection)
        }
        when (result) {
            AdmissionResult.Conflict -> AcpControlAdmission.PayloadConflict
            AdmissionResult.Duplicate -> AcpControlAdmission.AlreadyAccepted
            AdmissionResult.WindowExpired -> AcpControlAdmission.WindowExpired
            AdmissionResult.Appended -> {
                slot.controlsChanged()
                AcpControlAdmission.Accepted
            }
        }
    }

    override suspend fun inspectControlsAndAcpScope(
        agentId: AgentId, scope: AcpPromptScope,
    ): AcpPreemptionInspection = access {
        val slot = slotFor(agentId)
        val p = slot.promptFor(scope)
        val now = nowMs()
        val winner = p?.winnerItem?.control as? TurnControl.AcpAwaitEvent ?: slot.sealedWinner(scope)
        AcpPreemptionInspection(slot.rawSnapshot(), p?.status, winner?.awaitId, slot.waits.filterValues {
            p?.status == AcpScopeStatus.Open && it.scope == scope && it.live(now)
        }.keys, winner?.commandId)
    }

    override suspend fun tryClaimAcpAwaitWinner(
        agentId: AgentId, scope: AcpPromptScope, expectedControlsVersion: Long, candidateIndex: Int,
        candidateRawToken: String, candidateAwaitId: AwaitId, candidateCommandId: String,
        skippedPrecedingAwaitIds: Set<AwaitId>,
    ): AcpWinnerClaimResult = access {
        val slot = slotFor(agentId)
        val p = slot.promptFor(scope)
        val now = nowMs()
        if (p == null || !active(agentId, scope, now)) return@access AcpWinnerClaimResult.Rejected("inactive")
        if (p.status == AcpScopeStatus.Winner && p.winner == candidateAwaitId) {
            return@access AcpWinnerClaimResult.AlreadyWinner(candidateAwaitId)
        }
        if (p.status != AcpScopeStatus.Open) return@access AcpWinnerClaimResult.Rejected("closed")
        val item = slot.controls.getOrNull(candidateIndex)
        if (slot.version != expectedControlsVersion || item == null || item.rawToken != candidateRawToken) {
            return@access AcpWinnerClaimResult.Rejected("changed")
        }
        val c = item.control
        if (item.sealedScope != null || c !is TurnControl.AcpAwaitEvent || !c.matches(scope) ||
            c.commandId != candidateCommandId || c.awaitId != candidateAwaitId) {
            return@access AcpWinnerClaimResult.Rejected("mismatch")
        }
        val w = slot.waits[candidateAwaitId]
        if (w == null || w.scope != scope || !w.live(now)) return@access AcpWinnerClaimResult.Rejected("not_live")
        for (id in skippedPrecedingAwaitIds) {
            val preceding = slot.waits[id] ?: continue
            if (preceding.scope == scope && preceding.live(now)) {
                return@access AcpWinnerClaimResult.Rejected("preceding_wait_became_live")
            }
        }
        slot.decide(p, AcpScopeStatus.Winner, candidateAwaitId, item)
        AcpWinnerClaimResult.Won(candidateAwaitId)
    }

    override suspend fun checkAcpWinnerStillValid(
        agentId: AgentId, scope: AcpPromptScope, winnerAwaitId: AwaitId,
    ): Boolean = access {
        val p = agents[agentId]?.promptFor(scope)
        p?.status == AcpScopeStatus.Winner && p.winner == winnerAwaitId && active(agentId, scope, nowMs())
    }

    override suspend fun arbitrateAcpPromptScope(
        agentId: AgentId, mode: AcpScopeArbitrationMode,
    ): AcpScopeArbitrationResult = access {
        val slot = slotFor(agentId)
        val (scope, ids) = when (mode) {
            is AcpScopeArbitrationMode.SealWinner -> mode.scope to mode.candidatePgAwaitIds
            is AcpScopeArbitrationMode.SealEmpty -> mode.scope to mode.candidatePgAwaitIds
            is AcpScopeArbitrationMode.RecoverStaleScope -> mode.scope to mode.candidatePgAwaitIds
            is AcpScopeArbitrationMode.ForbidNewSeal -> (mode.scope ?: slot.prompt?.scope
                ?: return@access AcpScopeArbitrationResult.SealedEmpty(emptyList())) to mode.candidatePgAwaitIds
        }
        val p = slot.promptFor(scope)
        var winner = slot.sealedWinner(scope)?.awaitId
        val valid = p != null && !p.sealed && active(agentId, scope, nowMs())
        if (winner == null && mode is AcpScopeArbitrationMode.RecoverStaleScope && valid) {
            return@access AcpScopeArbitrationResult.StillActive
        }
        var index = -1
        if (winner == null && mode is AcpScopeArbitrationMode.SealWinner) {
            val w = slot.waits[mode.winnerAwaitId]
            if (p == null || !valid || p.status != AcpScopeStatus.Winner || p.winner != mode.winnerAwaitId ||
                w?.scope != scope || w.state != WaitState.Winner) {
                return@access AcpScopeArbitrationResult.CannotSealWinner("inactive", emptyList())
            }
            index = slot.controls.indexOfFirst {
                val c = it.control
                it.rawToken == p.winnerItem?.rawToken && it.sealedScope == null && c is TurnControl.AcpAwaitEvent &&
                    c.matches(scope) && c.awaitId == mode.winnerAwaitId && c.commandId == mode.winnerCommandId
            }
            if (index < 0) return@access AcpScopeArbitrationResult.CannotSealWinner("missing_control", emptyList())
            winner = mode.winnerAwaitId
            slot.controls[index] = slot.controls[index].seal(scope)
        }
        val losers = (slot.waits.keys + ids).filter { id ->
            id != winner && slot.waits[id]?.let { it.scope == scope } != false
        }.sorted().map { AcpClosableWait(scope, it) }
        if (p != null) slot.decide(p, if (winner == null) AcpScopeStatus.SealedEmpty else AcpScopeStatus.SealedWinner, winner)
        if (index >= 0) slot.controlsChanged()
        if (winner == null) AcpScopeArbitrationResult.SealedEmpty(losers)
        else AcpScopeArbitrationResult.SealedWinner(winner, losers)
    }

    private fun AgentSlot.removeAcp(predicate: (TurnControl.AcpAwaitEvent, AcpPromptScope?) -> Boolean): Int {
        val size = controls.size
        controls.removeAll { it.control is TurnControl.AcpAwaitEvent && predicate(it.control, it.sealedScope) }
        val removed = size - controls.size
        if (removed > 0) controlsChanged()
        return removed
    }

    override suspend fun pruneClosedAcpWaits(agentId: AgentId, closedWaits: Collection<AcpClosableWait>): Int = access {
        val slot = agents[agentId] ?: return@access 0
        val targets = mutableMapOf<AwaitId, AcpPromptScope>()
        for ((scope, id) in closedWaits) {
            val w = slot.waits[id]
            if (w != null && w.scope != scope) continue
            targets[id] = scope
            if (w?.state != WaitState.Revoked || slot.promptFor(scope)?.status != AcpScopeStatus.Open) slot.waits.remove(id)
        }
        slot.removeAcp { c, proof -> proof == null && targets[c.awaitId]?.let(c::matches) == true }
    }

    override suspend fun ackTerminatedAcpControls(
        agentId: AgentId, leaseId: TurnLeaseId, terminatedAwaitIds: Set<AwaitId>,
    ): Int = access {
        requireLease(agentId, leaseId, nowMs())
        val slot = agents.getValue(agentId)
        val snapshot = slot.rawSnapshot()
        var removed = 0
        for (entry in snapshot.entries.asReversed()) {
            val control = (entry as? QueuedControlEntry.Valid)?.control as? TurnControl.AcpAwaitEvent ?: continue
            if (control.awaitId !in terminatedAwaitIds) continue
            if (!slot.ackControl(entry.rawToken, snapshot.version + removed, entry.index)) break
            removed++
        }
        removed
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission {
        if (control is TurnControl.AcpAwaitEvent) return ControlAdmission.PayloadConflict
        val fingerprint = fingerprint(control)
        val (result, wake) = access {
            val now = nowMs()
            val slot = slotFor(agentId)
            when (appendUnseen(agentId, deduplicationScope, slot, control, fingerprint, now, notAfterMs)) {
                AdmissionResult.Conflict -> ControlAdmission.PayloadConflict to false
                AdmissionResult.Duplicate -> ControlAdmission.AlreadyAccepted to false
                AdmissionResult.WindowExpired -> ControlAdmission.WindowExpired to false
                AdmissionResult.Appended -> {
                    // Never clear unprocessed expired retainedState or active Watchdog claim.
                    val wake = if (liveState(agentId, now) == null &&
                        slot.retainedState == null &&
                        slot.claim == null &&
                        slot.controls.isNotEmpty()
                    ) {
                        if (agentId !in watchdog) {
                            watchdog[agentId] = now + claimTtlMs
                        }
                        slot.requestWakeup(now)
                    } else {
                        false
                    }
                    slot.controlsChanged()
                    ControlAdmission.Accepted to wake
                }
            }
        }
        if (wake) onWakeup?.invoke(agentId)
        return result
    }

    override suspend fun hasAdmissionRecord(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): Boolean = access {
        expireAdmissions(nowMs())
        AdmissionKey(agentId, deduplicationScope, commandId) in admissions ||
            AdmissionKey(agentId, null, commandId) in admissions
    }

    private enum class AdmissionResult { Appended, Duplicate, Conflict, WindowExpired }

    private fun fingerprint(control: TurnControl): String {
        require(control.commandId.isNotBlank()) { "TurnControl.commandId must not be blank." }
        require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
        return control.canonicalIdentity()
    }

    private inline fun appendUnseen(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        slot: AgentSlot,
        control: TurnControl,
        fingerprint: String,
        now: Long,
        notAfterMs: Long?,
        repairMissingFailTurn: Boolean = false,
        validate: () -> Unit = {},
    ): AdmissionResult {
        expireAdmissions(now)
        val key = AdmissionKey(agentId, deduplicationScope, control.commandId)
        val existing = admissions[key] ?: admissions[AdmissionKey(agentId, null, control.commandId)]
        if (existing != null) {
            if (existing.fingerprint != fingerprint) return AdmissionResult.Conflict
            if (!repairMissingFailTurn) return AdmissionResult.Duplicate
        }
        if (notAfterMs != null && now > notAfterMs) {
            return AdmissionResult.WindowExpired
        }
        // As in Redis, capture a serialized value rather than keeping references to caller data.
        validate()
        val encoded = TurnControlJson.encodeToJsonElement(TurnControl.serializer(), control).jsonObject
        val deliveryId = Uuid.random().toString()
        val wire = JsonObject(encoded.mapValues { (name, value) ->
            when (name) {
                "targetEpoch", "await_id", "turn_clock", "prompt_seq" -> JsonPrimitive(value.jsonPrimitive.content)
                else -> value
            }
        } + ("delivery_id" to JsonPrimitive(deliveryId))).toString()
        val decoded = TurnControlJson.decodeFromJsonElement(TurnControl.serializer(), encoded)
        val stored = StoredQueuedControl(rawToken = wire, control = decoded, deliveryId = deliveryId)
        if (decoded is TurnControl.FailTurn) slot.controls.add(0, stored) else slot.controls.add(stored)
        val admitted = Admission(key, fingerprint, now + dedupTtlMs)
        admissions[key] = admitted
        expirations.add(admitted)
        return AdmissionResult.Appended
    }

    /** Seeds a corrupted raw control entry for testing head-of-line isolation in-memory. */
    public fun injectCorruptedControlForTest(
        agentId: AgentId,
        rawToken: String,
        commandId: String? = null,
        awaitId: AwaitId? = null,
        prepend: Boolean = true,
    ) {
        access {
            val slot = slotFor(agentId)
            val item = StoredQueuedControl(
                rawToken = rawToken,
                control = null,
                decodeError = "Injected corrupted control payload",
                commandId = commandId,
                awaitId = awaitId,
            )
            if (prepend) slot.controls.add(0, item) else slot.controls.add(item)
            slot.controlsChanged()
        }
    }

    /** Seeds a legacy unscoped admission entry to mirror v8 -> v9 cutover read-only fallback in tests. */
    internal fun seedLegacyUnscopedAdmission(
        agentId: AgentId,
        control: TurnControl,
        ttlMs: Long = dedupTtlMs,
    ) {
        require(ttlMs > 0L) { "ttlMs must be positive." }
        val fingerprint = fingerprint(control)
        access {
            val now = nowMs()
            expireAdmissions(now)
            val key = AdmissionKey(agentId, null, control.commandId)
            val admitted = Admission(key, fingerprint, now + ttlMs)
            admissions[key] = admitted
            expirations.add(admitted)
        }
    }

    internal fun legacyAdmissionRemainingTtlMs(agentId: AgentId, commandId: String): Long? = access {
        val now = nowMs()
        expireAdmissions(now)
        admissions[AdmissionKey(agentId, null, commandId)]?.let { (it.expiresAt - now).coerceAtLeast(0L) }
    }

    internal fun hasScopedAdmission(
        agentId: AgentId,
        scope: ControlDeduplicationScope,
        commandId: String,
    ): Boolean = access {
        expireAdmissions(nowMs())
        AdmissionKey(agentId, scope, commandId) in admissions
    }

    private fun expireAdmissions(now: Long) {
        while (expirations.peek()?.let { it.expiresAt <= now } == true) {
            val expired = expirations.remove()
            admissions.remove(expired.key, expired)
        }
    }

    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean = access {
        requireRunningLease(agentId, leaseId)
        agents.getValue(agentId).dequeueHead(claim)
    }

    override suspend fun peekHeadEntry(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        selection: ControlSelection,
        allowCancellingForFailTurn: Boolean,
    ): PeekedControlEntry? = access {
        val state = requireLease(agentId, leaseId, nowMs())
        if (state.phase is TurnPhase.Cancelling && !allowCancellingForFailTurn) {
            throw TurnCancellingException()
        }
        agents.getValue(agentId).peekHeadEntry(selection)
    }

    override suspend fun ackControl(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        rawToken: String,
        expectedVersion: Long?,
        expectedIndex: Int?,
    ): Boolean = access {
        requireLease(agentId, leaseId, nowMs())
        agents.getValue(agentId).ackControl(rawToken, expectedVersion, expectedIndex)
    }

    override suspend fun dequeueFailTurn(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean = access {
        requireLease(agentId, leaseId, nowMs())
        if (claim.control !is TurnControl.FailTurn || claim.selection != ControlSelection.Head) return@access false
        agents.getValue(agentId).verifyFailTurnHead(claim)
    }

    override suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot =
        access { agents[agentId]?.snapshot() ?: ControlsSnapshot(0L, emptyList()) }

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot =
        access { agents[agentId]?.rawSnapshot() ?: RawControlsSnapshot(0L, emptyList()) }

    override suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus = access {
        val now = nowMs()
        val slot = agents[agentId]
        TurnRecoveryStatus(
            liveTurn = liveState(agentId, now),
            retainedState = slot?.retainedState,
            hasActiveClaim = slot?.claim != null,
        )
    }

    override fun subscribeControls(agentId: AgentId): Flow<ControlsSnapshot> =
        subscribe(agentId, AgentSlot::queues, AgentSlot::snapshot)

    override suspend fun pruneControls(agentId: AgentId, oldRevertClock: RevertClock): List<TurnControl> = access {
        val slot = agents[agentId] ?: return@access emptyList()
        val removed = mutableListOf<TurnControl>()
        val iterator = slot.controls.iterator()
        while (iterator.hasNext()) {
            val control = iterator.next().control ?: continue
            if (control.targetEpoch?.value?.let { it <= oldRevertClock.value } == true) {
                iterator.remove()
                removed.add(control)
            }
        }
        if (removed.isNotEmpty()) slot.controlsChanged()
        removed
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        access { errors.publish(AgentTurnError(agentId, error)) }
    }

    override fun subscribeTurnErrors(): Flow<AgentTurnError> = subscribe { errors to null }

    override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
        access {
            val slot = slotFor(agentId)
            val previous = slot.head
            if (previous == null || compareHead.compare(head, previous) > 0) {
                slot.head = head
                slot.heads.publish(head)
            }
        }
    }

    override fun subscribeHead(agentId: AgentId): Flow<TimelineHead> =
        subscribe(agentId, AgentSlot::heads, AgentSlot::head)

    private fun <T : Any> subscribe(
        agentId: AgentId,
        topicOf: (AgentSlot) -> Topic<T>,
        initial: (AgentSlot) -> T?,
    ): Flow<T> = subscribe {
        val slot = slotFor(agentId)
        topicOf(slot) to initial(slot)
    }

    private fun <T : Any> subscribe(source: () -> Pair<Topic<T>, T?>): Flow<T> = flow {
        val (topic, channel) = access {
            val (topic, initial) = source()
            topic to topic.subscribe(initial)
        }
        try {
            for (value in channel) emit(value)
        } finally {
            synchronized(lock) { topic.unsubscribe(channel) }
        }
    }

    override suspend fun clearPendingWakeup(agentId: AgentId) {
        access { agents[agentId]?.wakeupUntil = null }
    }

    private fun AgentSlot.requestWakeup(now: Long): Boolean {
        if (wakeupUntil?.let { now < it } == true) return false
        wakeupUntil = now + claimTtlMs
        return true
    }

    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> = access {
        val now = nowMs()
        expireAdmissions(now)
        val due = watchdog.entries
            .filter { it.value <= now }
            .sortedWith(compareBy({ it.value }, { it.key.value.toString() }))
            .take(limit.coerceAtLeast(0))
        val evicted = mutableListOf<AgentSlot>()
        val claims = due.map { (agentId, _) ->
            val slot = agents.getValue(agentId)
            val expired = slot.retainedState ?: slot.active ?: slot.claim?.expiredTurn
            if (slot.active != null) evicted.add(slot)
            slot.active = null
            slot.retainedState = expired
            val entry = WatchdogEntry(agentId, now + claimTtlMs, Uuid.random().toString(), expired)
            slot.claim = entry
            watchdog[agentId] = entry.expectedDeadlineMs
            entry
        }
        evicted.forEach { if (it.active == null) it.states.publish(TurnState.NotActive) }
        if (evicted.isNotEmpty()) activeAgentChanges.publish(Unit)
        claims
    }

    private fun claimedSlot(entry: WatchdogEntry, now: Long): AgentSlot? =
        agents[entry.agentId]?.takeIf { slot ->
            liveState(entry.agentId, now) == null && slot.claim == entry && now < entry.expectedDeadlineMs
        }

    override suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl?,
        wakeEvenIfIdle: Boolean,
    ): Boolean {
        val wake = access {
            val now = nowMs()
            val slot = claimedSlot(entry, now) ?: return false
            val stopped = slot.retainedState?.phase is TurnPhase.Cancelling
            if (stopped && recovery != null && recovery !is TurnControl.FailTurn) return false
            val covered = when (recovery) {
                null -> false
                is TurnControl.Resume -> slot.controls.any { item ->
                    val it = item.control
                    it is TurnControl.Resume && (it.targetEpoch == null || it.targetEpoch == recovery.targetEpoch)
                }
                is TurnControl.ClearPending -> slot.controls.any { item ->
                    val it = item.control
                    it is TurnControl.ClearPending && it.targetEpoch == recovery.targetEpoch &&
                        it.includeAwaits == recovery.includeAwaits
                }
                is TurnControl.FailTurn -> slot.controls.any { item ->
                    val it = item.control
                    it is TurnControl.FailTurn && it.commandId == recovery.commandId
                }
                else -> return false
            }
            val added = recovery != null && !covered &&
                appendUnseen(
                    entry.agentId, ControlDeduplicationScope.System, slot, recovery, fingerprint(recovery), now, notAfterMs = null,
                    repairMissingFailTurn = stopped,
                ) == AdmissionResult.Appended
            if (stopped && recovery != null && !covered && !added) return false
            if (slot.controls.isEmpty() && (stopped || !wakeEvenIfIdle)) return false
            // Atomic handoff: clear the expired lease and claim, re-arm Watchdog, then wake.
            slot.retainedState = null
            slot.claim = null
            slot.wakeupUntil = null
            watchdog[entry.agentId] = now + claimTtlMs
            val wake = slot.requestWakeup(now)
            if (added) slot.controlsChanged()
            wake
        }
        if (wake) onWakeup?.invoke(entry.agentId)
        return true
    }

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean = access {
        val slot = claimedSlot(entry, nowMs()) ?: return@access false
        if (slot.controls.isNotEmpty()) return@access false
        disarm(entry.agentId, slot)
        true
    }

    override suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean = access {
        val slot = claimedSlot(entry, nowMs()) ?: return@access false
        disarm(entry.agentId, slot)
        slot.prompt = null
        slot.waits.clear()
        if (slot.controls.isNotEmpty()) {
            slot.controls.clear()
            slot.controlsChanged()
        }
        true
    }

    private fun disarm(agentId: AgentId, slot: AgentSlot) {
        slot.retainedState = null
        slot.claim = null
        slot.wakeupUntil = null
        watchdog.remove(agentId)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            errors.close()
            activeAgentChanges.close()
            agents.values.forEach(AgentSlot::close)
            agents.clear()
            watchdog.clear()
            admissions.clear()
            expirations.clear()
        }
    }

    private companion object {
        val compareHead: Comparator<TimelineHead> = compareBy({ it.revertClock.value }, { it.headIndex })
    }
}
