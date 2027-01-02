package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Read-only diagnostics snapshot for one [WorkspaceOwnerObserver] without duplicating cursors or auth. */
internal data class WorkspaceOwnerObserverSnapshot(
    val owner: ProjectionOwner,
    val caller: UserContext,
    val isActive: Boolean,
    val isClosed: Boolean,
    val bindingsSnapshot: WorkspaceOwnerUpstreamBindingsSnapshot,
    val journalSnapshot: WorkspaceOwnerJournalSnapshot,
    val fanoutSnapshot: WorkspaceOwnerFanoutSnapshot,
)

/** Outcome of opening a single-owner canonical [WorkspaceOwnerObserver] (§3.5, §4.2–4.3, U12). */
internal sealed interface WorkspaceOwnerObserverOpenResult<A, F> {
    /**
     * [WorkspaceOwnerFanout] and [WorkspaceOwnerJournal] were mutually bound, personal initial
     * baseline incorporation succeeded, and both real U11 upstreams are active on [observer].
     */
    data class Opened<A, F>(
        val observer: WorkspaceOwnerObserver<A, F>,
        val initialBaselineOutcome: JointInitialBaselineOutcome.Established<A>,
    ) : WorkspaceOwnerObserverOpenResult<A, F>

    /**
     * Personal initial baseline was not established (`ObservationUnavailable`, `PrincipalUnavailable`,
     * `RebuildRequired`, `Resynced`, or `IncorporationFailed`); fanout, journal, replay ring, and
     * temporary upstream registrations were rolled back cleanly without leaking resources.
     */
    data class PersonalNotEstablished<A, F>(
        val outcome: JointInitialBaselineOutcome<A>,
    ) : WorkspaceOwnerObserverOpenResult<A, F> {
        init {
            require(outcome !is JointInitialBaselineOutcome.Established) {
                "PersonalNotEstablished requires a non-Established JointInitialBaselineOutcome."
            }
        }
    }
}

/** Fail-closed exception thrown by [WorkspaceOwnerObserver.openOrThrow] when initial personal baseline fails. */
internal class WorkspaceOwnerObserverNotEstablishedException(
    val owner: ProjectionOwner,
    val outcome: JointInitialBaselineOutcome<*>,
) : IllegalStateException("WorkspaceOwnerObserver($owner) failed to establish initial baseline: $outcome")

/**
 * Single-owner canonical U12 observer instance composing [WorkspaceOwnerFanout],
 * [WorkspaceOwnerJournal], and [WorkspaceOwnerUpstreamBindings] (`PersonalProjectionPump` +
 * independent `TenantResourceScheduler`) against the shared API [WorkspaceReplayBudget]
 * (§3.5, §4.2–4.3, U12).
 *
 * Invariants:
 * - Mutually wires one [WorkspaceOwnerFanout] and one [WorkspaceOwnerJournal] before binding either
 *   U11 upstream; never returns an observer unless personal initial baseline incorporation and
 *   independent tenant resource registration both succeed for the verified [UserContext].
 * - Exposes [newSubscriberUpstream] so each downstream [WorkspaceSubscriberDelivery] receives a
 *   slot-bound [WorkspaceSubscriberUpstream] (`registerDownstream -> captureCut`) against this
 *   observer's single canonical journal and replay ring.
 * - Preserves strict orthogonality between personal `H_agent` rebuilds / §3.5 generation
 *   replacements and independent tenant ACP resource rechecks / principal-unavailability notices.
 * - Teardown runs strictly once in reverse ownership order (`bindings.close()` -> `fanout.close()`
 *   -> `journal.close()`) outside [stateLock] inside [NonCancellable], reclaiming strictly this
 *   instance's upstream registrations, downstreams, and replay ring bytes by object identity (`===`)
 *   without self-wait deadlocks.
 */
