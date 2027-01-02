package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Tap interface accepting already-decoded shared invalidation hints from [LiveChangeReader] or the
 * process-level [CloudTurnRecoveryCoordinator] without opening a second Redis listener (§4.4).
 *
 * - Non-null [agentIds]: targeted per-agent invalidation hints; unheld/cold IDs are ignored.
 * - `null`: bulk/overflow/full-invalidation marker; invalidates strictly the currently held detail
 *   subscriber set without scanning cold agents.
 */
internal fun interface LiveChangeHintTap {
    fun onSharedInvalidationHint(agentIds: Set<AgentId>?)
}

/** Cause of a shared-channel disruption requiring held A52 detail streams to suspend trust in prior rounds (§4.4). */
internal sealed interface AgentDetailDisruptionReason {
    /** Shared `activeAgentIdInvalidations()` pub/sub connection dropped or completed unexpectedly. */
    data object SharedChannelDisconnected : AgentDetailDisruptionReason

    /** Shared healthy-state activity check failed; gate moved to unverified pending reconnect/probe. */
    data class HealthCheckFailed(
        val generation: LiveObservationGeneration,
    ) : AgentDetailDisruptionReason

    /** Process-level recovery gate tripped on corruption, run-id change, or snapshot restore (§3.5). */
    data class RecoveryFaultTriggered(
        val attempt: CloudRecoveryAttempt,
    ) : AgentDetailDisruptionReason

    /** Healthy-generation `HLEN > limit` circuit breaker paused live discovery (§3.3). */
    data class CircuitBreakerOpened(
        val generation: LiveObservationGeneration,
        val candidateCount: Long,
        val limit: Int,
        val observedAtMs: Long,
    ) : AgentDetailDisruptionReason
}

