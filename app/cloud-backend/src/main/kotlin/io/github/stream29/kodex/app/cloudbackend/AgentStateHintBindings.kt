package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReadResult
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Read-only diagnostics snapshot of [AgentStateProcessHintBridge] without exposing owner lists or `H`. */
internal data class AgentStateProcessHintBridgeSnapshot(
    val isClosed: Boolean,
    val commitHintRelayStarted: Boolean,
    val commitHintRelayActive: Boolean,
    val parentChildren: AgentStateParentChildrenWakeSnapshot,
    val revocations: AgentStateRevocationWakeSnapshot,
)

/**
 * Single process-level in-memory relay bridging the already-shared
 * [CloudCommitHints.subscribePersonalProjectionHints] stream into [AgentStateParentChildrenWakeHub]
 * (§2.6, §4.5).
 *
 * Invariants:
 * - Opens ZERO Redis connections and launches ZERO polling timers: attaches one in-memory listener
 *   to [CloudCommitHints]'s existing API pub/sub fan-out.
 * - Never leaks owner lists, `H`, or unproven parent-child relationships: only forwards non-authoritative
 *   conservative `ChannelInterrupted` wakes strictly to held A72 parents whose target owner is not
 *   currently covered by an active durable [FoldedAffectedScopes] consumer (plus pre-Snapshot unbound
 *   A72 streams).
 * - If the shared hint flow terminates or fails unexpectedly before [close], conservatively interrupts
 *   currently held parent scopes so they re-verify against primary PG rather than stalling silently.
 */
internal class AgentStateCommitHintRelay(
    parentScope: CoroutineScope,
    private val commitHints: CloudCommitHints,
    private val parentChildren: AgentStateParentChildrenWakeHub,
    private val coveredDurableOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    private val isDraining: () -> Boolean = { false },
) : CoroutineCloseable {
    private val stateLock = Any()
    private val relayScope: CoroutineScope =
        parentScope.supervisorChildScope(CoroutineName("agent-state-commit-hint-relay"))
    private var collectorJob: Job? = null
    private var closed: Boolean = false

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    val isStarted: Boolean
        get() = synchronized(stateLock) { collectorJob != null }

    val isActive: Boolean
        get() = synchronized(stateLock) { !closed && collectorJob?.isActive == true }

    /**
     * Starts the single shared in-memory personal commit-hint collector once using
     * [CoroutineStart.UNDISPATCHED] so listener registration closes the subscribe/read gap before
     * returning. Idempotent while open.
     *
     * @throws BackendStopping if already closed or draining.
     */
    fun start(): Job = synchronized(stateLock) {
        if (closed || isDraining() || parentChildren.isClosed) {
            throw BackendStopping()
        }
        collectorJob?.let { return@synchronized it }
        val job = relayScope.launch(
            context = CoroutineName("agent-state-commit-hint-collector"),
            start = CoroutineStart.UNDISPATCHED,
        ) {
            runCollector()
        }
        collectorJob = job
        job
    }

    override suspend fun close() {
        val jobToJoin = synchronized(stateLock) {
            if (closed) {
                null
            } else {
                closed = true
                collectorJob.also { collectorJob = null }
            }
        }
        withContext(NonCancellable) {
            jobToJoin?.cancelAndJoin()
            relayScope.cancelAndJoin()
        }
    }

    private suspend fun runCollector() {
        try {
            commitHints.subscribePersonalProjectionHints().collect { hint ->
                currentCoroutineContext().ensureActive()
                if (isClosed || isDraining() || parentChildren.isClosed) return@collect
                parentChildren.onPersonalProjectionHint(
                    hint = hint,
                    treatOwnerBatchAsUnidentified = true,
                    coveredOwnersProvider = coveredDurableOwnersProvider,
                )
            }
            if (!isClosed && !isDraining() && !parentChildren.isClosed) {
                parentChildren.onChannelInterrupted("pg_personal_hints_relay_completed")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!isClosed && !isDraining() && !parentChildren.isClosed) {
                val detail = failure::class.simpleName ?: "exception"
                parentChildren.onChannelInterrupted("pg_personal_hints_relay_failed:$detail")
            }
        }
    }
}