internal class WorkspaceOwnerObserver<A, F> private constructor(
    val caller: UserContext,
    private val journal: WorkspaceOwnerJournal<A, F>,
    private val fanout: WorkspaceOwnerFanout<A, F>,
    private val bindings: WorkspaceOwnerUpstreamBindings<A, F>,
    private val mountAnchor: WorkspaceOwnerMountAnchor,
) : CoroutineCloseable {
    private val stateLock = Any()
    private val teardownDone = CompletableDeferred<Unit>()
    private var revoked: Boolean = false
    private var closed: Boolean = false
    private var teardownStarted: Boolean = false

    val owner: ProjectionOwner
        get() = journal.owner

    val tenantId: TenantId
        get() = caller.tenantId

    /** Unique instance-level mount identity shared strictly with this observer's [WorkspaceOwnerJournal]. */
    val resourceMountIdentity: WorkspaceOwnerResourceMountIdentity
        get() = mountAnchor.mountIdentity

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    val isActive: Boolean
        get() = synchronized(stateLock) { !closed && !revoked } &&
            !fanout.isClosed &&
            !journal.isClosed &&
            mountAnchor.isActive() &&
            bindings.isActive

    val activeDownstreamCount: Int
        get() = fanout.activeDownstreamCount

    val hasPendingResourceRecheckObligation: Boolean
        get() = bindings.hasPendingResourceRecheckObligation

    /**
     * Controlled orthogonal resource publication slot anchored to this live observer instance, or
     * `null` once revoked, closing, or closed (preventing stale rebind/teardown publication).
     */
    fun resourcePublishSlotOrNull(): WorkspaceOwnerResourcePublishSlot? {
        val active = synchronized(stateLock) { !closed && !revoked }
        if (!active || !mountAnchor.isActive() || journal.isClosed) {
            return null
        }
        return journal.resourcePublishSlot
    }

    /**
     * Creates a dedicated per-subscriber [WorkspaceSubscriberUpstream] backed by this observer's
     * [WorkspaceOwnerFanout] (`fanout.newSubscriberUpstream()`), tracking `registerDownstream` ->
     * `captureCut` on the exact same canonical [WorkspaceOwnerJournal] (§4.2–4.3).
     *
     * @throws BackendStopping if this observer has been revoked or closed.
     */
    fun newSubscriberUpstream(): WorkspaceSubscriberUpstream<A, F> {
        if (synchronized(stateLock) { closed || revoked } || fanout.isClosed || journal.isClosed) {
            throw BackendStopping()
        }
        return fanout.newSubscriberUpstream()
    }

    /** Captures the current confirmed `ActiveSet` baseline cut aligned to the ring tail cursor. */
    fun captureBaselineCut(): WorkspaceOwnerBaselineCut = journal.captureBaselineCut()

    /** Current derived personal binding state (live from [WorkspaceOwnerUpstreamBindings.personalState]). */
    fun personalState(): ProjectionOwnerBindingState = bindings.personalState()

    /** Read-only snapshot of the personal [JointOwnerCursor] (no second watermark copy). */
    fun personalSnapshot(): JointOwnerSnapshot = bindings.personalSnapshot()

    fun snapshot(): WorkspaceOwnerObserverSnapshot {
        val (isObserverClosed, isObserverRevoked) = synchronized(stateLock) { closed to revoked }
        val bindingsSnap = bindings.snapshot()
        val journalSnap = journal.snapshot()
        val fanoutSnap = fanout.snapshot()
        return WorkspaceOwnerObserverSnapshot(
            owner = owner,
            caller = caller,
            isActive = !isObserverClosed && !isObserverRevoked &&
                bindingsSnap.isActive && !journalSnap.closed && !fanoutSnap.closed,
            isClosed = isObserverClosed,
            bindingsSnapshot = bindingsSnap,
            journalSnapshot = journalSnap,
            fanoutSnapshot = fanoutSnap,
        )
    }

    /**
     * Re-runs the personal subscribe-buffered initial cut and U12 baseline incorporation (e.g.,
     * after Resync, §3.5 generation replacement, or circuit-breaker recovery) without disturbing
     * the independent tenant resource registration (§2.6, §3.5, §4.2).
     *
     * @throws BackendStopping if this observer is revoked or closed.
     */
    suspend fun rebuildPersonalBaseline(): JointInitialBaselineOutcome<A> {
        currentCoroutineContext().ensureActive()
        if (synchronized(stateLock) { closed || revoked } || journal.isClosed || fanout.isClosed) {
            throw BackendStopping()
        }
        return bindings.rebuildPersonalBaseline()
    }

    /** Immediately wakes a personal check for [owner] without a trailing window (§2.6). */
    fun requestPersonalCheck(): Boolean {
        if (synchronized(stateLock) { closed || revoked }) return false
        return bindings.requestPersonalCheck()
    }

    /**
     * Requests an independent tenant resource recheck without touching or blocking personal
     * 8-lane `H_agent` (§2.6).
     */
    fun requestResourceRecheck(
        reason: ProjectionResyncReason = ProjectionResyncReason.LaneDiscontinuity,
    ): Boolean {
        if (synchronized(stateLock) { closed || revoked }) return false
        return bindings.requestResourceRecheck(reason)
    }

    /** Records a live-observation pause flag on the confirmed baseline snapshot without mutating cursors. */
    fun recordLiveObservationPaused(reason: LiveObservationPauseReason) {
        if (synchronized(stateLock) { closed || revoked }) return
        journal.recordLiveObservationPaused(reason)
    }

    /** Clears a live-observation pause flag when [generation] matches the confirmed snapshot generation. */
    fun clearLiveObservationPaused(generation: LiveObservationGeneration) {
        if (synchronized(stateLock) { closed || revoked }) return
        journal.clearLiveObservationPaused(generation)
    }

    /**
     * Non-blockingly revokes both upstream registrations and detaches/cancels all attached
     * downstream senders outside [stateLock]. Idempotent; ring reclamation completes in [close].
     */
    fun revoke(): Boolean {
        val firstRevoke = synchronized(stateLock) {
            mountAnchor.markRevokedOrClosed()
            if (revoked) {
                false
            } else {
                revoked = true
                true
            }
        }
        val revokedBindings = bindings.revoke()
        val revokedFanout = fanout.revoke()
        return firstRevoke || revokedBindings || revokedFanout
    }

    /**
     * Permanently closes strictly this observer instance in exact reverse ownership order
     * (`bindings.close()` -> `fanout.close()` -> `journal.close()`) outside [stateLock] inside
     * [NonCancellable], reclaiming both upstream registrations, attached downstreams, and this
     * instance's replay ring bytes by object identity (`===`) without self-wait deadlock.
     */
    override suspend fun close() {
        val isTeardownOwner = synchronized(stateLock) {
            revoked = true
            closed = true
            mountAnchor.markRevokedOrClosed()
            if (teardownStarted) {
                false
            } else {
                teardownStarted = true
                true
            }
        }
        if (!isTeardownOwner) {
            if (currentCoroutineContext()[ObserverTeardownContext]?.observer === this) {
                return
            }
            teardownDone.await()
            return
        }
        try {
            withContext(NonCancellable + ObserverTeardownContext(this)) {
                cleanupBoundResources(
                    primary = null,
                    bindings = bindings,
                    fanout = fanout,
                    journal = journal,
                )
            }
        } finally {
            teardownDone.complete(Unit)
        }
    }

    private class ObserverTeardownContext(
        val observer: WorkspaceOwnerObserver<*, *>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ObserverTeardownContext>
    }

    companion object {
        /**
         * Mutually wires one [WorkspaceOwnerFanout] and [WorkspaceOwnerJournal] against the
         * registry-supplied [replayBudget], then binds both real U11 upstreams via
         * [WorkspaceOwnerBindings.bind] using the verified [caller], mandatory U13
         * [aggregateReader], mandatory U14 [deltaEncoder], and mandatory
         * [resourceCoverageRebuildHandler] (§3.5, §4.2–4.3, U12).
         *
         * Rolls back and reclaims strictly this attempt's upstream registrations, fanout, and
         * replay ring on non-established baseline, failure, or cancellation.
         *
         * @throws IllegalArgumentException if [expectedOwner] is provided and does not match [caller].
         */
        suspend fun <A, F> open(
            caller: UserContext,
            runtime: CloudApiProjectionRuntime,
            replayBudget: WorkspaceReplayBudget,
            aggregateReader: PersonalDurableAggregateReader<A>,
            deltaEncoder: WorkspaceDeltaEncoder<A, F>,
            resourceCoverageRebuildHandler: WorkspaceResourceCoverageRebuildHandler,
            expectedOwner: ProjectionOwner? = null,
            ringConfig: OwnerReplayRingConfig = OwnerReplayRingConfig(),
            bindOptions: WorkspaceOwnerUpstreamBindOptions = WorkspaceOwnerUpstreamBindOptions(),
            streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
            snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
            onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
        ): WorkspaceOwnerObserverOpenResult<A, F> {
            currentCoroutineContext().ensureActive()
            val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
            if (expectedOwner != null) {
                require(owner == expectedOwner) {
                    "Authenticated caller owner ($owner) does not match expected owner ($expectedOwner)."
                }
            }

            // Step 1: Wire fanout and journal to the exact same instance BEFORE starting either upstream.
            val mountAnchor = WorkspaceOwnerMountAnchor(
                owner = owner,
                mountedCaller = caller,
            )
            lateinit var journal: WorkspaceOwnerJournal<A, F>
            val fanout = WorkspaceOwnerFanout.withJournalProvider(
                owner = owner,
                journalProvider = { journal },
                snapshotIdGenerator = snapshotIdGenerator,
                onResourcePrincipalUnavailable = onResourcePrincipalUnavailable,
            )
            journal = try {
                WorkspaceOwnerJournal(
                    owner = owner,
                    budget = replayBudget,
                    encoder = deltaEncoder,
                    resourceCoverageRebuildHandler = resourceCoverageRebuildHandler,
                    listener = fanout,
                    ringConfig = ringConfig,
                    streamIdGenerator = streamIdGenerator,
                    mountedCaller = caller,
                    mountIdentity = mountAnchor.mountIdentity,
                    mountActiveGate = mountAnchor::isActive,
                )
            } catch (failure: Throwable) {
                mountAnchor.markRevokedOrClosed()
                cleanupFanoutOnly(primary = failure, fanout = fanout)
                throw failure
            }

            // Step 2: Bind both real U11 upstreams (personal H_agent first, then orthogonal resource lane).
            val bindResult = try {
                currentCoroutineContext().ensureActive()
                WorkspaceOwnerBindings.bind(
                    caller = caller,
                    runtime = runtime,
                    journal = journal,
                    aggregateReader = aggregateReader,
                    options = bindOptions,
                )
            } catch (failure: Throwable) {
                mountAnchor.markRevokedOrClosed()
                cleanupUnboundResources(primary = failure, fanout = fanout, journal = journal)
                throw failure
            }

            val bound = when (bindResult) {
                is WorkspaceOwnerUpstreamBindResult.Bound -> bindResult
                is WorkspaceOwnerUpstreamBindResult.PersonalNotEstablished -> {
                    mountAnchor.markRevokedOrClosed()
                    cleanupUnboundResources(primary = null, fanout = fanout, journal = journal)
                    return WorkspaceOwnerObserverOpenResult.PersonalNotEstablished(bindResult.outcome)
                }
            }

            val bindings = bound.bindings
            if (bindings.owner != owner || bindings.journal !== journal) {
                mountAnchor.markRevokedOrClosed()
                val mismatch = IllegalStateException(
                    "WorkspaceOwnerBindings returned mismatched owner or journal instance for $owner.",
                )
                cleanupBoundResources(
                    primary = mismatch,
                    bindings = bindings,
                    fanout = fanout,
                    journal = journal,
                )
                throw mismatch
            }

            val closedOrCancelled = journal.isClosed || fanout.isClosed || !currentCoroutineContext().isActive
            if (closedOrCancelled) {
                mountAnchor.markRevokedOrClosed()
                val failure: Throwable = if (journal.isClosed || fanout.isClosed) {
                    BackendStopping()
                } else {
                    CancellationException("WorkspaceOwnerObserver($owner) creation cancelled after binding.")
                }
                cleanupBoundResources(
                    primary = failure,
                    bindings = bindings,
                    fanout = fanout,
                    journal = journal,
                )
                throw failure
            }

            return WorkspaceOwnerObserverOpenResult.Opened(
                observer = WorkspaceOwnerObserver(
                    caller = caller,
                    journal = journal,
                    fanout = fanout,
                    bindings = bindings,
                    mountAnchor = mountAnchor,
                ),
                initialBaselineOutcome = bound.initialBaselineOutcome,
            )
        }

        /**
         * Convenience creation entry matching [WorkspaceOwnerFactory]: delegates to [open] and
         * throws [WorkspaceOwnerObserverNotEstablishedException] if initial personal baseline was
         * not established.
         */
        suspend fun <A, F> openOrThrow(
            caller: UserContext,
            runtime: CloudApiProjectionRuntime,
            replayBudget: WorkspaceReplayBudget,
            aggregateReader: PersonalDurableAggregateReader<A>,
            deltaEncoder: WorkspaceDeltaEncoder<A, F>,
            resourceCoverageRebuildHandler: WorkspaceResourceCoverageRebuildHandler,
            expectedOwner: ProjectionOwner? = null,
            ringConfig: OwnerReplayRingConfig = OwnerReplayRingConfig(),
            bindOptions: WorkspaceOwnerUpstreamBindOptions = WorkspaceOwnerUpstreamBindOptions(),
            streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
            snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
            onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
        ): WorkspaceOwnerObserver<A, F> = when (
            val result = open(
                caller = caller,
                runtime = runtime,
                replayBudget = replayBudget,
                aggregateReader = aggregateReader,
                deltaEncoder = deltaEncoder,
                resourceCoverageRebuildHandler = resourceCoverageRebuildHandler,
                expectedOwner = expectedOwner,
                ringConfig = ringConfig,
                bindOptions = bindOptions,
                streamIdGenerator = streamIdGenerator,
                snapshotIdGenerator = snapshotIdGenerator,
                onResourcePrincipalUnavailable = onResourcePrincipalUnavailable,
            )
        ) {
            is WorkspaceOwnerObserverOpenResult.Opened -> result.observer
            is WorkspaceOwnerObserverOpenResult.PersonalNotEstablished -> {
                val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
                throw WorkspaceOwnerObserverNotEstablishedException(owner = owner, outcome = result.outcome)
            }
        }
    }
}

