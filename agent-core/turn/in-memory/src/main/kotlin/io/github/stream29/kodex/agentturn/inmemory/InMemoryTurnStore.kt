package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.*
import kotlinx.serialization.json.*
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnDetailSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseOrigin
import io.github.stream29.kodex.agentturn.contract.TurnNotAdmittedException
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.canonicalIdentity
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.util.PriorityQueue
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TURN_ERROR_CHANNEL_CAPACITY: Int = 16
private const val MAX_ACTIVE_AGENT_HINT_KEYS: Int = 256

private class ActiveAgentHintBus {
    private class Listener {
        private val pending = LinkedHashSet<AgentId>()
        private var overflow = true // Initial gap-covering signal.
        val wake = Channel<Unit>(Channel.CONFLATED).also { it.trySend(Unit) }

        fun add(ids: Collection<AgentId>) {
            synchronized(this) {
                if (!overflow) {
                    pending.addAll(ids)
                    if (pending.size > MAX_ACTIVE_AGENT_HINT_KEYS) {
                        pending.clear()
                        overflow = true
                    }
                }
            }
            wake.trySend(Unit)
        }

        fun drain(): Pair<Boolean, Set<AgentId>?> = synchronized(this) {
            when {
                overflow -> {
                    overflow = false
                    pending.clear()
                    true to null
                }
                pending.isEmpty() -> false to null
                else -> true to LinkedHashSet(pending).also { pending.clear() }
            }
        }

        fun close() { wake.close() }
    }

    private val lock = Any()
    private val listeners = mutableSetOf<Listener>()

    fun flow(): Flow<Set<AgentId>?> = flow {
        val listener = Listener()
        synchronized(lock) { listeners.add(listener) }
        try {
            for (ignored in listener.wake) {
                val (hasValue, batch) = listener.drain()
                if (hasValue) emit(batch)
            }
        } finally {
            synchronized(lock) { listeners.remove(listener) }
            listener.close()
        }
    }

    fun publish(ids: Collection<AgentId>) {
        if (ids.isEmpty()) return
        val snapshot = synchronized(lock) { listeners.toList() }
        for (listener in snapshot) listener.add(ids)
    }

    fun close() {
        val snapshot = synchronized(lock) { listeners.toList().also { listeners.clear() } }
        snapshot.forEach(Listener::close)
    }
}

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
    val decodeError: String? = null,
    val commandId: String? = control?.commandId,
    val deliveryId: String? = null,
) {
    fun toEntry(index: Int): QueuedControlEntry = if (control != null) {
        QueuedControlEntry.Valid(rawToken, index, control, deliveryId)
    } else {
        QueuedControlEntry.Corrupted(
            rawToken = rawToken,
            index = index,
            errorMessage = decodeError ?: "Corrupted queued control",
            commandId = commandId,
        )
    }
}

private class AgentSlot {
    var active: TurnState.Active? = null
    /** Mirrors Redis `watchdog:turn_states`: retained across expiry until Watchdog handoff or release. */
    var retainedState: TurnState.Active? = null
    /** Mirrors Redis `watchdog:turn_phase_seq`: canonical `"p:<k>"` or `"i:<k>:<seq>"` while bound. */
    var rawCompanion: String? = null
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