/**
 * Narrow server-side adapter wiring existing host revocation, logout, credential-invalidation, and
 * membership-deletion callbacks into [AgentStateRevocationWakeHub] without inventing new auth
 * rules or opening new Redis listeners (§4.5).
 */
internal class AgentStateRevocationBindings(
    private val revocations: AgentStateRevocationWakeHub,
) {
    /** Plugs directly alongside `businessSubscriptions::reverifyUser` in `monitorCloudCredentialRevocations`. */
    val onReverifyUser: suspend (UserId) -> Unit = { userId ->
        currentCoroutineContext().ensureActive()
        revocations.notifyUserAccessChanged(userId = userId, includeTenantManagers = true)
    }

    /** Plugs directly alongside `businessSubscriptions.reverifyActive(scope)` in `monitorCloudCredentialRevocations`. */
    val onReverifySubscriptions: suspend (AuthRevocationScope) -> Unit = { scope ->
        currentCoroutineContext().ensureActive()
        revocations.onAuthRevocationScope(scope)
    }

    /** Forwards caller-scoped credential invalidation (browser logout / device revoke / CLI token revoke). */
    fun onCredentialInvalidated(tenantId: TenantId, userId: UserId): Int =
        revocations.notifyCredentialInvalidated(tenantId = tenantId, userId = userId)

    /** Convenience overload scoping a single-credential invalidation pulse to [caller]. */
    fun onCredentialInvalidated(caller: UserContext): Int =
        revocations.notifyCredentialInvalidated(caller)

    /** Forwards tenant-qualified user role/membership/deletion changes (including held tenant managers). */
    fun onUserAccessChanged(
        tenantId: TenantId,
        userId: UserId,
        includeTenantManagers: Boolean = true,
    ): Int = revocations.notifyUserAccessChanged(
        tenantId = tenantId,
        userId = userId,
        includeTenantManagers = includeTenantManagers,
    )

    /** Forwards tenant deletion or tenant-wide membership/role invalidation. */
    fun onTenantAccessChanged(tenantId: TenantId): Int =
        revocations.notifyTenantAccessChanged(tenantId)

    /** Forwards unspecified `MemberRemovalsPending` signals conservatively to all held A72 streams. */
    fun onMemberRemovalsPending(): Int =
        revocations.notifyMemberRemovalsPending()

    /** Forwards auth-revocation channel disconnect/reconnect/overflow conservatively to all held A72 streams. */
    fun onRevocationChannelInterrupted(reason: String): Int =
        revocations.notifyRevocationChannelInterrupted(reason)
}

/**
 * Server-side narrow adapters bridging existing U11/U12/U13 durable affected-scope outputs,
 * [LiveChangeReader] signals, [CloudTurnRecoveryCoordinator] lifecycle events, and
 * [CloudCommitHints] into [AgentStateScopeWakeHubs] without modifying `CloudBackendAssembly`,
 * `LiveChangeReader`, or `AgentStateObservationStream` (§2.6, §3.3, §4.1–§4.6).
 */
