package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Optional independent tenant resource registration flags forwarded to [TenantResourceScheduler.register]. */
internal data class WorkspaceOwnerUpstreamBindOptions(
    val requiresInitialResourceRecheck: Boolean = false,
    val scheduleResourceImmediately: Boolean = false,
)

/** Read-only status snapshot of an active [WorkspaceOwnerUpstreamBindings] handle without duplicating cursors. */
internal data class WorkspaceOwnerUpstreamBindingsSnapshot(
    val owner: ProjectionOwner,
    val caller: UserContext,
    val isActive: Boolean,
    val isClosed: Boolean,
    val personalActive: Boolean,
    val personalState: ProjectionOwnerBindingState,
    val personalSnapshot: JointOwnerSnapshot,
    val resourceActive: Boolean,
    val resourceHasPendingRecheckObligation: Boolean,
)

/**
 * Outcome of binding one authenticated [ProjectionOwner]'s [WorkspaceOwnerJournal] to both real
 * U11 upstreams ([PersonalProjectionPump] + independent [TenantResourceScheduler], §3.5, §4.2–4.3).
 */
internal sealed interface WorkspaceOwnerUpstreamBindResult<A, F> {
    /**
     * Personal baseline was incorporated into the journal and both real U11 upstreams are active on
     * [bindings], paired with [initialBaselineOutcome] from [PersonalProjectionPump.bindOwner].
     */
    data class Bound<A, F>(
        val bindings: WorkspaceOwnerUpstreamBindings<A, F>,
        val initialBaselineOutcome: JointInitialBaselineOutcome.Established<A>,
    ) : WorkspaceOwnerUpstreamBindResult<A, F>

    /**
     * Personal initial baseline was not established (`ObservationUnavailable`, `PrincipalUnavailable`,
     * `RebuildRequired`, `Resynced`, or `IncorporationFailed`); no resource registration was created
     * and temporary personal registrations were rolled back cleanly.
     */
    data class PersonalNotEstablished<A, F>(
        val outcome: JointInitialBaselineOutcome<A>,
    ) : WorkspaceOwnerUpstreamBindResult<A, F> {
        init {
            require(outcome !is JointInitialBaselineOutcome.Established) {
                "PersonalNotEstablished requires a non-Established JointInitialBaselineOutcome."
            }
        }
    }
}

/**
 * Closeable dual-upstream handle holding both real U11 registrations for one authenticated
 * [ProjectionOwner]'s [WorkspaceOwnerJournal] (§2.6, §3.5, §4.2–4.3, U12):
 * - Personal `H_agent` + live `ActiveSet` binding ([ProjectionOwnerBinding]), and
 * - Orthogonal tenant ACP resource registration ([TenantResourceSchedulerRegistration]).
 *
 * Invariants:
 * - Keeps personal and tenant resource lifecycles orthogonal: personal baseline rebuilds never
 *   detach resource registration, and resource rechecks never touch personal `H_agent`.
 * - Revokes and closes upstreams strictly in reverse attachment order (resource registration first,
 *   then personal binding) by object identity (`===`) inside [NonCancellable], preserving primary
 *   failures and attaching cleanup errors as suppressed.
 * - Never closes the caller-owned borrowed [journal]; callers close [journal] only after [close]
 *   completes so no in-flight upstream callback races with replay-ring reclamation.
 */