    fun ackControl(rawToken: String, expectedVersion: Long?, expectedIndex: Int?): Boolean {
        if (expectedVersion != null && version != expectedVersion) return false
        val index = expectedIndex ?: controls.indexOfFirst { it.rawToken == rawToken }
        if (controls.getOrNull(index)?.rawToken != rawToken) return false
        controls.removeAt(index)
        controlsChanged()
        return true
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
    val scope: ControlDeduplicationScope,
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
    private val errors = mutableMapOf<ResourceOwner.User, Topic<AgentTurnError>>()
    private val activeAgentChanges = ActiveAgentHintBus()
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

    private fun liveTurnWithDeadline(agentId: AgentId, now: Long): Pair<TurnState.Active, Long>? {
        val active = agents[agentId]?.active ?: return null
        val deadline = watchdog[agentId] ?: return null
        return if (now < deadline) active to deadline else null
    }

    private fun liveState(agentId: AgentId, now: Long): TurnState.Active? =
        liveTurnWithDeadline(agentId, now)?.first

    private fun requireLease(agentId: AgentId, leaseId: TurnLeaseId, now: Long): TurnState.Active =
        liveState(agentId, now)?.takeIf { it.leaseId == leaseId } ?: throw TurnInvalidException()

    private fun requireValidCompanion(
        agentId: AgentId,
        turn: TurnState.Active?,
        rawCompanion: String?,
    ) {
        val check = validateLiveTurnCompanion(turn, rawCompanion)
        if (check is LiveTurnCompanionCheck.Corrupted) {
            throw TurnCompanionCorruptedException(agentId, check.reason)
        }
    }

    private fun observeLocked(agentId: AgentId, now: Long): LiveTurnRedisObservation {
        val slot = agents[agentId]
        val liveWithDeadline = liveTurnWithDeadline(agentId, now)
        return LiveTurnRedisObservation(
            liveTurn = liveWithDeadline?.first,
            liveLeaseDeadlineMs = liveWithDeadline?.second,
            retainedState = slot?.retainedState,
            rawCompanion = slot?.rawCompanion,
            hasActiveClaim = slot?.claim != null,
        )
    }

    override suspend fun startTurn(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease {
        require(!leaseId.isParkedStopLease()) {
            "startTurn does not accept parked-stop leaseId '${leaseId.value}'."
        }
        access {}
        verifyBeforeStart()
        currentCoroutineContext().ensureActive()
        return access {
            val now = nowMs()
            if (liveState(agentId, now) != null) throw TurnAlreadyActiveException()
            val existing = agents[agentId]
            val retained = existing?.retainedState
            if (existing != null &&
                (existing.claim != null || existing.active != null || (retained != null &&
                    (retained.phase !is TurnPhase.Cancelling || (watchdog[agentId] ?: 0L) <= now)))
            ) {
                throw TurnRecoveryPendingException()
            }
            val state: TurnState.Active
            val nextRawCompanion: String?
            val origin: TurnLeaseOrigin
            if (existing != null && retained != null) {
                when (val planned = planLiveTurnTakeover(retained, leaseId, existing.rawCompanion)) {
                    is LiveTurnCompanionMutationResult.Applied -> {
                        state = retained.copy(leaseId = leaseId)
                        nextRawCompanion = planned.companion?.encode()
                        origin = TurnLeaseOrigin.InheritedCancellation
                    }
                    is LiveTurnCompanionMutationResult.Corrupted ->
                        throw TurnCompanionCorruptedException(agentId, planned.reason)
                    is LiveTurnCompanionMutationResult.SequenceExhausted ->
                        throw TurnLiveSequenceExhaustedException(agentId, planned.current)
                    is LiveTurnCompanionMutationResult.Rejected ->
                        throw TurnStoreException(
                            "Cancellation takeover rejected for agent ${agentId.value}: ${planned.reason}",
                        )
                }
            } else {
                requireValidCompanion(agentId, null, existing?.rawCompanion)
                state = TurnState.Active(leaseId)
                nextRawCompanion = null
                origin = TurnLeaseOrigin.Fresh
            }
            val slot = existing ?: slotFor(agentId)
            val deadline = now + leaseTtlMs
            slot.active = state
            slot.retainedState = state
            slot.rawCompanion = nextRawCompanion
            slot.claim = null
            slot.wakeupUntil = null
            watchdog[agentId] = deadline
            slot.states.publish(state)
            activeAgentChanges.publish(listOf(agentId))
            TurnLease(leaseId, deadline, leaseTtlMs, origin = origin)
        }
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
        access {}
        verifyBeforeStart()
        currentCoroutineContext().ensureActive()
        return access {
            val now = nowMs()
            if (liveState(agentId, now) != null) return@access null
            val existing = agents[agentId]
            if (existing != null &&
                (existing.active != null || existing.retainedState != null || existing.claim != null)
            ) {
                return@access null
            }
            requireValidCompanion(agentId, null, existing?.rawCompanion)
            if (expectedControlsVersion != null) {
                val actualVersion = existing?.version ?: 0L
                if (actualVersion != expectedControlsVersion) return@access null
            } else if (existing != null && existing.controls.isNotEmpty()) {
                return@access null
            }
            val queueEmpty = existing == null || existing.controls.isEmpty()
            if (queueEmpty && agentId in watchdog) {
                return@access null
            }
            val slot = existing ?: slotFor(agentId)
            val state = TurnState.Active(leaseId = leaseId, turnClock = null, phase = TurnPhase.Running)
            val deadline = now + leaseTtlMs
            slot.active = state
            slot.retainedState = state
            slot.rawCompanion = null
            slot.claim = null
            slot.wakeupUntil = null
            watchdog[agentId] = deadline
            slot.states.publish(state)
            activeAgentChanges.publish(listOf(agentId))
            TurnLease(leaseId, deadline, leaseTtlMs, origin = TurnLeaseOrigin.ParkedStop)
        }
    }

    override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease = access {
        val now = nowMs()
        val state = requireLease(agentId, leaseId, now)
        val slot = agents.getValue(agentId)
        requireValidCompanion(agentId, state, slot.rawCompanion)
        val deadline = now + leaseTtlMs
        watchdog[agentId] = deadline
        TurnLease(leaseId, deadline, leaseTtlMs, origin = null)
    }

    override suspend fun finishTurnIfIdle(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long,
        preserveSealedStream: Boolean,
    ): Boolean = access {
        val state = requireLease(agentId, leaseId, nowMs())
        val slot = agents.getValue(agentId)
        requireValidCompanion(agentId, state, slot.rawCompanion)
        if (state.phase is TurnPhase.Cancelling) {
            throw TurnCancellingException()
        }
        if (slot.version != expectedControlsVersion) return@access false
        slot.active = null
        disarm(agentId, slot)
        slot.states.publish(TurnState.NotActive)
        activeAgentChanges.publish(listOf(agentId))
        true
    }

    override suspend fun releaseAndWake(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stopSettled: Boolean,
        wakeEvenIfIdle: Boolean,
        preserveSealedStream: Boolean,
    ): TurnReleasePhase {
        val (phase, wake) = access {
            val now = nowMs()
            val state = requireLease(agentId, leaseId, now)
            val slot = agents.getValue(agentId)
            requireValidCompanion(agentId, state, slot.rawCompanion)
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
            activeAgentChanges.publish(listOf(agentId))
            releasePhase to wake
        }
        if (wake) onWakeup?.invoke(agentId)
        return phase
    }

    override suspend fun transitionTurnStateWithCompanion(
        agentId: AgentId,
        expected: TurnState.Active,
        next: TurnState.Active,
        confirmIssued: Boolean,
    ): TurnStateTransitionResult = access {
        val spec = when (val prepared = prepareTurnStateTransitionSpec(expected, next, confirmIssued)) {
            is TurnStateTransitionSpecResult.Valid -> prepared.spec
            is TurnStateTransitionSpecResult.Rejected ->
                return@access TurnStateTransitionResult.Rejected(prepared.reason)
        }
        val now = nowMs()
        val liveWithDeadline = liveTurnWithDeadline(agentId, now)
        if (liveWithDeadline == null || liveWithDeadline.first != expected) {
            return@access TurnStateTransitionResult.CasMismatch
        }
        val slot = agents.getValue(agentId)
        val confirmedPg = if (spec.confirmIssued) {
            CommittedPgTurn(
                turnClock = checkNotNull(spec.expectedTurnClock),
                turnOpen = true,
                cancellingHandoffPending = false,
            )
        } else {
            null
        }
        when (
            val planned = planLiveTurnStateTransition(
                expected = expected,
                next = next,
                rawCompanion = slot.rawCompanion,
                confirmIssued = spec.confirmIssued,
                pg = confirmedPg,
                leaseDeadlineMs = liveWithDeadline.second,
                nowMs = now,
            )
        ) {
            is LiveTurnCompanionMutationResult.Corrupted ->
                TurnStateTransitionResult.Corrupted(planned.reason)
            is LiveTurnCompanionMutationResult.SequenceExhausted ->
                TurnStateTransitionResult.SequenceExhausted(planned.current)
            is LiveTurnCompanionMutationResult.Rejected ->
                TurnStateTransitionResult.Rejected(planned.reason)
            is LiveTurnCompanionMutationResult.Applied -> {
                val stateChanged = expected != next
                if (stateChanged) {
                    slot.active = next
                    slot.retainedState = next
                }
                if (planned.companionChanged) {
                    slot.rawCompanion = planned.companion?.encode()
                }
                if (stateChanged) {
                    slot.states.publish(next)
                }
                if (stateChanged || planned.companionChanged) {
                    activeAgentChanges.publish(listOf(agentId))
                }
                TurnStateTransitionResult.Applied(
                    companion = planned.companion,
                    liveState = planned.publicState,
                    companionChanged = planned.companionChanged,
                )
            }
        }
    }

    override suspend fun confirmLiveTurnIssued(
        agentId: AgentId,
        pg: CommittedPgTurn,
        expectedLeaseId: TurnLeaseId?,
        previousConfirmed: LiveTurnVersion?,
    ): LiveTurnConfirmResult = access {
        val now = nowMs()
        val observation = observeLocked(agentId, now)
        val result = planLiveTurnConfirmation(
            observation = observation,
            pg = pg,
            nowMs = now,
            expectedLeaseId = expectedLeaseId,
            previousConfirmed = previousConfirmed,
        )
        if (result is LiveTurnConfirmResult.Confirmed) {
            agents.getValue(agentId).rawCompanion = result.companion.encode()
            activeAgentChanges.publish(listOf(agentId))
        }
        result
    }

    override suspend fun inspectLiveTurnObservation(agentId: AgentId): LiveTurnObservationSnapshot = access {
        val now = nowMs()
        val observation = observeLocked(agentId, now)
        LiveTurnObservationSnapshot(
            observation = observation,
            observedAtMs = now,
            companionCheck = checkLiveTurnObservationCompanion(observation),
        )
    }

    override suspend fun getTurnState(agentId: AgentId): TurnState =
        access { liveState(agentId, nowMs()) ?: TurnState.NotActive }

    override fun activeAgentInvalidations(): Flow<Unit> = activeAgentIdInvalidations().map { }

    override fun activeAgentIdInvalidations(): Flow<Set<AgentId>?> {
        access {}
        return activeAgentChanges.flow()
    }

    override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = access {
        if (agentIds?.isEmpty() == true) return@access emptySet()
        val now = nowMs()
        (agentIds ?: watchdog.keys).filterTo(hashSetOf()) { liveState(it, now) != null }
    }

    override suspend fun hasAnyActiveAgent(agentIds: Collection<AgentId>): Boolean = access {
        if (agentIds.isEmpty()) return@access false
        val now = nowMs()
        agentIds.any { liveState(it, now) != null }
    }

    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState> =
        subscribe(agentId, AgentSlot::states) { liveState(agentId, nowMs()) ?: TurnState.NotActive }

    override suspend fun signalCancel(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason,
    ): StopResult = access {
        val state = liveState(agentId, nowMs()) ?: return@access StopResult.NoActiveLease
        if (state.leaseId.isParkedStopLease() || state.leaseId != expectedLeaseId) {
            return@access StopResult.LeaseChanged
        }
        val slot = agents.getValue(agentId)
        val planned = when (val result = planLiveTurnCancel(state, reason, slot.rawCompanion)) {
            is LiveTurnCompanionMutationResult.Applied -> result
            is LiveTurnCompanionMutationResult.Corrupted ->
                throw TurnCompanionCorruptedException(agentId, result.reason)
            is LiveTurnCompanionMutationResult.SequenceExhausted ->
                throw TurnLiveSequenceExhaustedException(agentId, result.current)
            is LiveTurnCompanionMutationResult.Rejected ->
                return@access StopResult.LeaseChanged
        }
        if (state.phase is TurnPhase.Cancelling) return@access StopResult.AlreadyRequested
        val cancelling = state.copy(phase = TurnPhase.Cancelling(reason))
        slot.active = cancelling
        slot.retainedState = cancelling
        if (planned.companionChanged) {
            slot.rawCompanion = planned.companion?.encode()
        }
        slot.states.publish(cancelling)
        activeAgentChanges.publish(listOf(agentId))
        StopResult.Requested
    }

    override suspend fun hasControlAdmission(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): Boolean {
        val fingerprint = fingerprint(control)
        return access {
            expireAdmissions(nowMs())
            admissions[AdmissionKey(agentId, deduplicationScope, control.commandId)]?.fingerprint == fingerprint
        }
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission {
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
                        slot.active == null &&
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
                    activeAgentChanges.publish(listOf(agentId))
                    ControlAdmission.Accepted to wake
                }
            }
        }
        if (wake) onWakeup?.invoke(agentId)
        return result
    }

