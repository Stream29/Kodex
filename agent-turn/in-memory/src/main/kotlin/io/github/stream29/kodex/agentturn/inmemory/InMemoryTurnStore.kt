package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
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

private class AgentSlot {
    var active: TurnState.Active? = null
    var claim: WatchdogEntry? = null
    var wakeupUntil: Long? = null
    var head: TimelineHead? = null
    private var version = 0L
    val controls = mutableListOf<TurnControl>()
    val states = Topic<TurnState>()
    val queues = Topic<ControlsSnapshot>()
    val heads = Topic<TimelineHead>()
    val errors = Topic<TurnError>(TURN_ERROR_CHANNEL_CAPACITY, BufferOverflow.DROP_OLDEST)

    fun snapshot() = ControlsSnapshot(version, controls.toList())

    fun claimHead(selection: ControlSelection): ControlClaim? =
        controls.getOrNull(controls.candidateIndex(selection))?.let { ControlClaim(it, version, selection) }

    fun dequeueHead(claim: ControlClaim): Boolean {
        if (version != claim.version) return false
        val index = controls.candidateIndex(claim.selection)
        if (controls.getOrNull(index)?.commandId != claim.control.commandId) return false
        controls.removeAt(index)
        controlsChanged()
        return true
    }

    fun tryPopFailTurnHead(claim: ControlClaim): Boolean {
        if (version != claim.version) return false
        val head = controls.firstOrNull() as? TurnControl.FailTurn ?: return false
        if (head.commandId != claim.control.commandId) return false
        controls.removeAt(0)
        return true
    }

    fun popLeadingFailTurns(): Boolean {
        var popped = false
        while (controls.firstOrNull() is TurnControl.FailTurn) {
            controls.removeAt(0)
            popped = true
        }
        if (popped) controlsChanged()
        return popped
    }

    fun controlsChanged() {
        version++
        if (queues.isObserved) queues.publish(snapshot())
    }

    fun close() {
        states.close()
        queues.close()
        heads.close()
        errors.close()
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
) : TurnStore {
    init {
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive." }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive." }
        require(dedupTtlMs > 0L) { "dedupTtlMs must be positive." }
    }

    private val lock = Any()
    private var closed = false
    private val agents = mutableMapOf<AgentId, AgentSlot>()
    private val watchdog = mutableMapOf<AgentId, Long>()
    private val admissions = mutableMapOf<AdmissionKey, Admission>()
    private val expirations = PriorityQueue(compareBy(Admission::expiresAt))

    private inline fun <T> access(block: () -> T): T = synchronized(lock) {
        check(!closed) { "InMemoryTurnStore is closed." }
        block()
    }

    private fun slotFor(agentId: AgentId): AgentSlot = agents.getOrPut(agentId, ::AgentSlot)

    private fun liveState(agentId: AgentId, now: Long): TurnState.Active? =
        agents[agentId]?.active?.takeIf { now < watchdog.getValue(agentId) }

    private fun requireLease(agentId: AgentId, leaseId: TurnLeaseId, now: Long): TurnState.Active =
        liveState(agentId, now)?.takeIf { it.leaseId == leaseId } ?: throw TurnInvalidException()

    private fun requireRunningLease(agentId: AgentId, leaseId: TurnLeaseId) {
        if (requireLease(agentId, leaseId, nowMs()).phase == TurnPhase.Cancelling) {
            throw TurnCancellingException()
        }
    }

    override suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease = access {
        val now = nowMs()
        if (liveState(agentId, now) != null) throw TurnAlreadyActiveException()
        val slot = slotFor(agentId)
        val state = TurnState.Active(leaseId)
        val deadline = now + leaseTtlMs
        slot.active = state
        slot.claim = null
        slot.wakeupUntil = null
        watchdog[agentId] = deadline
        slot.states.publish(state)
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
        watchdog.remove(agentId)
        slot.states.publish(TurnState.NotActive)
        true
    }