/** Cause requiring a held A52 detail subscriber to acquire a fresh atomic `TurnDetailSnapshot` baseline (§4.4). */
internal sealed interface AgentDetailRebaselineReason {
    /** Full §3.5 recovery reopened under a new generation (`ReplaceLiveBaseline`). */
    data class GenerationReplaced(
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentDetailRebaselineReason

    /** Observed a new active generation via the shared process-level activity fingerprint. */
    data class GenerationSynchronized(
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentDetailRebaselineReason

    /** Shared channel reconnected under the same Redis run generation and rediscovered retained state. */
    data class SameGenerationReconnected(
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentDetailRebaselineReason

    /** Observation circuit breaker cleared under the same valid generation. */
    data class CircuitBreakerRecovered(
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentDetailRebaselineReason

    /** Shared channel emitted an explicit `null` bulk/overflow invalidation marker. */
    data object FullInvalidationMarker : AgentDetailRebaselineReason

    /** Shared fingerprint changed without a prior baseline snapshot; re-verify held agents atomically. */
    data class FingerprintBaselineRefresh(
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentDetailRebaselineReason
}

/** Current shared-channel observation continuity state observed at subscription time or inspection (§4.4). */
internal sealed interface AgentDetailObservationState {
    /** Process startup before the first verified generation or shared-channel sync has been reported. */
    data object AwaitingInitialSync : AgentDetailObservationState

    /** Shared channel is attached; [generation] is non-null once reported by [CloudTurnRecoveryCoordinator]. */
    data class Connected(
        val generation: LiveObservationGeneration?,
    ) : AgentDetailObservationState

    /** Shared channel or recovery gate is disrupted; held detail streams must not rely on cached idle. */
    data class Disrupted(
        val reason: AgentDetailDisruptionReason,
    ) : AgentDetailObservationState
}

/**
 * Coalesced per-`AgentId` detail wakeup delivered to an active A52 detail subscriber (§4.4).
 *
 * Coalescing is strictly lossless with respect to escalation precedence:
 * `ObservationDisrupted` / `RebaselineRequired` are never downgraded to `Targeted` or `HealthRecheck`.
 */
internal sealed interface AgentDetailInvalidation {
    val agentId: AgentId

    /** Targeted per-agent wakeup routed from a decoded shared hint or held-set fingerprint diff. */
    data class Targeted(
        override val agentId: AgentId,
    ) : AgentDetailInvalidation

    /**
     * Held-set invalidation requiring a fresh atomic `TurnDetailSnapshot` baseline (on reconnect,
     * generation replacement, circuit-breaker recovery, or bulk overflow marker).
     */
    data class RebaselineRequired(
        override val agentId: AgentId,
        val reason: AgentDetailRebaselineReason,
        val recoveredFromDisruption: Boolean = false,
    ) : AgentDetailInvalidation

    /**
     * Shared channel or recovery gate disrupted; subscriber must invalidate its current observation
     * round until reconnected/reopened (never settling commands from cached idle).
     */
    data class ObservationDisrupted(
        override val agentId: AgentId,
        val reason: AgentDetailDisruptionReason,
    ) : AgentDetailInvalidation

    /**
     * Optional bounded causal recheck beat piggybacked on the existing 500ms process-level
     * `HealthFingerprintVerified` rhythm exclusively for subscribers that opted in while holding
     * in-flight command settlement obligations (§4.4 step 4). Zero extra timers or polling loops.
     */
    data class HealthRecheck(
        override val agentId: AgentId,
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentDetailInvalidation
}

/** Non-mutating diagnostic snapshot of currently held detail subscriptions (never scans cold agents). */
internal data class AgentDetailDispatcherSnapshot(
    val isClosed: Boolean,
    val observationState: AgentDetailObservationState,
    val heldAgentCount: Int,
    val totalSubscriberCount: Int,
    val heldAgentIds: Set<AgentId>,
)

/**
 * Per-subscriber registration handle bound to one [agentId] in [AgentDetailInvalidationDispatcher].
 *
 * Recommended §4.4 subscribe-before-read lifecycle:
 * 1. Register via [AgentDetailInvalidationDispatcher.subscribe] BEFORE calling
 *    `TurnStore.readTurnDetailSnapshot(agentId)` so no invalidation arriving during the initial
 *    atomic read is lost.
 * 2. Inspect [initialObservationState] and consume [receiveInvalidationOrNull] or [invalidations].
 * 3. Always invoke [close] (or [unsubscribe]) in `finally` to decrement the per-agent reference
 *    count and immediately reclaim empty buckets. Both are idempotent and concurrency-safe.
 */
internal interface AgentDetailSubscription : AutoCloseable {
    val subscriptionId: Long
    val agentId: AgentId
    val initialObservationState: AgentDetailObservationState
    val isClosed: Boolean

    /**
     * Enables or disables piggybacking on unchanged 500ms `HealthFingerprintVerified` beats while
     * this subscription holds in-flight command settlement obligations (§4.4 step 4).
     */
    fun setHealthRecheckTicksEnabled(enabled: Boolean)

    /**
     * Suspends until the next coalesced invalidation for [agentId] arrives, or returns `null` when
     * this subscription is unsubscribed or the owning dispatcher is closed. Propagates coroutine
     * cancellation without mutating the subscription (callers close in `finally`).
     */
    suspend fun receiveInvalidationOrNull(): AgentDetailInvalidation?

    /** Cold single-consumer flow emitting coalesced invalidations until unsubscribed or closed. */
    fun invalidations(): Flow<AgentDetailInvalidation>

    /** Idempotently unregisters this subscription, decrements reference count, and wakes waiters. */
    fun unsubscribe()

    override fun close() {
        unsubscribe()
    }
}

/**
 * Process-level A52 detail invalidation registry and wakeup dispatcher reusing the single API
 * process shared channel already decoded by [CloudTurnRecoveryCoordinator] and [LiveChangeReader]
 * (§2.6, §3.3, §4.4).
 *
 * Invariants:
 * - Passive and purely in-memory: opens ZERO Redis connections/listeners, launches ZERO polling
 *   coroutines/timers, never scans cold/unheld agents, and never bypasses A52 ownership checks.
 * - Routes targeted hints strictly to `hintIds ∩ heldAgentIds` in `O(min(|hintIds|, |held|))`.
 * - Routes bulk/overflow markers, disconnects, and reconnect/reopen rebaselines strictly to the
 *   currently held detail subscriber set (foreground Tabs ∪ in-flight command obligations).
 * - Reference-counts subscribers per [AgentId] and reclaims empty buckets immediately upon the
 *   final unsubscribe or concurrent [close].
 * - Non-blocking dispatch: slow A52 consumers coalesce into bounded O(1) per-subscriber state cells
 *   with escalation precedence so the shared coordinator channel can never stall.
 *
 * Host wiring points (to be connected by host assembly / [LiveChangeReader] without modifying this file):
 * - Coordinator fan-out: invoke [onCoordinatorEvent] alongside `liveChangeReader.onCoordinatorEvent(event)`
 *   in the single `CloudTurnRecoveryCoordinator(..., onEvent = ...)` callback; and/or
 * - Direct `LiveChangeReader` hint tap: forward `LiveChangeReader.onSharedInvalidationHint(agentIds)`
 *   (and disconnect/reconnect hooks) via [LiveChangeHintTap.onSharedInvalidationHint], [onDisconnected],
 *   and [onReconnected].
 */
internal class AgentDetailInvalidationDispatcher : LiveChangeHintTap, AutoCloseable {
    private val lock = Any()
    private val buckets = HashMap<AgentId, AgentBucket>()
    private var nextSubscriptionId: Long = 1L
    private var totalSubscribers: Int = 0
    private var closed: Boolean = false
    private var currentGeneration: LiveObservationGeneration? = null
    private var lastKnownRetainedIds: Set<AgentId>? = null
    private var currentObservationState: AgentDetailObservationState =
        AgentDetailObservationState.AwaitingInitialSync

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun observationState(): AgentDetailObservationState =
        synchronized(lock) { currentObservationState }

    fun heldAgentIds(): Set<AgentId> = synchronized(lock) {
        if (buckets.isEmpty()) emptySet() else LinkedHashSet(buckets.keys)
    }

    fun subscriberCount(agentId: AgentId): Int = synchronized(lock) {
        buckets[agentId]?.subscribers?.size ?: 0
    }

    fun totalSubscriberCount(): Int = synchronized(lock) { totalSubscribers }

    fun snapshot(): AgentDetailDispatcherSnapshot = synchronized(lock) {
        AgentDetailDispatcherSnapshot(
            isClosed = closed,
            observationState = currentObservationState,
            heldAgentCount = buckets.size,
            totalSubscriberCount = totalSubscribers,
            heldAgentIds = if (buckets.isEmpty()) emptySet() else LinkedHashSet(buckets.keys),
        )
    }

    /**
     * Registers one A52 detail subscriber for [agentId] before its initial atomic
     * `TurnDetailSnapshot` read. Increments the per-agent reference count and throws
     * [BackendStopping] if this dispatcher is already closed.
     */
    fun subscribe(
        agentId: AgentId,
        receiveHealthRecheckTicks: Boolean = false,
    ): AgentDetailSubscription {
        val entry = synchronized(lock) {
            if (closed) {
                throw BackendStopping()
            }
            val id = nextSubscriptionId
            check(id != Long.MAX_VALUE) {
                "AgentDetailInvalidationDispatcher subscriptionId sequence exhausted."
            }
            nextSubscriptionId = id + 1L
            val subscription = SubscriberEntry(
                dispatcher = this,
                subscriptionId = id,
                agentId = agentId,
                initialObservationState = currentObservationState,
                receiveHealthRecheckTicks = receiveHealthRecheckTicks,
            )
            val bucket = buckets.getOrPut(agentId) { AgentBucket(agentId) }
            bucket.subscribers[id] = subscription
            totalSubscribers += 1
            subscription
        }
        return entry
    }

    /**
     * Flow-scoped convenience wrapper that subscribes on collection start and guarantees reference
     * reclamation in `finally` on completion, error, or cancellation.
     */
    fun observeInvalidations(
        agentId: AgentId,
        receiveHealthRecheckTicks: Boolean = false,
    ): Flow<AgentDetailInvalidation> = flow {
        val subscription = subscribe(
            agentId = agentId,
            receiveHealthRecheckTicks = receiveHealthRecheckTicks,
        )
        try {
            while (true) {
                val next = subscription.receiveInvalidationOrNull() ?: break
                emit(next)
            }
        } finally {
            subscription.unsubscribe()
        }
    }

    /**
     * Primary host integration point matching [LiveChangeReader.onCoordinatorEvent]: consumes
     * already-decoded events from the single process-level [CloudTurnRecoveryCoordinator] without
     * creating any secondary Redis listener or polling loop.
     */
    fun onCoordinatorEvent(event: CloudTurnRecoveryCoordinatorEvent) {
        when (event) {
            is CloudTurnRecoveryCoordinatorEvent.SharedChannelHintObserved ->
                onSharedInvalidationHint(event.agentIds)

            is CloudTurnRecoveryCoordinatorEvent.HealthFingerprintVerified ->
                onHealthFingerprintVerified(event)

            is CloudTurnRecoveryCoordinatorEvent.SameGenerationRediscovered ->
                onRecoveredOrReconnected(
                    generation = event.generation,
                    candidateAgentIds = event.candidateAgentIds,
                    reason = AgentDetailRebaselineReason.SameGenerationReconnected(
                        generation = event.generation,
                        observedAtMs = event.observedAtMs,
                    ),
                )

            is CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerRecovered ->
                onRecoveredOrReconnected(
                    generation = event.generation,
                    candidateAgentIds = event.candidateAgentIds,
                    reason = AgentDetailRebaselineReason.CircuitBreakerRecovered(
                        generation = event.generation,
                        observedAtMs = event.observedAtMs,
                    ),
                )

            is CloudTurnRecoveryCoordinatorEvent.RecoveryReopened ->
                onRecoveredOrReconnected(
                    generation = event.generation,
                    candidateAgentIds = null,
                    reason = AgentDetailRebaselineReason.GenerationReplaced(
                        generation = event.generation,
                        observedAtMs = event.baseline.observedAtMs,
                    ),
                )

            is CloudTurnRecoveryCoordinatorEvent.SharedChannelDisconnected ->
                onDisconnected(
                    reason = AgentDetailDisruptionReason.SharedChannelDisconnected,
                    clearGeneration = false,
                )

            is CloudTurnRecoveryCoordinatorEvent.FaultTriggered ->
                onDisconnected(
                    reason = AgentDetailDisruptionReason.RecoveryFaultTriggered(event.attempt),
                    clearGeneration = true,
                )

            is CloudTurnRecoveryCoordinatorEvent.HealthCheckFailed ->
                onDisconnected(
                    reason = AgentDetailDisruptionReason.HealthCheckFailed(event.generation),
                    clearGeneration = false,
                )

            is CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerOpened ->
                onDisconnected(
                    reason = AgentDetailDisruptionReason.CircuitBreakerOpened(
                        generation = event.generation,
                        candidateCount = event.candidateCount,
                        limit = event.limit,
                        observedAtMs = event.observedAtMs,
                    ),
                    clearGeneration = false,
                )

            is CloudTurnRecoveryCoordinatorEvent.RecoveryBlocked,
            is CloudTurnRecoveryCoordinatorEvent.RecoverySuperseded,
            is CloudTurnRecoveryCoordinatorEvent.RecoveryAttemptUnbound,
            is CloudTurnRecoveryCoordinatorEvent.RecoveryNotActive,
            is CloudTurnRecoveryCoordinatorEvent.RunIdUnavailable,
            is CloudTurnRecoveryCoordinatorEvent.RunIdVerificationFailed,
            -> Unit
        }
    }

    /**
     * Direct tap for decoded shared hints forwarded from [LiveChangeReader.onSharedInvalidationHint]:
     * - non-null [agentIds]: wakes strictly `agentIds ∩ heldAgentIds` with [AgentDetailInvalidation.Targeted];
     * - `null`: wakes strictly all currently held detail subscribers with
     *   [AgentDetailInvalidation.RebaselineRequired] ([AgentDetailRebaselineReason.FullInvalidationMarker])
     *   without scanning cold agents.
     */
    override fun onSharedInvalidationHint(agentIds: Set<AgentId>?) {
        if (agentIds != null && agentIds.isEmpty()) return
        synchronized(lock) {
            if (closed) return
            if (agentIds == null) {
                lastKnownRetainedIds = null
                if (currentObservationState is AgentDetailObservationState.Disrupted) return
                broadcastRebaselineLocked(
                    reason = AgentDetailRebaselineReason.FullInvalidationMarker,
                    recoveredFromDisruption = false,
                )
                return
            }
            if (currentObservationState is AgentDetailObservationState.Disrupted) return
            if (buckets.isEmpty()) return
            if (agentIds.size <= buckets.size) {
                for (agentId in agentIds) {
                    val bucket = buckets[agentId] ?: continue
                    wakeBucketTargetedLocked(bucket)
                }
            } else {
                for ((agentId, bucket) in buckets) {
                    if (agentId in agentIds) {
                        wakeBucketTargetedLocked(bucket)
                    }
                }
            }
        }
    }

    /**
     * Direct disconnect/disruption notification hook for hosts forwarding [LiveChangeReader]
     * disruption edges without [CloudTurnRecoveryCoordinatorEvent].
     */
    fun onDisconnected(
        reason: AgentDetailDisruptionReason = AgentDetailDisruptionReason.SharedChannelDisconnected,
        clearGeneration: Boolean = false,
    ) {
        synchronized(lock) {
            if (closed) return
            if (clearGeneration) {
                currentGeneration = null
            }
            lastKnownRetainedIds = null
            currentObservationState = AgentDetailObservationState.Disrupted(reason)
            if (buckets.isEmpty()) return
            for (bucket in buckets.values) {
                for (entry in bucket.subscribers.values) {
                    entry.enqueueDisruptionLocked(reason)
                }
            }
        }
    }

    /**
     * Direct reconnect/rebaseline hook for hosts forwarding same-generation reconnect or
     * generation-replacement recovery edges directly to currently held detail subscribers.
     */
    fun onReconnected(
        generation: LiveObservationGeneration,
        observedAtMs: Long,
        replacedGeneration: Boolean = false,
        candidateAgentIds: Set<AgentId>? = null,
    ) {
        val reason = if (replacedGeneration) {
            AgentDetailRebaselineReason.GenerationReplaced(
                generation = generation,
                observedAtMs = observedAtMs,
            )
        } else {
            AgentDetailRebaselineReason.SameGenerationReconnected(
                generation = generation,
                observedAtMs = observedAtMs,
            )
        }
        onRecoveredOrReconnected(
            generation = generation,
            candidateAgentIds = candidateAgentIds,
            reason = reason,
        )
    }

    /**
     * Idempotently closes the dispatcher, immediately clears all held buckets, and wakes every
     * active subscriber so concurrent readers terminate cleanly without leaking references.
     */
    override fun close() {
        val toClose = synchronized(lock) {
            if (closed) {
                emptyList()
            } else {
                closed = true
                currentGeneration = null
                lastKnownRetainedIds = null
                val drained = ArrayList<SubscriberEntry>(totalSubscribers)
                for (bucket in buckets.values) {
                    for (entry in bucket.subscribers.values) {
                        entry.markClosedLocked()
                        drained.add(entry)
                    }
                }
                buckets.clear()
                totalSubscribers = 0
                drained
            }
        }
        for (entry in toClose) {
            entry.closeDoorbell()
        }
    }

    private fun onHealthFingerprintVerified(
        event: CloudTurnRecoveryCoordinatorEvent.HealthFingerprintVerified,
    ) {
        val fp = event.fingerprint
        synchronized(lock) {
            if (closed) return
            val wasDisrupted = currentObservationState is AgentDetailObservationState.Disrupted
            val generationChanged = currentGeneration != fp.generation
            val previous = event.previousCandidateAgentIds ?: lastKnownRetainedIds
            currentGeneration = fp.generation
            lastKnownRetainedIds = fp.candidateAgentIds
            currentObservationState = AgentDetailObservationState.Connected(fp.generation)
            if (buckets.isEmpty()) return

            if (generationChanged || wasDisrupted) {
                broadcastRebaselineLocked(
                    reason = AgentDetailRebaselineReason.GenerationSynchronized(
                        generation = fp.generation,
                        observedAtMs = fp.observedAtMs,
                    ),
                    recoveredFromDisruption = wasDisrupted,
                )
                return
            }

            if (event.changed) {
                if (previous == null) {
                    broadcastRebaselineLocked(
                        reason = AgentDetailRebaselineReason.FingerprintBaselineRefresh(
                            generation = fp.generation,
                            observedAtMs = fp.observedAtMs,
                        ),
                        recoveredFromDisruption = false,
                    )
                    return
                }
                for ((agentId, bucket) in buckets) {
                    val wasPresent = agentId in previous
                    val isPresent = agentId in fp.candidateAgentIds
                    if (wasPresent != isPresent) {
                        wakeBucketTargetedLocked(bucket)
                    } else {
                        wakeBucketHealthRecheckIfOptedInLocked(bucket, fp.generation, fp.observedAtMs)
                    }
                }
                return
            }

            for (bucket in buckets.values) {
                wakeBucketHealthRecheckIfOptedInLocked(bucket, fp.generation, fp.observedAtMs)
            }
        }
    }

    private fun onRecoveredOrReconnected(
        generation: LiveObservationGeneration,
        candidateAgentIds: Set<AgentId>?,
        reason: AgentDetailRebaselineReason,
    ) {
        synchronized(lock) {
            if (closed) return
            val wasDisrupted = currentObservationState is AgentDetailObservationState.Disrupted
            currentGeneration = generation
            lastKnownRetainedIds = candidateAgentIds
            currentObservationState = AgentDetailObservationState.Connected(generation)
            if (buckets.isEmpty()) return
            broadcastRebaselineLocked(
                reason = reason,
                recoveredFromDisruption = wasDisrupted,
            )
        }
    }

    private fun broadcastRebaselineLocked(
        reason: AgentDetailRebaselineReason,
        recoveredFromDisruption: Boolean,
    ) {
        if (buckets.isEmpty()) return
        for (bucket in buckets.values) {
            for (entry in bucket.subscribers.values) {
                entry.enqueueRebaselineLocked(
                    reason = reason,
                    recoveredFromDisruption = recoveredFromDisruption,
                )
            }
        }
    }

    private fun wakeBucketTargetedLocked(bucket: AgentBucket) {
        for (entry in bucket.subscribers.values) {
            entry.enqueueTargetedLocked()
        }
    }

    private fun wakeBucketHealthRecheckIfOptedInLocked(
        bucket: AgentBucket,
        generation: LiveObservationGeneration,
        observedAtMs: Long,
    ) {
        for (entry in bucket.subscribers.values) {
            if (entry.receiveHealthRecheckTicks) {
                entry.enqueueHealthRecheckLocked(generation, observedAtMs)
            }
        }
    }

    private fun unregister(entry: SubscriberEntry) {
        val shouldCloseDoorbell = synchronized(lock) {
            if (entry.closed) {
                false
            } else {
                entry.markClosedLocked()
                val bucket = buckets[entry.agentId]
                if (bucket != null && bucket.subscribers.remove(entry.subscriptionId) != null) {
                    totalSubscribers -= 1
                    if (bucket.subscribers.isEmpty()) {
                        buckets.remove(entry.agentId)
                    }
                }
                true
            }
        }
        if (shouldCloseDoorbell) {
            entry.closeDoorbell()
        }
    }

    private class AgentBucket(
        val agentId: AgentId,
    ) {
        val subscribers: LinkedHashMap<Long, SubscriberEntry> = LinkedHashMap()
    }

    private class SubscriberEntry(
        private val dispatcher: AgentDetailInvalidationDispatcher,
        override val subscriptionId: Long,
        override val agentId: AgentId,
        override val initialObservationState: AgentDetailObservationState,
        receiveHealthRecheckTicks: Boolean,
    ) : AgentDetailSubscription {
        private val doorbell = Channel<Unit>(Channel.CONFLATED)

        var receiveHealthRecheckTicks: Boolean = receiveHealthRecheckTicks
            private set
        var closed: Boolean = false
            private set

        // Coalesced pending wakeup state guarded strictly by dispatcher.lock (O(1), non-blocking).
        private var pendingDisruption: AgentDetailDisruptionReason? = null
        private var pendingRebaseline: AgentDetailRebaselineReason? = null
        private var pendingRebaselineRecovered: Boolean = false
        private var pendingTargeted: Boolean = false
        private var pendingHealthRecheckGeneration: LiveObservationGeneration? = null
        private var pendingHealthRecheckObservedAtMs: Long = 0L

        override val isClosed: Boolean
            get() = synchronized(dispatcher.lock) { closed }

        override fun setHealthRecheckTicksEnabled(enabled: Boolean) {
            synchronized(dispatcher.lock) {
                if (closed) return
                receiveHealthRecheckTicks = enabled
                if (!enabled) {
                    pendingHealthRecheckGeneration = null
                }
            }
        }

        override suspend fun receiveInvalidationOrNull(): AgentDetailInvalidation? {
            while (true) {
                val polled = synchronized(dispatcher.lock) {
                    if (closed) {
                        PollResult.Closed
                    } else {
                        val next = drainNextLocked()
                        if (next != null) PollResult.Ready(next) else PollResult.Empty
                    }
                }
                when (polled) {
                    PollResult.Closed -> return null
                    is PollResult.Ready -> return polled.invalidation
                    PollResult.Empty -> {
                        val signal = doorbell.receiveCatching()
                        if (signal.isClosed) {
                            return null
                        }
                    }
                }
            }
        }

        override fun invalidations(): Flow<AgentDetailInvalidation> = flow {
            while (true) {
                val next = receiveInvalidationOrNull() ?: break
                emit(next)
            }
        }

        override fun unsubscribe() {
            dispatcher.unregister(this)
        }

        fun enqueueTargetedLocked() {
            if (closed) return
            pendingTargeted = true
            doorbell.trySend(Unit)
        }

        fun enqueueRebaselineLocked(
            reason: AgentDetailRebaselineReason,
            recoveredFromDisruption: Boolean,
        ) {
            if (closed) return
            val hadPendingDisruption = pendingDisruption != null
            // Rebaseline supersedes an earlier pending disruption (marking recoveredFromDisruption = true),
            // and absorbs lower-priority targeted/recheck wakeups.
            pendingDisruption = null
            pendingTargeted = false
            pendingHealthRecheckGeneration = null
            val existing = pendingRebaseline
            if (existing == null || rebaselinePriority(reason) >= rebaselinePriority(existing)) {
                pendingRebaseline = reason
            }
            pendingRebaselineRecovered =
                pendingRebaselineRecovered || recoveredFromDisruption || hadPendingDisruption
            doorbell.trySend(Unit)
        }

        fun enqueueDisruptionLocked(reason: AgentDetailDisruptionReason) {
            if (closed) return
            // Disruption supersedes any pre-disruption rebaseline/targeted/recheck wakeup until recovered.
            pendingDisruption = reason
            pendingRebaseline = null
            pendingRebaselineRecovered = false
            pendingTargeted = false
            pendingHealthRecheckGeneration = null
            doorbell.trySend(Unit)
        }

        fun enqueueHealthRecheckLocked(
            generation: LiveObservationGeneration,
            observedAtMs: Long,
        ) {
            if (closed) return
            if (pendingDisruption != null || pendingRebaseline != null || pendingTargeted) {
                return
            }
            pendingHealthRecheckGeneration = generation
            pendingHealthRecheckObservedAtMs = observedAtMs
            doorbell.trySend(Unit)
        }

        fun markClosedLocked() {
            closed = true
            pendingDisruption = null
            pendingRebaseline = null
            pendingRebaselineRecovered = false
            pendingTargeted = false
            pendingHealthRecheckGeneration = null
        }

        fun closeDoorbell() {
            doorbell.close()
        }

        private fun drainNextLocked(): AgentDetailInvalidation? {
            val disruption = pendingDisruption
            if (disruption != null) {
                pendingDisruption = null
                return AgentDetailInvalidation.ObservationDisrupted(
                    agentId = agentId,
                    reason = disruption,
                )
            }
            val rebaseline = pendingRebaseline
            if (rebaseline != null) {
                val recovered = pendingRebaselineRecovered
                pendingRebaseline = null
                pendingRebaselineRecovered = false
                pendingTargeted = false
                pendingHealthRecheckGeneration = null
                return AgentDetailInvalidation.RebaselineRequired(
                    agentId = agentId,
                    reason = rebaseline,
                    recoveredFromDisruption = recovered,
                )
            }
            if (pendingTargeted) {
                pendingTargeted = false
                pendingHealthRecheckGeneration = null
                return AgentDetailInvalidation.Targeted(agentId = agentId)
            }
            val recheckGen = pendingHealthRecheckGeneration
            if (recheckGen != null) {
                val observedAt = pendingHealthRecheckObservedAtMs
                pendingHealthRecheckGeneration = null
                return AgentDetailInvalidation.HealthRecheck(
                    agentId = agentId,
                    generation = recheckGen,
                    observedAtMs = observedAt,
                )
            }
            return null
        }
    }

    private sealed interface PollResult {
        data object Closed : PollResult
        data object Empty : PollResult
        data class Ready(val invalidation: AgentDetailInvalidation) : PollResult
    }
}

private fun rebaselinePriority(reason: AgentDetailRebaselineReason): Int = when (reason) {
    is AgentDetailRebaselineReason.GenerationReplaced -> 5
    is AgentDetailRebaselineReason.GenerationSynchronized -> 4
    is AgentDetailRebaselineReason.SameGenerationReconnected -> 3
    is AgentDetailRebaselineReason.CircuitBreakerRecovered -> 3
    AgentDetailRebaselineReason.FullInvalidationMarker -> 2
    is AgentDetailRebaselineReason.FingerprintBaselineRefresh -> 1
}
