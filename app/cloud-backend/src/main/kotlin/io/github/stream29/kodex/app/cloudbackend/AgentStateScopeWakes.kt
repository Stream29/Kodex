package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.PersonalProjectionHint
import io.github.stream29.kodex.app.backend.persistence.ProjectionHintRecheckReason
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAffectedScopes
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Non-mutating diagnostic snapshot of currently held A72 direct-parent subscriptions. */
internal data class AgentStateParentChildrenWakeSnapshot(
    val isClosed: Boolean,
    val heldParentCount: Int,
    val totalSubscriberCount: Int,
    val heldParentIds: Set<AgentId>,
)

/** Non-mutating diagnostic snapshot of currently held A72 revocation recheck subscriptions. */
internal data class AgentStateRevocationWakeSnapshot(
    val isClosed: Boolean,
    val heldTenantCount: Int,
    val heldPrincipalCount: Int,
    val totalSubscriberCount: Int,
)

/**
 * Passive, in-memory process-level implementation of [AgentStateParentChildrenWakeSource] for A72
 * direct-child scope invalidations (§2.6, §3.3, §4.5).
 *
 * Invariants:
 * - Opens ZERO Redis connections/listeners, launches ZERO polling coroutines/timers, never retains
 *   full history, never borrows personal `H` or `ActiveSet`, and never carries child rows, counts,
 *   or authorization grants.
 * - Routes known affected direct parent IDs strictly to `affectedParentIds ∩ heldParentIds` in
 *   `O(min(|affected|, |held|))`; unheld/cold parent IDs are ignored immediately.
 * - When an upstream batch cannot identify exact affected parent IDs (or a shared notification
 *   channel disconnects, overflows, or replaces Redis run generation), conservatively delivers
 *   [AgentStateParentChildrenWake.ChannelInterrupted] strictly to currently held subscribed parents
 *   so they re-verify without fabricating data or scanning cold entities.
 * - Coalesces per-subscriber wakes in O(1) with lossless escalation precedence:
 *   [AgentStateParentChildrenWake.ChannelInterrupted] is never downgraded to
 *   [AgentStateParentChildrenWake.DirectChildrenChanged].
 * - Reclaims empty parent buckets immediately on final unsubscribe or [close].
 */
internal class AgentStateParentChildrenWakeHub : AgentStateParentChildrenWakeSource, AutoCloseable {
    private val lock = Any()
    private val buckets = HashMap<AgentId, LinkedHashSet<ParentSubscriberCell>>()
    private var totalSubscribers: Int = 0
    private var closed: Boolean = false

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun heldParentIds(): Set<AgentId> = synchronized(lock) {
        if (buckets.isEmpty()) emptySet() else LinkedHashSet(buckets.keys)
    }

    fun subscriberCount(parentAgentId: AgentId): Int = synchronized(lock) {
        buckets[parentAgentId]?.size ?: 0
    }

    fun snapshot(): AgentStateParentChildrenWakeSnapshot = synchronized(lock) {
        AgentStateParentChildrenWakeSnapshot(
            isClosed = closed,
            heldParentCount = buckets.size,
            totalSubscriberCount = totalSubscribers,
            heldParentIds = if (buckets.isEmpty()) emptySet() else LinkedHashSet(buckets.keys),
        )
    }

    override fun subscribeParentChildren(parentAgentId: AgentId): Flow<AgentStateParentChildrenWake> =
        subscribeParentChildren(parentAgentId = parentAgentId, boundOwnerProvider = { null })