private suspend fun cleanupFanoutOnly(
    primary: Throwable?,
    fanout: WorkspaceOwnerFanout<*, *>,
) {
    val combined = withContext(NonCancellable) {
        var failure = primary
        try {
            fanout.close()
        } catch (cleanup: Throwable) {
            val existing = failure
            if (existing == null) {
                failure = cleanup
            } else if (existing !== cleanup) {
                existing.addSuppressed(cleanup)
            }
        }
        failure
    }
    if (primary == null) {
        combined?.let { throw it }
    }
}

private suspend fun cleanupUnboundResources(
    primary: Throwable?,
    fanout: WorkspaceOwnerFanout<*, *>,
    journal: WorkspaceOwnerJournal<*, *>,
) {
    val combined = withContext(NonCancellable) {
        var failure = primary
        try {
            fanout.close()
        } catch (cleanup: Throwable) {
            val existing = failure
            if (existing == null) {
                failure = cleanup
            } else if (existing !== cleanup) {
                existing.addSuppressed(cleanup)
            }
        }
        try {
            journal.close()
        } catch (cleanup: Throwable) {
            val existing = failure
            if (existing == null) {
                failure = cleanup
            } else if (existing !== cleanup) {
                existing.addSuppressed(cleanup)
            }
        }
        failure
    }
    if (primary == null) {
        combined?.let { throw it }
    }
}

private suspend fun cleanupBoundResources(
    primary: Throwable?,
    bindings: WorkspaceOwnerUpstreamBindings<*, *>,
    fanout: WorkspaceOwnerFanout<*, *>,
    journal: WorkspaceOwnerJournal<*, *>,
) {
    val combined = withContext(NonCancellable) {
        var failure = primary
        try {
            bindings.close()
        } catch (cleanup: Throwable) {
            val existing = failure
            if (existing == null) {
                failure = cleanup
            } else if (existing !== cleanup) {
                existing.addSuppressed(cleanup)
            }
        }
        try {
            fanout.close()
        } catch (cleanup: Throwable) {
            val existing = failure
            if (existing == null) {
                failure = cleanup
            } else if (existing !== cleanup) {
                existing.addSuppressed(cleanup)
            }
        }
        try {
            journal.close()
        } catch (cleanup: Throwable) {
            val existing = failure
            if (existing == null) {
                failure = cleanup
            } else if (existing !== cleanup) {
                existing.addSuppressed(cleanup)
            }
        }
        failure
    }
    if (primary == null) {
        combined?.let { throw it }
    }
}