internal class WorkspaceOwnerUpstreamBindings<A, F> internal constructor(
    val caller: UserContext,
    val journal: WorkspaceOwnerJournal<A, F>,
    private val personalPump: PersonalProjectionPump,
    private val resourceScheduler: TenantResourceScheduler,
    private val personalBinding: ProjectionOwnerBinding<A>,
    private val resourceRegistration: TenantResourceSchedulerRegistration,
) : CoroutineCloseable {
    private val stateLock = Any()
    private var revoked: Boolean = false
    private var closed: Boolean = false

    val owner: ProjectionOwner
        get() = journal.owner

    val tenantId: TenantId
        get() = caller.tenantId

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    val isActive: Boolean
        get() = synchronized(stateLock) { !closed && !revoked } &&
            !journal.isClosed &&
            personalBinding.isActive &&
            resourceRegistration.isActive

    val isPersonalActive: Boolean
        get() = synchronized(stateLock) { !closed && !revoked } &&
            !journal.isClosed &&
            personalBinding.isActive

    val isResourceActive: Boolean
        get() = synchronized(stateLock) { !closed && !revoked } &&
            !journal.isClosed &&
            resourceRegistration.isActive

    val hasPendingResourceRecheckObligation: Boolean
        get() = resourceRegistration.hasPendingRecheckObligation

    /** Current derived personal binding state (live from [ProjectionOwnerBinding.state]). */
    fun personalState(): ProjectionOwnerBindingState = personalBinding.state()

    /** Read-only snapshot of the personal [JointOwnerCursor] (no second watermark copy). */
    fun personalSnapshot(): JointOwnerSnapshot = personalBinding.snapshot()

    fun snapshot(): WorkspaceOwnerUpstreamBindingsSnapshot {
        val (isHandleClosed, isHandleRevoked) = synchronized(stateLock) { closed to revoked }
        val personalActive = !isHandleClosed && !isHandleRevoked && !journal.isClosed && personalBinding.isActive
        val resourceActive = !isHandleClosed && !isHandleRevoked && !journal.isClosed && resourceRegistration.isActive
        return WorkspaceOwnerUpstreamBindingsSnapshot(
            owner = owner,
            caller = caller,
            isActive = personalActive && resourceActive,
            isClosed = isHandleClosed,
            personalActive = personalActive,
            personalState = personalBinding.state(),
            personalSnapshot = personalBinding.snapshot(),
            resourceActive = resourceActive,
            resourceHasPendingRecheckObligation = resourceRegistration.hasPendingRecheckObligation,
        )
    }

    /**
     * Re-runs the personal subscribe-buffered initial cut and U12 baseline incorporation on
     * [personalBinding] (e.g., after Resync, §3.5 generation replacement, or circuit-breaker
     * recovery) without disturbing the independent tenant resource registration (§2.6, §3.5, §4.2).
     *
     * @throws BackendStopping if this handle or [journal] is closed or revoked.
     */
    suspend fun rebuildPersonalBaseline(): JointInitialBaselineOutcome<A> {
        currentCoroutineContext().ensureActive()
        if (synchronized(stateLock) { closed || revoked } || journal.isClosed) {
            throw BackendStopping()
        }
        return personalBinding.rebuildBaseline()
    }

    /** Immediately wakes a personal check for [owner] without a trailing window (§2.6). */
    fun requestPersonalCheck(): Boolean {
        if (!isPersonalActive) return false
        return personalPump.requestOwnerCheck(owner)
    }

    /**
     * Marks the independent tenant resource lane for recheck without touching or blocking personal
     * 8-lane `H_agent` (§2.6).
     */
    fun requestResourceRecheck(
        reason: ProjectionResyncReason = ProjectionResyncReason.LaneDiscontinuity,
    ): Boolean {
        if (!isResourceActive) return false
        return resourceScheduler.markTenantRecheckRequired(caller.tenantId, reason)
    }

    /**
     * Immediately revokes both upstream handles by object identity in reverse attachment order
     * (tenant resource registration first, then personal binding). Idempotent and non-blocking;
     * never closes the borrowed [journal].
     */
    fun revoke(): Boolean {
        val firstRevoke = synchronized(stateLock) {
            if (revoked) {
                false
            } else {
                revoked = true
                true
            }
        }
        val revokedResource = resourceRegistration.revoke()
        val revokedPersonal = personalBinding.revoke()
        return firstRevoke || revokedResource || revokedPersonal
    }

    /**
     * Revokes and awaits teardown of both real U11 upstreams in exact reverse attachment order
     * (tenant resource registration first, then personal binding) inside [NonCancellable].
     * Idempotent; never closes the borrowed [journal].
     */
    override suspend fun close() {
        synchronized(stateLock) {
            revoked = true
            closed = true
        }
        closeUpstreamsInReverseOrder(
            primary = null,
            resourceRegistration = resourceRegistration,
            personalBinding = personalBinding,
        )
    }
}

/**
 * Registration coordinator binding a single authenticated owner's [WorkspaceOwnerJournal] to both
 * real U11 upstreams from [CloudApiProjectionRuntime] (`personalPump.bindOwner` first, then
 * independent `resourceScheduler.register`), with strict reverse-order rollback on partial failure,
 * cancellation, or concurrent journal closure (§3.5, §4.2–4.3, U12).
 */
internal object WorkspaceOwnerBindings {
    /**
     * Attaches [journal] to [runtime.personalPump] and [runtime.resourceScheduler] for the
     * authenticated [caller] using the mandatory U13 [aggregateReader].
     */
    suspend fun <A, F> bind(
        caller: UserContext,
        runtime: CloudApiProjectionRuntime,
        journal: WorkspaceOwnerJournal<A, F>,
        aggregateReader: PersonalDurableAggregateReader<A>,
        options: WorkspaceOwnerUpstreamBindOptions = WorkspaceOwnerUpstreamBindOptions(),
    ): WorkspaceOwnerUpstreamBindResult<A, F> = bind(
        caller = caller,
        personalPump = runtime.personalPump,
        resourceScheduler = runtime.resourceScheduler,
        journal = journal,
        aggregateReader = aggregateReader,
        options = options,
    )