    override suspend fun releaseAndWake(agentId: AgentId, leaseId: TurnLeaseId): TurnReleasePhase {
        val (phase, wake) = access {
            val now = nowMs()
            val state = requireLease(agentId, leaseId, now)
            val slot = agents.getValue(agentId)
            val releasePhase = if (state.phase == TurnPhase.Cancelling) {
                slot.popLeadingFailTurns()
                TurnReleasePhase.Cancelling
            } else {
                TurnReleasePhase.Active
            }
            slot.active = null
            disarm(agentId, slot)
            val wake = if (slot.controls.isNotEmpty()) {
                watchdog[agentId] = now + claimTtlMs
                slot.requestWakeup(now)
            } else {
                false
            }
            slot.states.publish(TurnState.NotActive)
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
            expected.phase == TurnPhase.Cancelling || next.phase == TurnPhase.Cancelling ||
            expected.leaseId != next.leaseId ||
            (expected.turnClock != null && expected.turnClock != next.turnClock)
        ) return@access false

        if (expected != next) {
            val slot = agents.getValue(agentId)
            slot.active = next
            slot.states.publish(next)
        }
        true
    }

    override suspend fun getTurnState(agentId: AgentId): TurnState =
        access { liveState(agentId, nowMs()) ?: TurnState.NotActive }