    /**
     * Subscribes to direct-child wakeups for [parentAgentId] while binding an optional non-blocking
     * [boundOwnerProvider] (returning `null` before the opening A72 `Snapshot` establishes target
     * ownership, and the proven target [ProjectionOwner] thereafter).
     *
     * Used strictly to scope conservative owner-level wakeups to matching held targets (plus any
     * pre-Snapshot unbound targets) without leaking unproven parent-child relationships or cross-tenant
     * noise (§4.5).
     */
    fun subscribeParentChildren(
        parentAgentId: AgentId,
        boundOwnerProvider: () -> ProjectionOwner?,
    ): Flow<AgentStateParentChildrenWake> = flow {
        currentCoroutineContext().ensureActive()
        val cell = register(parentAgentId, boundOwnerProvider)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val next = cell.receiveNextOrNull() ?: break
                emit(next)
            }
        } finally {
            unregister(parentAgentId, cell)
        }
    }

    /** Routes targeted direct-parent invalidations strictly to currently subscribed [parentAgentIds]. */
    fun notifyDirectParentsChanged(parentAgentIds: Collection<AgentId>): Int {
        if (parentAgentIds.isEmpty()) return 0
        val targets = synchronized(lock) {
            if (closed || buckets.isEmpty()) return 0
            collectMatchingSubscribersLocked(parentAgentIds)
        }
        for (cell in targets) {
            cell.offer(AgentStateParentChildrenWake.DirectChildrenChanged)
        }
        return targets.size
    }

    /** Routes one targeted direct-parent invalidation strictly if [parentAgentId] is currently held. */
    fun notifyDirectParentChanged(parentAgentId: AgentId): Int {
        val targets = synchronized(lock) {
            if (closed) return 0
            val bucket = buckets[parentAgentId] ?: return 0
            if (bucket.isEmpty()) return 0
            bucket.toList()
        }
        for (cell in targets) {
            cell.offer(AgentStateParentChildrenWake.DirectChildrenChanged)
        }
        return targets.size
    }

    /**
     * Routes durable direct-parent changes already folded by U11/U12 personal journal consumers
     * (`PersonalProjectionPump` / `WorkspaceOwnerObserver`) strictly via
     * [FoldedAffectedScopes.subagentParentIds] without borrowing personal `H` or payload bodies.
     */
    fun onFoldedAffectedScopes(affectedScopes: FoldedAffectedScopes): Int =
        notifyDirectParentsChanged(affectedScopes.subagentParentIds)

    /**
     * Routes live direct-child changes decoded by the single process-level [LiveChangeReader]
     * (`LiveOwnerSignalSink` fan-out). Extracts only known `parentAgentId`s; whenever a barrier
     * carries unidentified candidates (`identity == null` or `unconfirmedAgentIds`), generation
     * replacement, or observation pause, conservatively interrupts currently held parent scopes.
     */
    fun onLiveOwnerSignal(signal: LiveOwnerSignal): Int = when (signal) {
        is LiveOwnerSignal.PureLiveUpdate -> {
            val parentId = signal.current.identity.parentAgentId
            if (parentId != null) notifyDirectParentChanged(parentId) else 0
        }
        is LiveOwnerSignal.RrBarrierRequired -> {
            var hasUnidentifiedParent = signal.unconfirmedAgentIds.isNotEmpty()
            val parentIds = LinkedHashSet<AgentId>()
            for (entry in signal.entries) {
                entry.identity.parentAgentId?.let(parentIds::add)
            }
            for (termination in signal.terminations) {
                termination.identity.parentAgentId?.let(parentIds::add)
            }
            for (refresh in signal.refreshPgCandidates) {
                val identity = refresh.identity
                if (identity == null) {
                    hasUnidentifiedParent = true
                } else {
                    identity.parentAgentId?.let(parentIds::add)
                }
            }
            if (hasUnidentifiedParent) {
                onUnidentifiedBatchChanged("live_rr_barrier_unidentified_parent")
            } else {
                notifyDirectParentsChanged(parentIds)
            }
        }
        is LiveOwnerSignal.GenerationReplaced ->
            onChannelInterrupted("live_generation_replaced:${signal.generation.sequence}")
        is LiveOwnerSignal.ObservationPaused ->
            onChannelInterrupted("live_observation_paused:${signal.reason::class.simpleName}")
    }

    /**
     * Owner-scoped overload of [onLiveOwnerSignal] for [LiveOwnerSignalSink] taps: routes exact
     * proven `parentAgentId`s when all candidates carry verified identities, and scopes conservative
     * unidentified-parent / generation-replace / pause interrupts strictly to held parents owned by
     * [owner] (plus any pre-Snapshot unbound parents) rather than interrupting unrelated tenants.
     */
    fun onLiveOwnerSignal(
        owner: ProjectionOwner,
        signal: LiveOwnerSignal,
    ): Int = when (signal) {
        is LiveOwnerSignal.PureLiveUpdate -> {
            val parentId = signal.current.identity.parentAgentId
            if (parentId != null) notifyDirectParentChanged(parentId) else 0
        }
        is LiveOwnerSignal.RrBarrierRequired -> {
            var hasUnidentifiedParent = signal.unconfirmedAgentIds.isNotEmpty()
            val parentIds = LinkedHashSet<AgentId>()
            for (entry in signal.entries) {
                entry.identity.parentAgentId?.let(parentIds::add)
            }
            for (termination in signal.terminations) {
                termination.identity.parentAgentId?.let(parentIds::add)
            }
            for (refresh in signal.refreshPgCandidates) {
                val identity = refresh.identity
                if (identity == null) {
                    hasUnidentifiedParent = true
                } else {
                    identity.parentAgentId?.let(parentIds::add)
                }
            }
            if (hasUnidentifiedParent) {
                onUnidentifiedOwnerBatchChanged(setOf(owner), "live_rr_barrier_unidentified_parent")
            } else {
                notifyDirectParentsChanged(parentIds)
            }
        }
        is LiveOwnerSignal.GenerationReplaced ->
            onUnidentifiedOwnerBatchChanged(setOf(owner), "live_generation_replaced:${signal.generation.sequence}")
        is LiveOwnerSignal.ObservationPaused ->
            onUnidentifiedOwnerBatchChanged(setOf(owner), "live_observation_paused:${signal.reason::class.simpleName}")
    }

    /**
     * Routes durable and live direct-child scope changes from an already-computed U11
     * [JointWorkspaceDelta] without borrowing personal `H`, `ActiveSet`, or child payloads (§2.6, §4.5).
     */
    fun onJointWorkspaceDelta(delta: JointWorkspaceDelta<*>): Int = when (delta) {
        is JointWorkspaceDelta.PureLive -> {
            val parentId = delta.current.identity.parentAgentId
            if (parentId != null) notifyDirectParentChanged(parentId) else 0
        }
        is JointWorkspaceDelta.Aligned -> {
            if (delta.baselineMode == LiveBaselineMode.Replace) {
                onUnidentifiedOwnerBatchChanged(
                    owners = setOf(delta.owner),
                    reason = "workspace_generation_replaced:${delta.generation.sequence}",
                )
            } else if (delta.unconfirmedTurnAgentIds.isNotEmpty()) {
                onUnidentifiedOwnerBatchChanged(
                    owners = setOf(delta.owner),
                    reason = "workspace_aligned_unconfirmed_turns",
                )
            } else {
                val parentIds = LinkedHashSet<AgentId>(delta.folded.affectedScopes.subagentParentIds.size)
                parentIds.addAll(delta.folded.affectedScopes.subagentParentIds)
                for (live in delta.liveChanges.values) {
                    live.identity.parentAgentId?.let(parentIds::add)
                }
                for (read in delta.alignedAgents.values) {
                    read.identity.parentAgentId?.let(parentIds::add)
                }
                notifyDirectParentsChanged(parentIds)
            }
        }
    }

    /**
     * Connects the single process-level [CloudTurnRecoveryCoordinator] disconnect, reconnect,
     * circuit-breaker, fault, and generation-replacement lifecycle without opening a second Redis
     * connection (§3.3, §3.5, §4.5).
     *
     * Set [notifyOnUnmappedAgentHints] to `true` only when no parent-resolved live signal producer
     * (such as [onLiveOwnerSignal]) is attached, so raw unmapped agent-ID hints conservatively wake
     * held parent scopes. When [coveredLiveOwnersProvider] is supplied, raw unmapped live hints wake
     * strictly held parent scopes whose target owner is not currently covered by a fine-grained live
     * producer (plus any pre-Snapshot unbound parents).
     */
    fun onCoordinatorEvent(
        event: CloudTurnRecoveryCoordinatorEvent,
        notifyOnUnmappedAgentHints: Boolean = false,
        coveredLiveOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    ): Int = when (event) {
        is CloudTurnRecoveryCoordinatorEvent.SameGenerationRediscovered ->
            onChannelInterrupted("redis_same_generation_rediscovered:${event.generation.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.RecoveryReopened ->
            onChannelInterrupted("redis_generation_replaced:${event.generation.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.SharedChannelDisconnected ->
            onChannelInterrupted("redis_shared_channel_disconnected")
        is CloudTurnRecoveryCoordinatorEvent.HealthCheckFailed ->
            onChannelInterrupted("redis_health_check_failed:${event.generation.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.FaultTriggered ->
            onChannelInterrupted("redis_fault_triggered:${event.attempt.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerOpened ->
            onChannelInterrupted("redis_circuit_breaker_opened:${event.generation.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerRecovered ->
            onChannelInterrupted("redis_circuit_breaker_recovered:${event.generation.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.RecoveryBlocked ->
            onChannelInterrupted("redis_recovery_blocked:${event.attempt.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.RecoverySuperseded ->
            onChannelInterrupted("redis_recovery_superseded:${event.staleAttempt.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.RecoveryAttemptUnbound ->
            onChannelInterrupted("redis_recovery_unbound:${event.attempt.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.RecoveryNotActive ->
            onChannelInterrupted("redis_recovery_not_active:${event.attempt.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.RunIdUnavailable ->
            onChannelInterrupted("redis_run_id_unavailable")
        is CloudTurnRecoveryCoordinatorEvent.RunIdVerificationFailed ->
            onChannelInterrupted("redis_run_id_verification_failed:${event.attempt.sequence}")
        is CloudTurnRecoveryCoordinatorEvent.HealthFingerprintVerified ->
            if (notifyOnUnmappedAgentHints && event.changed) {
                if (coveredLiveOwnersProvider != null) {
                    onUnidentifiedUncoveredOwnersChanged(
                        coveredOwners = coveredLiveOwnersProvider(),
                        reason = "redis_fingerprint_changed_unmapped_parent",
                    )
                } else {
                    onUnidentifiedBatchChanged("redis_fingerprint_changed_unmapped_parent")
                }
            } else {
                0
            }
        is CloudTurnRecoveryCoordinatorEvent.SharedChannelHintObserved ->
            if (notifyOnUnmappedAgentHints && event.agentIds.isNotEmpty()) {
                if (coveredLiveOwnersProvider != null) {
                    onUnidentifiedUncoveredOwnersChanged(
                        coveredOwners = coveredLiveOwnersProvider(),
                        reason = "redis_shared_hint_unmapped_parent",
                    )
                } else {
                    onUnidentifiedBatchChanged("redis_shared_hint_unmapped_parent")
                }
            } else {
                0
            }
    }

    /**
     * Connects existing API-process `CloudCommitHints.subscribePersonalProjectionHints()` (§2.6).
     *
     * Owner-level post-commit hints do not carry individual `parentAgentId`s; when
     * [treatOwnerBatchAsUnidentified] is `true` (default conservative fallback when an owner has no
     * finer [onFoldedAffectedScopes] consumer running), held parent scopes receive
     * [AgentStateParentChildrenWake.ChannelInterrupted] without exposing owner lists or `H`.
     * When [coveredOwnersProvider] is supplied, owners already covered by an active durable
     * [FoldedAffectedScopes] tap are excluded and conservative interrupts target strictly held
     * parents belonging to uncovered hinted owners (plus any pre-Snapshot unbound parents).
     */
    fun onPersonalProjectionHint(
        hint: PersonalProjectionHint,
        treatOwnerBatchAsUnidentified: Boolean = true,
        coveredOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    ): Int = when (hint) {
        is PersonalProjectionHint.RecheckAll -> when (hint.reason) {
            ProjectionHintRecheckReason.SubscriptionConfirmed -> 0
            ProjectionHintRecheckReason.NotificationDisconnected,
            ProjectionHintRecheckReason.NotificationReconnected,
            ProjectionHintRecheckReason.Overflow,
            -> onChannelInterrupted("pg_personal_hints:${hint.reason.name}")
        }
        is PersonalProjectionHint.Owners ->
            if (treatOwnerBatchAsUnidentified) {
                val uncoveredOwners = if (coveredOwnersProvider == null) {
                    hint.owners
                } else {
                    val covered = coveredOwnersProvider()
                    hint.owners.filterTo(LinkedHashSet(hint.owners.size)) { it !in covered }
                }
                if (uncoveredOwners.isEmpty()) {
                    0
                } else {
                    onUnidentifiedOwnerBatchChanged(
                        owners = uncoveredOwners,
                        reason = "pg_owner_batch_unidentified_parent",
                    )
                }
            } else {
                0
            }
    }

    /**
     * Conservatively interrupts strictly currently held parent subscribers whose proven target owner
     * is in [owners] (plus pre-Snapshot subscribers whose owner is not yet bound), without fabricating
     * parent-child facts or waking unrelated tenants (§4.5).
     */
    fun onUnidentifiedOwnerBatchChanged(
        owners: Set<ProjectionOwner>,
        reason: String,
    ): Int {
        require(reason.isNotBlank()) { "ChannelInterrupted reason must not be blank." }
        if (owners.isEmpty()) return 0
        val targets = synchronized(lock) {
            if (closed || buckets.isEmpty()) return 0
            collectSubscribersMatchingOwnerFilterLocked { boundOwner ->
                boundOwner == null || boundOwner in owners
            }
        }
        if (targets.isEmpty()) return 0
        val wake = AgentStateParentChildrenWake.ChannelInterrupted(reason)
        for (cell in targets) {
            cell.offer(wake)
        }
        return targets.size
    }

    /**
     * Conservatively interrupts strictly currently held parent subscribers whose proven target owner
     * is NOT in [coveredOwners] (plus pre-Snapshot unbound subscribers) when a coarse process-level
     * hint lacks `parentAgentId` granularity (§4.5).
     */
    fun onUnidentifiedUncoveredOwnersChanged(
        coveredOwners: Set<ProjectionOwner>,
        reason: String,
    ): Int {
        require(reason.isNotBlank()) { "ChannelInterrupted reason must not be blank." }
        val targets = synchronized(lock) {
            if (closed || buckets.isEmpty()) return 0
            collectSubscribersMatchingOwnerFilterLocked { boundOwner ->
                boundOwner == null || boundOwner !in coveredOwners
            }
        }
        if (targets.isEmpty()) return 0
        val wake = AgentStateParentChildrenWake.ChannelInterrupted(reason)
        for (cell in targets) {
            cell.offer(wake)
        }
        return targets.size
    }

    /** Conservatively interrupts strictly the currently held parent scopes when a batch omits exact parent IDs. */
    fun onUnidentifiedBatchChanged(reason: String): Int = onChannelInterrupted(reason)

    /** Conservatively interrupts strictly the currently held parent scopes on channel disconnect/overflow/generation change. */
    fun onChannelInterrupted(reason: String): Int {
        require(reason.isNotBlank()) { "ChannelInterrupted reason must not be blank." }
        val targets = synchronized(lock) {
            if (closed || buckets.isEmpty()) return 0
            collectAllSubscribersLocked()
        }
        val wake = AgentStateParentChildrenWake.ChannelInterrupted(reason)
        for (cell in targets) {
            cell.offer(wake)
        }
        return targets.size
    }

    /** Idempotently closes this hub and ends all active subscriber flows. */
    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            val snapshot = collectAllSubscribersLocked()
            buckets.clear()
            totalSubscribers = 0
            snapshot
        }
        for (cell in active) {
            cell.close()
        }
    }

    private fun register(
        parentAgentId: AgentId,
        boundOwnerProvider: () -> ProjectionOwner?,
    ): ParentSubscriberCell {
        val cell = ParentSubscriberCell(boundOwnerProvider)
        synchronized(lock) {
            if (closed) throw BackendStopping()
            val bucket = buckets.getOrPut(parentAgentId) { LinkedHashSet() }
            bucket.add(cell)
            totalSubscribers += 1
        }
        return cell
    }

    private fun unregister(parentAgentId: AgentId, cell: ParentSubscriberCell) {
        synchronized(lock) {
            val bucket = buckets[parentAgentId]
            if (bucket != null && bucket.remove(cell)) {
                totalSubscribers -= 1
                if (bucket.isEmpty()) {
                    buckets.remove(parentAgentId)
                }
            }
        }
        cell.close()
    }

    private fun collectMatchingSubscribersLocked(parentAgentIds: Collection<AgentId>): List<ParentSubscriberCell> {
        val matched = ArrayList<ParentSubscriberCell>()
        if (parentAgentIds.size <= buckets.size) {
            val seen = if (parentAgentIds is Set<AgentId>) null else HashSet<AgentId>(parentAgentIds.size)
            for (parentId in parentAgentIds) {
                if (seen != null && !seen.add(parentId)) continue
                val bucket = buckets[parentId] ?: continue
                matched.addAll(bucket)
            }
        } else {
            val lookup = if (parentAgentIds is Set<AgentId>) parentAgentIds else parentAgentIds.toHashSet()
            for ((parentId, bucket) in buckets) {
                if (parentId in lookup) {
                    matched.addAll(bucket)
                }
            }
        }
        return matched
    }

    private fun collectAllSubscribersLocked(): List<ParentSubscriberCell> {
        val all = ArrayList<ParentSubscriberCell>(totalSubscribers)
        for (bucket in buckets.values) {
            all.addAll(bucket)
        }
        return all
    }

    private fun collectSubscribersMatchingOwnerFilterLocked(
        predicate: (ProjectionOwner?) -> Boolean,
    ): List<ParentSubscriberCell> {
        val matched = ArrayList<ParentSubscriberCell>()
        for (bucket in buckets.values) {
            for (cell in bucket) {
                if (predicate(cell.boundOwnerOrNull())) {
                    matched.add(cell)
                }
            }
        }
        return matched
    }
}

/**
 * Passive, in-memory process-level implementation of [AgentStateRevocationWakeSource] for A72
 * immediate authorization re-verification pulses (§4.5).
 *
 * Invariants:
 * - Emits strictly `Unit` recheck pulses to currently held A72 subscribers; NEVER treats a browser
 *   session, device token, or AgentCli credential invalidation as user or tenant deletion.
 * - Never opens Redis connections, launches polling coroutines/timers, reads secrets/credentials,
 *   retains historical events, or bypasses authoritative primary PG `reverifyOutbound`.
 * - Routes caller-scoped credential invalidations strictly to `(tenantId, userId)`; routes
 *   user/role/deletion membership changes to `(tenantId, userId)` plus (by default) held tenant
 *   managers (`role.canManageTenant`) in the same tenant so cross-owner managers immediately recheck
 *   when a peer target owner is deleting (§4.5).
 * - Reclaims empty principal/tenant buckets immediately on final unsubscribe or [close].
 */
internal class AgentStateRevocationWakeHub : AgentStateRevocationWakeSource, AutoCloseable {
    private val lock = Any()
    private val byPrincipal = HashMap<PrincipalKey, LinkedHashSet<RevocationSubscriberCell>>()
    private val byTenant = HashMap<TenantId, LinkedHashSet<RevocationSubscriberCell>>()
    private val byUserId = HashMap<UserId, LinkedHashSet<RevocationSubscriberCell>>()
    private var totalSubscribers: Int = 0
    private var closed: Boolean = false

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun subscriberCount(tenantId: TenantId, userId: UserId): Int = synchronized(lock) {
        byPrincipal[PrincipalKey(tenantId, userId)]?.size ?: 0
    }

    fun snapshot(): AgentStateRevocationWakeSnapshot = synchronized(lock) {
        AgentStateRevocationWakeSnapshot(
            isClosed = closed,
            heldTenantCount = byTenant.size,
            heldPrincipalCount = byPrincipal.size,
            totalSubscriberCount = totalSubscribers,
        )
    }

    override fun subscribeRevocations(caller: UserContext): Flow<Unit> = flow {
        currentCoroutineContext().ensureActive()
        val cell = register(caller)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!cell.awaitPulse()) break
                emit(Unit)
            }
        } finally {
            unregister(cell)
        }
    }

    /**
     * Signals immediate re-verification for active A72 streams belonging to `(tenantId, userId)`
     * after a browser session, device token, or AgentCli credential revocation (e.g., alongside
     * `CloudBusinessSubscriptions.revokeBrowser` / `revokeDevice` / `revokeAgentCli`).
     *
     * Strictly a recheck pulse: never marks the principal or tenant as deleted and never affects
     * other users or other valid credentials of the same user.
     */
    fun notifyCredentialInvalidated(tenantId: TenantId, userId: UserId): Int {
        val targets = synchronized(lock) {
            if (closed) return 0
            byPrincipal[PrincipalKey(tenantId, userId)]?.toList().orEmpty()
        }
        return pulseAll(targets)
    }

    /** Convenience overload scoping a single-credential invalidation pulse to [caller]. */
    fun notifyCredentialInvalidated(caller: UserContext): Int =
        notifyCredentialInvalidated(tenantId = caller.tenantId, userId = caller.userId)

    /**
     * Connects `monitorAuthRevocations` / `CloudBusinessSubscriptions.reverifyActive(scope)`
     * (`AuthRevocationScope.All` or `AuthRevocationScope.AgentCli`) as an immediate recheck pulse
     * across currently held A72 subscribers without equating token revocation to principal deletion.
     */
    fun onAuthRevocationScope(
        @Suppress("UNUSED_PARAMETER") scope: AuthRevocationScope,
    ): Int = pulseAllHeldSubscribers()

    /**
     * Signals immediate re-verification when [userId] in [tenantId] changes role, loses membership,
     * or enters `deleting_at IS NOT NULL`.
     *
     * Always wakes subscribers for `(tenantId, userId)`. When [includeTenantManagers] is `true`
     * (default), also wakes held subscribers in [tenantId] whose `caller.role.canManageTenant` is
     * `true` so cross-owner managers observing [userId]'s target immediately re-verify owner liveness
     * and drop outbound frames (§4.5).
     */
    fun notifyUserAccessChanged(
        tenantId: TenantId,
        userId: UserId,
        includeTenantManagers: Boolean = true,
    ): Int {
        val targets = synchronized(lock) {
            if (closed) return 0
            val matched = LinkedHashSet<RevocationSubscriberCell>()
            byPrincipal[PrincipalKey(tenantId, userId)]?.let(matched::addAll)
            if (includeTenantManagers) {
                byTenant[tenantId]?.forEach { cell ->
                    if (cell.caller.role.canManageTenant) {
                        matched.add(cell)
                    }
                }
            }
            matched.toList()
        }
        return pulseAll(targets)
    }

    /**
     * Connects callers that only provide [userId] (such as `CloudBusinessSubscriptions.reverifyUser`).
     * Wakes matching held subscribers and, when [includeTenantManagers] is `true`, wakes held tenant
     * managers in the affected held tenant(s)—or conservatively all held tenant managers when [userId]
     * has no direct A72 subscription of its own so tenant membership cannot be deduced without PG.
     */
    fun notifyUserAccessChanged(
        userId: UserId,
        includeTenantManagers: Boolean = true,
    ): Int {
        val targets = synchronized(lock) {
            if (closed) return 0
            val direct = byUserId[userId]
            val matched = LinkedHashSet<RevocationSubscriberCell>()
            if (direct != null) {
                matched.addAll(direct)
            }
            if (includeTenantManagers) {
                if (direct != null) {
                    val tenants = HashSet<TenantId>()
                    for (cell in direct) {
                        tenants.add(cell.caller.tenantId)
                    }
                    for (tenantId in tenants) {
                        byTenant[tenantId]?.forEach { cell ->
                            if (cell.caller.role.canManageTenant) {
                                matched.add(cell)
                            }
                        }
                    }
                } else {
                    // Tenant of userId is unknown without DB lookup: conservatively recheck held managers.
                    for (bucket in byTenant.values) {
                        for (cell in bucket) {
                            if (cell.caller.role.canManageTenant) {
                                matched.add(cell)
                            }
                        }
                    }
                }
            }
            matched.toList()
        }
        return pulseAll(targets)
    }

    /**
     * Signals immediate re-verification for all currently held A72 subscribers in [tenantId]
     * (e.g., tenant deletion or tenant-level membership/role updates).
     */
    fun notifyTenantAccessChanged(tenantId: TenantId): Int {
        val targets = synchronized(lock) {
            if (closed) return 0
            byTenant[tenantId]?.toList().orEmpty()
        }
        return pulseAll(targets)
    }

    /**
     * Connects process-level `MemberRemovalsPending` / tenant-or-user-unspecified removal hints:
     * pulses all currently held A72 subscribers for immediate primary-PG re-verification.
     */
    fun notifyMemberRemovalsPending(): Int = pulseAllHeldSubscribers()

    /**
     * Connects revocation/auth-hint channel disconnects, reconnects, or overflows: pulses all
     * currently held A72 subscribers for immediate re-verification without assuming deletion.
     */
    fun notifyRevocationChannelInterrupted(reason: String): Int {
        require(reason.isNotBlank()) { "Revocation channel interruption reason must not be blank." }
        return pulseAllHeldSubscribers()
    }

    /** Idempotently closes this hub and ends all active subscriber flows. */
    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            val all = collectAllSubscribersLocked()
            byPrincipal.clear()
            byTenant.clear()
            byUserId.clear()
            totalSubscribers = 0
            all
        }
        for (cell in active) {
            cell.close()
        }
    }

    private fun pulseAllHeldSubscribers(): Int {
        val targets = synchronized(lock) {
            if (closed || totalSubscribers == 0) return 0
            collectAllSubscribersLocked()
        }
        return pulseAll(targets)
    }

    private fun pulseAll(targets: List<RevocationSubscriberCell>): Int {
        for (cell in targets) {
            cell.pulse()
        }
        return targets.size
    }

    private fun register(caller: UserContext): RevocationSubscriberCell {
        val cell = RevocationSubscriberCell(caller)
        val key = PrincipalKey(caller.tenantId, caller.userId)
        synchronized(lock) {
            if (closed) throw BackendStopping()
            byPrincipal.getOrPut(key) { LinkedHashSet() }.add(cell)
            byTenant.getOrPut(caller.tenantId) { LinkedHashSet() }.add(cell)
            byUserId.getOrPut(caller.userId) { LinkedHashSet() }.add(cell)
            totalSubscribers += 1
        }
        return cell
    }

    private fun unregister(cell: RevocationSubscriberCell) {
        val key = PrincipalKey(cell.caller.tenantId, cell.caller.userId)
        synchronized(lock) {
            val principalBucket = byPrincipal[key]
            val removed = principalBucket != null && principalBucket.remove(cell)
            if (principalBucket != null && principalBucket.isEmpty()) {
                byPrincipal.remove(key)
            }
            val tenantBucket = byTenant[cell.caller.tenantId]
            if (tenantBucket != null) {
                tenantBucket.remove(cell)
                if (tenantBucket.isEmpty()) {
                    byTenant.remove(cell.caller.tenantId)
                }
            }
            val userBucket = byUserId[cell.caller.userId]
            if (userBucket != null) {
                userBucket.remove(cell)
                if (userBucket.isEmpty()) {
                    byUserId.remove(cell.caller.userId)
                }
            }
            if (removed) {
                totalSubscribers -= 1
            }
        }
        cell.close()
    }

    private fun collectAllSubscribersLocked(): List<RevocationSubscriberCell> {
        val all = ArrayList<RevocationSubscriberCell>(totalSubscribers)
        for (bucket in byPrincipal.values) {
            all.addAll(bucket)
        }
        return all
    }
}

/**
 * Process-level holder pairing [AgentStateParentChildrenWakeHub] and [AgentStateRevocationWakeHub]
 * for host assembly wiring into [CompositeAgentStateWakeSource] without introducing a background
 * service, second polling loop, or dedicated Redis connection (§2.6, §3.3, §4.5).
 */
internal class AgentStateScopeWakeHubs(
    val parentChildren: AgentStateParentChildrenWakeHub = AgentStateParentChildrenWakeHub(),
    val revocations: AgentStateRevocationWakeHub = AgentStateRevocationWakeHub(),
) : AutoCloseable {
    fun createWakeSource(
        turnStore: RedisTurnStoreHandle,
        recoveryGate: CloudTurnRecoveryGate,
        commitHints: CloudCommitHints? = null,
    ): CompositeAgentStateWakeSource = CompositeAgentStateWakeSource(
        turnStore = turnStore,
        recoveryGate = recoveryGate,
        commitHints = commitHints,
        parentChildrenWakeSource = parentChildren,
        revocationWakeSource = revocations,
    )

    /**
     * Creates an owner-scoped [AgentStateObservationWakeSource] reusing [CompositeAgentStateWakeSource]
     * while forwarding each A72 stream's proven [boundOwnerProvider] into
     * [AgentStateParentChildrenWakeHub.subscribeParentChildren] so owner-level conservative rechecks
     * target only matching held owners (plus pre-Snapshot unbound streams) without opening new Redis
     * connections or modifying [AgentStateObservationStream] (§2.6, §4.5).
     */
    fun createOwnerScopedWakeSource(
        turnStore: RedisTurnStoreHandle,
        recoveryGate: CloudTurnRecoveryGate,
        commitHints: CloudCommitHints? = null,
    ): AgentStateObservationWakeSource = AgentStateObservationWakeSource { caller, targetAgentId, boundOwnerProvider ->
        val scopedParentSource = AgentStateParentChildrenWakeSource { parentId ->
            parentChildren.subscribeParentChildren(
                parentAgentId = parentId,
                boundOwnerProvider = boundOwnerProvider,
            )
        }
        CompositeAgentStateWakeSource(
            turnStore = turnStore,
            recoveryGate = recoveryGate,
            commitHints = commitHints,
            parentChildrenWakeSource = scopedParentSource,
            revocationWakeSource = revocations,
        ).subscribe(
            caller = caller,
            targetAgentId = targetAgentId,
            boundOwnerProvider = boundOwnerProvider,
        )
    }

    override fun close() {
        var primary: Throwable? = null
        try {
            parentChildren.close()
        } catch (failure: Throwable) {
            primary = failure
        }
        try {
            revocations.close()
        } catch (failure: Throwable) {
            if (primary == null) {
                primary = failure
            } else if (primary !== failure) {
                primary.addSuppressed(failure)
            }
        }
        primary?.let { throw it }
    }
}

private data class PrincipalKey(
    val tenantId: TenantId,
    val userId: UserId,
)

private class ParentSubscriberCell(
    private val boundOwnerProvider: () -> ProjectionOwner? = { null },
) {
    private val lock = Any()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var pending: AgentStateParentChildrenWake? = null
    private var closed: Boolean = false

    fun boundOwnerOrNull(): ProjectionOwner? = boundOwnerProvider()

    fun offer(wake: AgentStateParentChildrenWake) {
        val shouldSignal = synchronized(lock) {
            if (closed) return@synchronized false
            pending = mergeParentWake(pending, wake)
            true
        }
        if (shouldSignal) {
            signal.trySend(Unit)
        }
    }

    suspend fun receiveNextOrNull(): AgentStateParentChildrenWake? {
        while (true) {
            val immediate = drainOrNull()
            if (immediate != null) return immediate
            val received = signal.receiveCatching()
            if (received.isClosed) {
                return drainOrNull()
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            pending = null
        }
        signal.close()
    }

    private fun drainOrNull(): AgentStateParentChildrenWake? = synchronized(lock) {
        val value = pending
        pending = null
        value
    }
}

private fun mergeParentWake(
    current: AgentStateParentChildrenWake?,
    incoming: AgentStateParentChildrenWake,
): AgentStateParentChildrenWake = when (current) {
    null -> incoming
    is AgentStateParentChildrenWake.ChannelInterrupted -> when (incoming) {
        is AgentStateParentChildrenWake.ChannelInterrupted -> incoming
        AgentStateParentChildrenWake.DirectChildrenChanged -> current
    }
    AgentStateParentChildrenWake.DirectChildrenChanged -> incoming
}

private class RevocationSubscriberCell(
    val caller: UserContext,
) {
    private val lock = Any()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var pendingPulse: Boolean = false
    private var closed: Boolean = false

    fun pulse() {
        val shouldSignal = synchronized(lock) {
            if (closed) return@synchronized false
            pendingPulse = true
            true
        }
        if (shouldSignal) {
            signal.trySend(Unit)
        }
    }

    suspend fun awaitPulse(): Boolean {
        while (true) {
            if (consumePending()) return true
            val received = signal.receiveCatching()
            if (received.isClosed) {
                return consumePending()
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            pendingPulse = false
        }
        signal.close()
    }

    private fun consumePending(): Boolean = synchronized(lock) {
        if (!pendingPulse) return@synchronized false
        pendingPulse = false
        true
    }
}