    /**
     * Attaches [journal] to [personalPump] (establishing the §3.3 initial baseline cut first) and
     * then to the orthogonal [resourceScheduler] for the authenticated [caller] using the mandatory
     * U13 [aggregateReader].
     *
     * Never fabricates authorization or aggregates, never leaves a half-bound upstream on partial
     * failure or cancellation, and never closes the caller-owned [journal] on failure.
     *
     * @throws IllegalArgumentException if [caller] does not match [journal.owner].
     * @throws BackendStopping if [journal], [personalPump], or [resourceScheduler] is closed/draining.
     */
    suspend fun <A, F> bind(
        caller: UserContext,
        personalPump: PersonalProjectionPump,
        resourceScheduler: TenantResourceScheduler,
        journal: WorkspaceOwnerJournal<A, F>,
        aggregateReader: PersonalDurableAggregateReader<A>,
        options: WorkspaceOwnerUpstreamBindOptions = WorkspaceOwnerUpstreamBindOptions(),
    ): WorkspaceOwnerUpstreamBindResult<A, F> {
        currentCoroutineContext().ensureActive()
        val callerOwner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        require(callerOwner == journal.owner) {
            "Authenticated caller owner ($callerOwner) must match WorkspaceOwnerJournal owner (${journal.owner})."
        }
        if (journal.isClosed) {
            throw BackendStopping()
        }

        // Step 1: Establish personal H_agent + live ActiveSet baseline first so the journal holds
        // an active replay stream before orthogonal ACP resource invalidations begin delivering.
        val personalResult = personalPump.bindOwner(
            caller = caller,
            aggregateReader = aggregateReader,
            sink = journal,
        )
        val personalBound = when (personalResult) {
            is ProjectionOwnerBindResult.Bound -> personalResult
            is ProjectionOwnerBindResult.NotEstablished ->
                return WorkspaceOwnerUpstreamBindResult.PersonalNotEstablished(personalResult.outcome)
        }
        val personalBinding = personalBound.binding

        // Step 2: Register independent tenant resource lane; roll back personal binding on any failure
        // or cancellation without leaving partial state or closing the borrowed journal.
        val resourceRegistration = try {
            currentCoroutineContext().ensureActive()
            if (journal.isClosed) {
                throw BackendStopping()
            }
            resourceScheduler.register(
                caller = caller,
                subscriber = journal,
                requiresInitialRecheck = options.requiresInitialResourceRecheck,
                scheduleImmediately = options.scheduleResourceImmediately,
            )
        } catch (failure: Throwable) {
            closeUpstreamsInReverseOrder(
                primary = failure,
                resourceRegistration = null,
                personalBinding = personalBinding,
            )
            throw failure
        }

        // Final guard against concurrent cancellation or journal close right across register().
        val journalClosedAfterRegister = journal.isClosed
        val coroutineInactiveAfterRegister = !currentCoroutineContext().isActive
        if (journalClosedAfterRegister || coroutineInactiveAfterRegister) {
            val failure: Throwable = if (journalClosedAfterRegister) {
                BackendStopping()
            } else {
                CancellationException("Workspace owner upstream binding cancelled after resource registration.")
            }
            closeUpstreamsInReverseOrder(
                primary = failure,
                resourceRegistration = resourceRegistration,
                personalBinding = personalBinding,
            )
            throw failure
        }

        return WorkspaceOwnerUpstreamBindResult.Bound(
            bindings = WorkspaceOwnerUpstreamBindings(
                caller = caller,
                journal = journal,
                personalPump = personalPump,
                resourceScheduler = resourceScheduler,
                personalBinding = personalBinding,
                resourceRegistration = resourceRegistration,
            ),
            initialBaselineOutcome = personalBound.initialOutcome,
        )
    }
}

private suspend fun closeUpstreamsInReverseOrder(
    primary: Throwable?,
    resourceRegistration: TenantResourceSchedulerRegistration?,
    personalBinding: ProjectionOwnerBinding<*>,
) {
    val combined = withContext(NonCancellable) {
        var failure = primary
        if (resourceRegistration != null) {
            try {
                resourceRegistration.close()
            } catch (cleanup: Throwable) {
                val existing = failure
                if (existing == null) {
                    failure = cleanup
                } else if (existing !== cleanup) {
                    existing.addSuppressed(cleanup)
                }
            }
        }
        try {
            personalBinding.close()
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