    override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = access {
        val now = nowMs()
        val filter = agentIds?.toHashSet()
        watchdog.keys.filterTo(hashSetOf()) { (filter == null || it in filter) && liveState(it, now) != null }
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> =
        subscribe(agentId, AgentSlot::states) { liveState(agentId, nowMs()) ?: TurnState.NotActive }

    override suspend fun signalCancel(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult = access {
        val state = liveState(agentId, nowMs()) ?: return@access StopResult.NoActiveLease
        if (state.leaseId != expectedLeaseId) return@access StopResult.LeaseChanged
        if (state.phase == TurnPhase.Cancelling) return@access StopResult.AlreadyRequested
        val slot = agents.getValue(agentId)
        val cancelling = state.copy(phase = TurnPhase.Cancelling)
        slot.active = cancelling
        slot.states.publish(cancelling)
        StopResult.Requested
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission {
        val fingerprint = fingerprint(control)
        val (result, wake) = access {
            val now = nowMs()
            val slot = slotFor(agentId)
            when (appendUnseen(agentId, deduplicationScope, slot, control, fingerprint, now)) {
                AdmissionResult.Conflict -> ControlAdmission.PayloadConflict to false
                AdmissionResult.Duplicate -> ControlAdmission.AlreadyAccepted to false
                AdmissionResult.Appended -> {
                    // Preserve an unclaimed expired lease's recovery obligation, and preserve a
                    // claimed Cancelling lease so Watchdog can finish Stop reconciliation.
                    val stoppedClaim = slot.claim?.expiredTurn?.phase == TurnPhase.Cancelling
                    val wake = if (slot.active == null && !stoppedClaim && slot.controls.isNotEmpty()) {
                        if (slot.claim != null || agentId !in watchdog) {
                            slot.claim = null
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

    private enum class AdmissionResult { Appended, Duplicate, Conflict }

    private fun fingerprint(control: TurnControl): String {
        require(control.commandId.isNotBlank()) { "TurnControl.commandId must not be blank." }
        require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
        return control.canonicalIdentity()
    }

    private fun appendUnseen(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        slot: AgentSlot,
        control: TurnControl,
        fingerprint: String,
        now: Long,
    ): AdmissionResult {
        expireAdmissions(now)
        val key = AdmissionKey(agentId, deduplicationScope, control.commandId)
        val existing = admissions[key] ?: admissions[AdmissionKey(agentId, null, control.commandId)]
        if (existing != null) {
            return if (existing.fingerprint == fingerprint) AdmissionResult.Duplicate else AdmissionResult.Conflict
        }
        // As in Redis, capture a serialized value rather than keeping references to caller data.
        val wire = TurnControlJson.encodeToString(TurnControl.serializer(), control)
        val decoded = TurnControlJson.decodeFromString(TurnControl.serializer(), wire)
        if (decoded is TurnControl.FailTurn) slot.controls.add(0, decoded) else slot.controls.add(decoded)
        val admitted = Admission(key, fingerprint, now + dedupTtlMs)
        admissions[key] = admitted
        expirations.add(admitted)
        return AdmissionResult.Appended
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

    override suspend fun claimHead(agentId: AgentId, leaseId: TurnLeaseId, selection: ControlSelection): ControlClaim? =
        access {
            requireRunningLease(agentId, leaseId)
            agents.getValue(agentId).claimHead(selection)
        }

    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean = access {
        requireRunningLease(agentId, leaseId)
        agents.getValue(agentId).dequeueHead(claim)
    }

    override suspend fun dequeueFailTurn(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean = access {
        val state = requireLease(agentId, leaseId, nowMs())
        if (claim.control !is TurnControl.FailTurn || claim.selection != ControlSelection.Head) return@access false
        val slot = agents.getValue(agentId)
        if (!slot.tryPopFailTurnHead(claim)) return@access false
        if (state.phase != TurnPhase.Cancelling) {
            val cancelling = state.copy(phase = TurnPhase.Cancelling)
            slot.active = cancelling
            slot.states.publish(cancelling)
        }
        slot.controlsChanged()
        true
    }

    override suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot =
        access { agents[agentId]?.snapshot() ?: ControlsSnapshot(0L, emptyList()) }

    override fun subscribeControls(agentId: AgentId): Flow<ControlsSnapshot> =
        subscribe(agentId, AgentSlot::queues, AgentSlot::snapshot)

    override suspend fun pruneControls(agentId: AgentId, oldRevertClock: RevertClock): List<TurnControl> = access {
        val slot = agents[agentId] ?: return@access emptyList()
        val removed = mutableListOf<TurnControl>()
        val iterator = slot.controls.iterator()
        while (iterator.hasNext()) {
            val control = iterator.next()
            if (control.targetEpoch?.value?.let { it <= oldRevertClock.value } == true) {
                iterator.remove()
                removed.add(control)
            }
        }
        if (removed.isNotEmpty()) slot.controlsChanged()
        removed
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        access { agents[agentId]?.errors?.publish(error) }
    }

    override fun subscribeTurnErrors(agentId: AgentId): Flow<TurnError> =
        subscribe(agentId, AgentSlot::errors) { null }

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
    ): Flow<T> = flow {
        val (topic, channel) = access {
            val slot = slotFor(agentId)
            val topic = topicOf(slot)
            topic to topic.subscribe(initial(slot))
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
            val expired = slot.active ?: slot.claim?.expiredTurn
            if (slot.active != null) evicted.add(slot)
            slot.active = null
            val entry = WatchdogEntry(agentId, now + claimTtlMs, Uuid.random().toString(), expired)
            slot.claim = entry
            watchdog[agentId] = entry.expectedDeadlineMs
            entry
        }
        evicted.forEach { if (it.active == null) it.states.publish(TurnState.NotActive) }
        claims
    }

    private fun claimedSlot(entry: WatchdogEntry, now: Long): AgentSlot? =
        agents[entry.agentId]?.takeIf { slot ->
            slot.active == null && slot.claim == entry && now < entry.expectedDeadlineMs
        }

    override suspend fun wakeWatchdogWorkIfClaimed(entry: WatchdogEntry, recovery: TurnControl?): Boolean {
        val wake = access {
            val now = nowMs()
            val slot = claimedSlot(entry, now) ?: return false
            val stopped = entry.expiredTurn?.phase == TurnPhase.Cancelling
            if (stopped && recovery != null && recovery !is TurnControl.FailTurn) return false
            if (stopped && recovery == null) slot.popLeadingFailTurns()
            val covered = when (recovery) {
                null -> false
                is TurnControl.Resume -> slot.controls.any {
                    it is TurnControl.Resume && (it.targetEpoch == null || it.targetEpoch == recovery.targetEpoch)
                }
                is TurnControl.ClearPending -> slot.controls.any {
                    it is TurnControl.ClearPending && it.targetEpoch == recovery.targetEpoch &&
                            it.includeAwaits == recovery.includeAwaits
                }
                is TurnControl.FailTurn -> slot.controls.any {
                    it is TurnControl.FailTurn && it.targetEpoch == recovery.targetEpoch
                }
                else -> return false
            }
            val added = recovery != null && !covered &&
                    appendUnseen(entry.agentId, ControlDeduplicationScope.System, slot, recovery, fingerprint(recovery), now) ==
                    AdmissionResult.Appended
            if (stopped && recovery != null && !covered && !added) return false
            if (slot.controls.isEmpty()) return false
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
        if (slot.controls.isNotEmpty()) {
            slot.controls.clear()
            slot.controlsChanged()
        }
        true
    }

    private fun disarm(agentId: AgentId, slot: AgentSlot) {
        slot.claim = null
        slot.wakeupUntil = null
        watchdog.remove(agentId)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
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