internal object AgentStateHintTaps {
    /**
     * Wraps the host's [PersonalDurableAggregateReader] so every committed personal durable RR fold
     * forwards proven [FoldedAffectedScopes.subagentParentIds] to [hubs.parentChildren] (and
     * conservatively interrupts strictly that owner's held parents on `ResyncRequired`), without
     * altering aggregate results, opening connections, or leaking owner `H`.
     */
    fun <A> tapPersonalDurableAggregateReader(
        hubs: AgentStateScopeWakeHubs,
        delegate: PersonalDurableAggregateReader<A>,
    ): PersonalDurableAggregateReader<A> = PersonalDurableAggregateReader { connection, owner, range, bounds, folded ->
        val result = delegate.readAffectedAggregates(connection, owner, range, bounds, folded)
        when (result) {
            is PersonalDurableAggregateReadResult.Ready ->
                hubs.parentChildren.onFoldedAffectedScopes(folded.affectedScopes)
            is PersonalDurableAggregateReadResult.ResyncRequired ->
                hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                    owners = setOf(owner),
                    reason = "personal_aggregate_resync:${result.reason.name}",
                )
        }
        result
    }

    /**
     * Wraps the host's [WorkspaceDeltaEncoder] so every canonical personal delta encoded into any
     * active [WorkspaceOwnerJournal] forwards proven direct-parent invalidations (both durable
     * `subagentParentIds` and aligned/pure-live direct children) to [hubs.parentChildren], while
     * ignoring orthogonal ACP [CanonicalWorkspaceDeltaPayload.ResourceInvalidation] frames.
     */
    fun <A, F> tapWorkspaceDeltaEncoder(
        hubs: AgentStateScopeWakeHubs,
        delegate: WorkspaceDeltaEncoder<A, F>,
    ): WorkspaceDeltaEncoder<A, F> = WorkspaceDeltaEncoder { delta ->
        val encoded = delegate.encode(delta)
        when (val payload = delta.payload) {
            is CanonicalWorkspaceDeltaPayload.Personal ->
                hubs.parentChildren.onJointWorkspaceDelta(payload.delta)
            is CanonicalWorkspaceDeltaPayload.ResourceInvalidation -> Unit
        }
        encoded
    }

    /**
     * Wraps a U11 [JointProjectionIncorporationSink] so baseline replacements, joint deltas, and
     * personal resyncs forward direct-parent invalidations or owner-scoped conservative interrupts
     * to [hubs.parentChildren] without borrowing personal `H` or `ActiveSet`.
     */
    fun <A> tapJointProjectionIncorporationSink(
        hubs: AgentStateScopeWakeHubs,
        delegate: JointProjectionIncorporationSink<A>,
    ): JointProjectionIncorporationSink<A> = object : JointProjectionIncorporationSink<A> {
        override suspend fun incorporateInitialBaseline(
            baseline: JointInitialBaseline<A>,
        ): JointIncorporationResult {
            val result = delegate.incorporateInitialBaseline(baseline)
            when (result) {
                is JointIncorporationResult.Incorporated -> {
                    if (baseline.unconfirmedTurnAgentIds.isNotEmpty()) {
                        hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                            owners = setOf(baseline.owner),
                            reason = "joint_baseline_unconfirmed_turns",
                        )
                    } else {
                        val parentIds = LinkedHashSet<AgentId>(baseline.folded.affectedScopes.subagentParentIds.size)
                        parentIds.addAll(baseline.folded.affectedScopes.subagentParentIds)
                        for (read in baseline.alignedAgents.values) {
                            read.identity.parentAgentId?.let(parentIds::add)
                        }
                        for (active in baseline.activeSet.values) {
                            active.identity.parentAgentId?.let(parentIds::add)
                        }
                        hubs.parentChildren.notifyDirectParentsChanged(parentIds)
                    }
                }
                is JointIncorporationResult.ResyncEmitted ->
                    hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                        owners = setOf(baseline.owner),
                        reason = "joint_baseline_resync:${result.reason.name}",
                    )
                is JointIncorporationResult.Failed -> Unit
            }
            return result
        }

        override suspend fun incorporateDelta(
            delta: JointWorkspaceDelta<A>,
        ): JointIncorporationResult {
            val result = delegate.incorporateDelta(delta)
            when (result) {
                is JointIncorporationResult.Incorporated ->
                    hubs.parentChildren.onJointWorkspaceDelta(delta)
                is JointIncorporationResult.ResyncEmitted ->
                    hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                        owners = setOf(delta.owner),
                        reason = "joint_delta_resync:${result.reason.name}",
                    )
                is JointIncorporationResult.Failed -> Unit
            }
            return result
        }

        override suspend fun incorporateResync(
            signal: JointResyncSignal,
        ): JointResyncIncorporationResult {
            val result = delegate.incorporateResync(signal)
            if (result is JointResyncIncorporationResult.ResyncConfirmed) {
                hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                    owners = setOf(signal.scope.owner),
                    reason = "joint_personal_resync:${signal.reason.name}",
                )
            }
            return result
        }
    }

    /**
     * Wraps a [LiveOwnerSignalSink] on [LiveChangeReader] so live direct-child updates route exact
     * proven `parentAgentId`s and owner-scoped conservative interrupts to [hubs.parentChildren].
     */
    fun tapLiveOwnerSignalSink(
        hubs: AgentStateScopeWakeHubs,
        delegate: LiveOwnerSignalSink,
    ): LiveOwnerSignalSink = LiveOwnerSignalSink { owner, signal ->
        delegate.onSignal(owner, signal)
        hubs.parentChildren.onLiveOwnerSignal(owner = owner, signal = signal)
    }

    /**
     * Wraps a non-blocking [WorkspaceOwnerJournalListener] so committed journal deltas, generation
     * replacements, personal resyncs, and orthogonal resource principal-unavailability notices
     * forward cleanly to [hubs.parentChildren] and [hubs.revocations].
     */
    fun <A, F> tapWorkspaceOwnerJournalListener(
        hubs: AgentStateScopeWakeHubs,
        delegate: WorkspaceOwnerJournalListener<A, F>? = null,
    ): WorkspaceOwnerJournalListener<A, F> = WorkspaceOwnerJournalListener { event ->
        when (event) {
            is WorkspaceOwnerJournalEvent.BaselineInstalled -> Unit
            is WorkspaceOwnerJournalEvent.GenerationReplaced ->
                hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                    owners = setOf(event.owner),
                    reason = "journal_generation_replaced:${event.snapshot.generation?.sequence ?: 0L}",
                )
            is WorkspaceOwnerJournalEvent.DeltaAppended -> {
                val payload = event.entry.delta.payload
                if (payload is CanonicalWorkspaceDeltaPayload.Personal) {
                    hubs.parentChildren.onJointWorkspaceDelta(payload.delta)
                }
            }
            is WorkspaceOwnerJournalEvent.PersonalResynced ->
                hubs.parentChildren.onUnidentifiedOwnerBatchChanged(
                    owners = setOf(event.owner),
                    reason = "journal_personal_resync:${event.reason.name}",
                )
            is WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable -> when (event.reason) {
                ResourcePrincipalUnavailableReason.OwnerUnavailableOrRoleDrifted ->
                    hubs.revocations.notifyUserAccessChanged(
                        tenantId = event.owner.tenantId,
                        userId = event.owner.ownerUserId,
                        includeTenantManagers = true,
                    )
                ResourcePrincipalUnavailableReason.TenantUnavailable ->
                    hubs.revocations.notifyTenantAccessChanged(event.owner.tenantId)
            }
        }
        delegate?.onEvent(event)
    }

    /**
     * Composes the single process-level `CloudTurnRecoveryCoordinator(..., onEvent = ...)` callback
     * so [upstream] (e.g., `LiveChangeReader` + `AgentDetailInvalidationDispatcher` fan-out) and
     * [hubs.parentChildren] share one Redis listener without opening a second connection (§3.3, §4.5).
     *
     * Preserves primary exceptions and never swallows [CancellationException].
     */
    fun composeCoordinatorEventListener(
        hubs: AgentStateScopeWakeHubs,
        upstream: ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? = null,
        notifyOnUnmappedAgentHints: Boolean = true,
        coveredLiveOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    ): (CloudTurnRecoveryCoordinatorEvent) -> Unit = { event ->
        var firstFailure: Throwable? = null
        if (upstream != null) {
            try {
                upstream(event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                firstFailure = failure
            }
        }
        try {
            hubs.parentChildren.onCoordinatorEvent(
                event = event,
                notifyOnUnmappedAgentHints = notifyOnUnmappedAgentHints,
                coveredLiveOwnersProvider = coveredLiveOwnersProvider,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val existing = firstFailure
            if (existing == null) {
                firstFailure = failure
            } else if (existing !== failure) {
                existing.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }

    /**
     * Adapts [AgentStateParentChildrenWakeHub] to [LiveChangeHintTap] so shared invalidation hints
     * without `parentAgentId` granularity conservatively interrupt strictly held parent scopes whose
     * owner is not currently covered by a fine-grained live signal producer (plus unbound streams).
     */
    fun asLiveChangeHintTap(
        hubs: AgentStateScopeWakeHubs,
        coveredLiveOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    ): LiveChangeHintTap = LiveChangeHintTap { agentIds: Set<AgentId>? ->
        when {
            agentIds == null ->
                hubs.parentChildren.onChannelInterrupted("live_shared_hint_overflow_or_bulk")
            agentIds.isNotEmpty() ->
                if (coveredLiveOwnersProvider != null) {
                    hubs.parentChildren.onUnidentifiedUncoveredOwnersChanged(
                        coveredOwners = coveredLiveOwnersProvider(),
                        reason = "live_shared_hint_unmapped_parent",
                    )
                } else {
                    hubs.parentChildren.onUnidentifiedBatchChanged("live_shared_hint_unmapped_parent")
                }
        }
    }
}

/**
 * Complete server-side process hint bridge supplying [AgentStateObservationStream] with real
 * event-driven durable affected-scope, live change, commit-hint, and revocation wakeups over
 * existing API process channels (§2.6, §3.3, §4.1–§4.6).
 *
 * Invariants:
 * - Zero new Redis connections, zero per-agent polling loops, zero modifications to
 *   `CloudBackendAssembly`, `LiveChangeReader`, or `AgentStateObservationStream`.
 * - Never forwards unproven parent-child data to managers; missing parent granularity degrades
 *   strictly to conservative recheck wakes on already-held authorized streams, where every outbound
 *   frame remains independently gated behind primary RR RO `AgentAction.Observe` / `ListAgents`.
 */
internal class AgentStateProcessHintBridge(
    val hubs: AgentStateScopeWakeHubs = AgentStateScopeWakeHubs(),
    turnStore: RedisTurnStoreHandle,
    recoveryGate: CloudTurnRecoveryGate,
    private val commitHints: CloudCommitHints? = null,
    private val coveredDurableOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    private val coveredLiveOwnersProvider: (() -> Set<ProjectionOwner>)? = null,
    private val isDraining: () -> Boolean = { false },
    private val ownsHubs: Boolean = true,
) : CoroutineCloseable {
    private val stateLock = Any()
    private var commitHintRelay: AgentStateCommitHintRelay? = null
    private var closed: Boolean = false

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    /** Owner-scoped [AgentStateObservationWakeSource] ready for direct injection into [AgentStateObservationStream]. */
    val wakeSource: AgentStateObservationWakeSource = hubs.createOwnerScopedWakeSource(
        turnStore = turnStore,
        recoveryGate = recoveryGate,
        commitHints = commitHints,
    )

    /** Narrow host revocation/membership callback adapters feeding [hubs.revocations]. */
    val revocations: AgentStateRevocationBindings = AgentStateRevocationBindings(hubs.revocations)

    /**
     * Starts the single shared in-memory personal commit-hint relay on [parentScope] if [commitHints]
     * was supplied; returns `null` when [commitHints] is absent. Idempotent while open.
     *
     * @throws BackendStopping if this bridge is closed or draining.
     */
    fun startPersonalCommitHintRelay(parentScope: CoroutineScope): AgentStateCommitHintRelay? {
        val hints = commitHints ?: return null
        val relay = synchronized(stateLock) {
            if (closed || isDraining() || hubs.parentChildren.isClosed) {
                throw BackendStopping()
            }
            commitHintRelay ?: AgentStateCommitHintRelay(
                parentScope = parentScope,
                commitHints = hints,
                parentChildren = hubs.parentChildren,
                coveredDurableOwnersProvider = coveredDurableOwnersProvider,
                isDraining = { isClosed || isDraining() },
            ).also { commitHintRelay = it }
        }
        relay.start()
        return relay
    }

    fun <A> tapAggregateReader(
        delegate: PersonalDurableAggregateReader<A>,
    ): PersonalDurableAggregateReader<A> =
        AgentStateHintTaps.tapPersonalDurableAggregateReader(hubs = hubs, delegate = delegate)

    fun <A, F> tapDeltaEncoder(
        delegate: WorkspaceDeltaEncoder<A, F>,
    ): WorkspaceDeltaEncoder<A, F> =
        AgentStateHintTaps.tapWorkspaceDeltaEncoder(hubs = hubs, delegate = delegate)

    fun <A> tapIncorporationSink(
        delegate: JointProjectionIncorporationSink<A>,
    ): JointProjectionIncorporationSink<A> =
        AgentStateHintTaps.tapJointProjectionIncorporationSink(hubs = hubs, delegate = delegate)

    fun tapLiveSignalSink(
        delegate: LiveOwnerSignalSink,
    ): LiveOwnerSignalSink =
        AgentStateHintTaps.tapLiveOwnerSignalSink(hubs = hubs, delegate = delegate)

    fun <A, F> tapJournalListener(
        delegate: WorkspaceOwnerJournalListener<A, F>? = null,
    ): WorkspaceOwnerJournalListener<A, F> =
        AgentStateHintTaps.tapWorkspaceOwnerJournalListener(hubs = hubs, delegate = delegate)

    fun composeCoordinatorEventListener(
        upstream: ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? = null,
        notifyOnUnmappedAgentHints: Boolean = true,
    ): (CloudTurnRecoveryCoordinatorEvent) -> Unit =
        AgentStateHintTaps.composeCoordinatorEventListener(
            hubs = hubs,
            upstream = upstream,
            notifyOnUnmappedAgentHints = notifyOnUnmappedAgentHints,
            coveredLiveOwnersProvider = coveredLiveOwnersProvider,
        )

    fun asLiveHintTap(): LiveChangeHintTap =
        AgentStateHintTaps.asLiveChangeHintTap(
            hubs = hubs,
            coveredLiveOwnersProvider = coveredLiveOwnersProvider,
        )

    fun snapshot(): AgentStateProcessHintBridgeSnapshot {
        val (isBridgeClosed, relay) = synchronized(stateLock) { closed to commitHintRelay }
        return AgentStateProcessHintBridgeSnapshot(
            isClosed = isBridgeClosed,
            commitHintRelayStarted = relay?.isStarted == true,
            commitHintRelayActive = relay?.isActive == true,
            parentChildren = hubs.parentChildren.snapshot(),
            revocations = hubs.revocations.snapshot(),
        )
    }

    /**
     * Permanently stops the shared commit-hint relay (if started) and closes [hubs] (when [ownsHubs]
     * is `true`) in reverse attachment order inside [NonCancellable]. Idempotent.
     */
    override suspend fun close() {
        val relayToClose = synchronized(stateLock) {
            if (closed) {
                null
            } else {
                closed = true
                commitHintRelay.also { commitHintRelay = null }
            }
        }
        withContext(NonCancellable) {
            var primary: Throwable? = null
            if (relayToClose != null) {
                try {
                    relayToClose.close()
                } catch (failure: Throwable) {
                    primary = failure
                }
            }
            if (ownsHubs) {
                try {
                    hubs.close()
                } catch (failure: Throwable) {
                    if (primary == null) {
                        primary = failure
                    } else if (primary !== failure) {
                        primary.addSuppressed(failure)
                    }
                }
            }
            primary?.let { throw it }
        }
    }
}