    private enum class AdmissionResult { Appended, Duplicate, Conflict, WindowExpired }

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
        notAfterMs: Long?,
    ): AdmissionResult {
        expireAdmissions(now)
        val key = AdmissionKey(agentId, deduplicationScope, control.commandId)
        val existing = admissions[key]
        if (existing != null) {
            if (existing.fingerprint != fingerprint) return AdmissionResult.Conflict
            return AdmissionResult.Duplicate
        }
        if (notAfterMs != null && now > notAfterMs) {
            return AdmissionResult.WindowExpired
        }
        // As in Redis, capture a serialized value rather than keeping references to caller data.
        val encoded = TurnControlJson.encodeToJsonElement(TurnControl.serializer(), control).jsonObject
        val deliveryId = Uuid.random().toString()
        val wire = JsonObject(encoded.mapValues { (name, value) ->
            when (name) {
                "targetRevertClock" -> JsonPrimitive(value.jsonPrimitive.content)
                else -> value
            }
        } + ("delivery_id" to JsonPrimitive(deliveryId))).toString()
        val decoded = TurnControlJson.decodeFromJsonElement(TurnControl.serializer(), encoded)
        val stored = StoredQueuedControl(rawToken = wire, control = decoded, deliveryId = deliveryId)
        slot.controls.add(stored)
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
        prepend: Boolean = true,
    ) {
        access {
            val slot = slotFor(agentId)
            val item = StoredQueuedControl(
                rawToken = rawToken,
                control = null,
                decodeError = "Injected corrupted control payload",
                commandId = commandId,
            )
            if (prepend) slot.controls.add(0, item) else slot.controls.add(item)
            slot.controlsChanged()
            activeAgentChanges.publish(listOf(agentId))
        }
    }

    private fun expireAdmissions(now: Long) {
        while (expirations.peek()?.let { it.expiresAt <= now } == true) {
            val expired = expirations.remove()
            admissions.remove(expired.key, expired)
        }
    }

    override suspend fun ackControl(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        rawToken: String,
        expectedVersion: Long?,
        expectedIndex: Int?,
    ): Boolean = access {
        requireLease(agentId, leaseId, nowMs())
        val removed = agents.getValue(agentId).ackControl(rawToken, expectedVersion, expectedIndex)
        if (removed) activeAgentChanges.publish(listOf(agentId))
        removed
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
            retainedState = slot?.retainedState ?: slot?.active,
            hasActiveClaim = slot?.claim != null,
        )
    }

    override suspend fun readTurnDetailSnapshot(agentId: AgentId): TurnDetailSnapshot = access {
        val now = nowMs()
        val slot = agents[agentId]
        val queueVersion = slot?.version ?: 0L
        if (queueVersion < 0L) {
            throw TurnNotAdmittedException(
                "Corrupted negative controls version $queueVersion for agent ${agentId.value}.",
            )
        }
        val controls = if (slot == null || slot.controls.isEmpty()) {
            emptyList()
        } else {
            if (queueVersion == 0L) {
                throw TurnNotAdmittedException(
                    "Missing positive controls version for non-empty control queue of agent ${agentId.value}.",
                )
            }
            ArrayList<TurnControl>(slot.controls.size).apply {
                for ((index, item) in slot.controls.withIndex()) {
                    val decoded = item.control ?: throw IllegalStateException(
                        "Corrupted queued control at index $index for agent ${agentId.value}: " +
                            (item.decodeError ?: "failed to decode control payload"),
                    )
                    add(decoded)
                }
            }
        }
        val observation = observeLocked(agentId, now)
        when (val companionCheck = checkLiveTurnObservationCompanion(observation)) {
            is LiveTurnCompanionCheck.Corrupted ->
                throw TurnCompanionCorruptedException(agentId, companionCheck.reason)
            LiveTurnCompanionCheck.Absent,
            is LiveTurnCompanionCheck.Valid,
            -> Unit
        }
        TurnDetailSnapshot(
            controls = controls,
            queueVersion = queueVersion,
            internalActiveOrReserved = observation.liveTurn != null,
            retainedOrClaimed = observation.retainedState != null || observation.hasActiveClaim,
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
            if (control.targetRevertClock?.value?.let { it <= oldRevertClock.value } == true) {
                iterator.remove()
                removed.add(control)
            }
        }
        if (removed.isNotEmpty()) {
            slot.controlsChanged()
            activeAgentChanges.publish(listOf(agentId))
        }
        removed
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        access {
            val user = currentUserOrNull() ?: return@access
            errors[ResourceOwner.User(user.userId, user.tenantId)]?.publish(AgentTurnError(agentId, error))
        }
    }

    override fun subscribeTurnErrors(): Flow<AgentTurnError> = flow {
        val user = currentUser()
        val owner = ResourceOwner.User(user.userId, user.tenantId)
        val (topic, channel) = access {
            val topic = errors.getOrPut(owner) { Topic(TURN_ERROR_CHANNEL_CAPACITY, BufferOverflow.DROP_OLDEST) }
            topic to topic.subscribe(null)
        }
        try {
            for (value in channel) emit(value)
        } finally {
            synchronized(lock) {
                topic.unsubscribe(channel)
                if (!topic.isObserved) errors.remove(owner)
            }
        }
    }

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

    override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
        val (topic, channel) = access {
            val slot = slotFor(agentId)
            slot.heads to slot.heads.subscribe(slot.head)
        }
        try {
            emit(Unit)
            for (ignored in channel) emit(Unit)
        } finally {
            synchronized(lock) { topic.unsubscribe(channel) }
        }
    }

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

    override suspend fun clearWakeup(agentId: AgentId) {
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
        val notifiedIds = buildList<AgentId> {
            for ((agentId, _) in due) {
                val slot = agents.getValue(agentId)
                if (slot.active != null || slot.claim == null) add(agentId)
            }
        }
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
        if (notifiedIds.isNotEmpty()) activeAgentChanges.publish(notifiedIds)
        claims
    }

    private fun claimedSlot(entry: WatchdogEntry, now: Long): AgentSlot? =
        agents[entry.agentId]?.takeIf { slot ->
            liveState(entry.agentId, now) == null &&
                slot.active == null &&
                slot.claim == entry &&
                watchdog[entry.agentId] == entry.expectedDeadlineMs &&
                now < entry.expectedDeadlineMs
        }

    override suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl.Resume?,
        wakeEvenIfIdle: Boolean,
    ): Boolean {
        val wake = access {
            val now = nowMs()
            val slot = claimedSlot(entry, now) ?: return false
            val retained = slot.retainedState
            val stopped = retained?.phase is TurnPhase.Cancelling
            if (stopped) {
                requireValidCompanion(entry.agentId, retained, slot.rawCompanion)
            }
            if (stopped && recovery != null) return false
            val covered = recovery != null && slot.controls.any { item ->
                    val it = item.control
                    it is TurnControl.Resume && (it.targetRevertClock == null || it.targetRevertClock == recovery.targetRevertClock)
            }
            val added = recovery != null && !covered &&
                appendUnseen(
                    entry.agentId, ControlDeduplicationScope.System, slot, recovery, fingerprint(recovery), now, notAfterMs = null,
                ) == AdmissionResult.Appended
            if (recovery != null && !covered && !added) return false
            if (slot.controls.isEmpty() && !stopped && !wakeEvenIfIdle) return false
            if (!stopped) {
                slot.retainedState = null
                slot.rawCompanion = null
            }
            slot.claim = null
            slot.wakeupUntil = null
            watchdog[entry.agentId] = now + claimTtlMs
            val wake = slot.requestWakeup(now)
            if (added) slot.controlsChanged()
            activeAgentChanges.publish(listOf(entry.agentId))
            wake
        }
        if (wake) onWakeup?.invoke(entry.agentId)
        return true
    }

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean = access {
        val slot = claimedSlot(entry, nowMs()) ?: return@access false
        if (slot.controls.isNotEmpty() || slot.retainedState?.phase is TurnPhase.Cancelling) return@access false
        disarm(entry.agentId, slot)
        activeAgentChanges.publish(listOf(entry.agentId))
        true
    }

    override suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean = access {
        val slot = claimedSlot(entry, nowMs()) ?: return@access false
        disarm(entry.agentId, slot)
        if (slot.controls.isNotEmpty()) {
            slot.controls.clear()
            slot.controlsChanged()
        }
        activeAgentChanges.publish(listOf(entry.agentId))
        true
    }

    private fun disarm(agentId: AgentId, slot: AgentSlot) {
        slot.retainedState = null
        slot.rawCompanion = null
        slot.claim = null
        slot.wakeupUntil = null
        watchdog.remove(agentId)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            errors.values.toList().forEach { it.close() }
            errors.clear()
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
