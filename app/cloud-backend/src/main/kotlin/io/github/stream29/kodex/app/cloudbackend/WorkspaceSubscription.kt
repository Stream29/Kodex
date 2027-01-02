package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Reason an authenticated caller was denied personal workspace subscription admission (§4.1, §4.3). */
internal enum class WorkspaceSubscriptionAuthDenyReason {
    /** Caller role or policy does not authorize `AgentAction.Personal` (`AgentScope.Self`). */
    Forbidden,

    /** Caller user or tenant is missing or deleting (`deleting_at IS NOT NULL`). */
    PrincipalUnavailable,

    /** Caller credential/session has been revoked. */
    Revoked,
}

/** Result of verifying an authenticated caller for personal workspace observation (§4.1, §4.3). */
internal sealed interface WorkspaceSubscriptionAuthResult {
    /** Verified active caller whose `(tenantId, userId)` uniquely defines the target [ProjectionOwner]. */
    data class Authorized(
        val caller: UserContext,
    ) : WorkspaceSubscriptionAuthResult

    data class Denied(
        val reason: WorkspaceSubscriptionAuthDenyReason,
    ) : WorkspaceSubscriptionAuthResult
}

/**
 * Mandatory real authorization verification port injected by U14/host before acquiring a shared
 * [WorkspaceOwnerObserver] lease (§4.1, §4.3). Never fabricated with a default allow-all stub.
 */
internal fun interface WorkspaceSubscriptionAuthorizer {
    suspend fun verifyPersonalWorkspaceCaller(caller: UserContext): WorkspaceSubscriptionAuthResult
}

/**
 * Internal subscribe cursor input for a personal workspace stream (§4.1, §4.3).
 *
 * Intentionally omits any owner, tenant, `heldQueries`, `heldAgents`, or `detailDemand` fields:
 * the target [ProjectionOwner] is derived strictly from the verified authenticated [UserContext].
 */
internal sealed interface WorkspaceRequestedCursor {
    /** Fresh subscription requesting a complete initial baseline snapshot (`resumed = false`). */
    data object None : WorkspaceRequestedCursor

    /** Raw client-supplied cursor fields validated strictly before acquiring an observer lease. */
    data class Raw(
        val streamId: String,
        val offset: Long,
    ) : WorkspaceRequestedCursor

    /** Pre-validated [OwnerReplayCursor] (re-validated before acquiring an observer lease). */
    data class Validated(
        val cursor: OwnerReplayCursor,
    ) : WorkspaceRequestedCursor
}

/** Control and diagnostics handle for one active single-subscriber workspace stream (§4.2–4.3). */
internal interface WorkspaceSubscriptionHandle : CoroutineCloseable {
    val owner: ProjectionOwner
    val caller: UserContext

    /** True strictly after the first valid business frame has been emitted (HTTP 200 & keepalive gate, §4.3). */
    val hasCommittedFirstBusinessFrame: Boolean

    /** Keepalive is forbidden prior to the first committed business frame (§4.3). */
    val canEmitKeepalive: Boolean

    val confirmedCursor: ObservationCursor?
    val isActive: Boolean
    val isClosed: Boolean

    fun downstreamSnapshot(): WorkspaceDownstreamSnapshot

    /**
     * Non-blockingly stops this single subscriber: cancels its delivery Job and detaches its
     * downstream without closing the shared [WorkspaceOwnerObserver] or disturbing other subscribers.
     */
    fun revoke(): Boolean

    /**
     * Stops this subscriber, awaits downstream release FIRST, and ONLY THEN returns this
     * subscriber's original [WorkspaceOwnerLease] without self-deadlock or closing the shared observer.
     */
    override suspend fun close()
}

/** Terminal outcome of one single-subscriber workspace stream lifecycle (§4.2–4.3). */
internal sealed interface WorkspaceSubscriptionOutcome {
    /** Caller failed authorization before acquiring any observer lease or committing any frame. */
    data class AuthorizationDenied(
        val reason: WorkspaceSubscriptionAuthDenyReason,
    ) : WorkspaceSubscriptionOutcome

    /** Client cursor was malformed prior to acquiring any observer lease or committing any frame. */
    data class RejectedBeforeAcquire(
        val reason: WorkspaceResumeRejectReason,
    ) : WorkspaceSubscriptionOutcome

    /** Subscriber acquired its lease, executed delivery, released downstream, and returned its lease. */
    data class Completed(
        val deliveryOutcome: WorkspaceSubscriberDeliveryOutcome,
    ) : WorkspaceSubscriptionOutcome
}

/** Result of starting a scope-managed background workspace subscription. */
internal sealed interface WorkspaceSubscriptionStartResult {
    data class Started(
        val handle: WorkspaceSubscriptionHandle,
        val job: Job,
    ) : WorkspaceSubscriptionStartResult

    data class AuthorizationDenied(
        val reason: WorkspaceSubscriptionAuthDenyReason,
    ) : WorkspaceSubscriptionStartResult

    data class RejectedBeforeAcquire(
        val reason: WorkspaceResumeRejectReason,
    ) : WorkspaceSubscriptionStartResult
}

/**
 * Single-subscriber personal workspace lifecycle coordinator connecting a shared
 * [WorkspaceOwnerRegistry] of [WorkspaceOwnerObserver] instances with [WorkspaceSubscriberDelivery]
 * (§3.5, §4.2–4.3, U12).
 *
 * Invariants:
 * - Derives the target [ProjectionOwner] exclusively from the verified authenticated [UserContext]
 *   after checking `reviewAgentAccess(caller, AgentAction.Personal) == AgentScope.Self` and
 *   mandatory [authorizer]; never accepts a request-supplied owner.
 * - Validates raw resume cursors before acquiring a lease so malformed requests fail closed with
 *   zero observer allocation and zero emitted frames.
 * - Acquires exactly one identity-scoped [WorkspaceOwnerLease] from [registry], binds a dedicated
 *   [WorkspaceSubscriberDelivery] to `lease.instance.newSubscriberUpstream()` (attach-before-cut),
 *   and enforces strict teardown order on completion, failure, or cancellation:
 *   1. Close/detach THIS subscriber's [WorkspaceSubscriberDelivery] first;
 *   2. Return THIS subscriber's original [WorkspaceOwnerLease] second (`lease.close()`).
 * - Never closes the shared [WorkspaceOwnerObserver] directly upon a single subscriber exiting and
 *   never borrows a replacement observer instance on teardown.
 * - Retains mandatory injection points for U13 aggregates (via [registry]'s [WorkspaceOwnerObserver]
 *   type parameter `A`), U14 encoding ([baselineEncoder] + `F`), and real authorization ([authorizer]).
 */
internal class WorkspaceSubscriptionService<A, E, F>(
    private val registry: WorkspaceOwnerRegistry<WorkspaceOwnerObserver<A, F>>,
    private val authorizer: WorkspaceSubscriptionAuthorizer,
    private val baselineEncoder: WorkspaceBaselineFrameEncoder<E>,
    private val downstreamBudget: WorkspaceDownstreamBudget = WorkspaceDownstreamBudget(),
    private val baselineBudget: WorkspaceBaselineChunkBudget = WorkspaceBaselineChunkBudget(
        maxDownstreamQueueBytes = minOf(downstreamBudget.maxBytes, BusinessBudget.S.responseBytes),
        maxChunkEncodedBytes = minOf(
            minOf(downstreamBudget.maxBytes, BusinessBudget.S.responseBytes),
            DefaultWorkspaceBaselineMaxChunkEncodedBytes,
        ),
    ),
) {
    /**
     * Executes one full single-subscriber workspace stream on the caller's cancellable coroutine:
     * authorize -> validate cursor -> acquire shared observer lease -> attach-before-cut delivery ->
     * release downstream first -> return original lease second.
     *
     * Preserves cancellation propagation and aggregates teardown errors via suppressed exceptions
     * without masking the primary delivery failure or closing the shared observer directly.
     */
    suspend fun runSubscription(
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor = WorkspaceRequestedCursor.None,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)? = null,
    ): WorkspaceSubscriptionOutcome {
        val admitted = when (val admission = admitRequest(caller, requestedCursor)) {
            is AdmissionResult.Denied -> return WorkspaceSubscriptionOutcome.AuthorizationDenied(admission.reason)
            is AdmissionResult.RejectedCursor -> return WorkspaceSubscriptionOutcome.RejectedBeforeAcquire(admission.reason)
            is AdmissionResult.Admitted -> admission
        }
        val lease = acquireVerifiedLease(admitted.owner)
        val delivery = try {
            createDelivery(admitted.owner, lease.instance)
        } catch (failure: Throwable) {
            closeLeaseAfterFailure(lease, failure)
            throw failure
        }
        val myJob = currentCoroutineContext().job
        val handle = ManagedWorkspaceSubscription(
            owner = admitted.owner,
            caller = admitted.caller,
            lease = lease,
            delivery = delivery,
            initialJob = myJob,
        )
        var primaryFailure: Throwable? = null
        return try {
            withContext(SubscriptionExecutionContext(handle = handle)) {
                onHandleReady?.invoke(handle)
                val deliveryOutcome = delivery.run(admitted.cursor, sink)
                WorkspaceSubscriptionOutcome.Completed(deliveryOutcome)
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val teardownFailure = withContext(NonCancellable) {
                handle.releaseDownstreamThenLease(primaryFailure, expectedJob = myJob)
            }
            if (primaryFailure == null && teardownFailure != null) {
                throw teardownFailure
            }
        }
    }

    /**
     * Admits caller/cursor, acquires the shared observer lease, and launches a single cancellable
     * subscription coroutine on [scope], returning an identity-scoped [WorkspaceSubscriptionHandle]
     * and its captured original [Job].
     *
     * If launching or starting fails, releases downstream first and returns the original lease in
     * `NonCancellable` without leaking either resource.
     */
    suspend fun startSubscription(
        scope: CoroutineScope,
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor = WorkspaceRequestedCursor.None,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        name: String? = null,
        onComplete: ((WorkspaceSubscriptionOutcome) -> Unit)? = null,
    ): WorkspaceSubscriptionStartResult {
        val admitted = when (val admission = admitRequest(caller, requestedCursor)) {
            is AdmissionResult.Denied ->
                return WorkspaceSubscriptionStartResult.AuthorizationDenied(admission.reason)
            is AdmissionResult.RejectedCursor ->
                return WorkspaceSubscriptionStartResult.RejectedBeforeAcquire(admission.reason)
            is AdmissionResult.Admitted -> admission
        }
        val lease = acquireVerifiedLease(admitted.owner)
        val delivery = try {
            createDelivery(admitted.owner, lease.instance)
        } catch (failure: Throwable) {
            closeLeaseAfterFailure(lease, failure)
            throw failure
        }
        val handle = ManagedWorkspaceSubscription(
            owner = admitted.owner,
            caller = admitted.caller,
            lease = lease,
            delivery = delivery,
            initialJob = null,
        )
        val jobName = name ?: "workspace-subscription-${admitted.owner.ownerUserId.value}"
        val launched = try {
            var capturedJob: Job? = null
            val job = scope.launch(
                context = CoroutineName(jobName) + SubscriptionExecutionContext(handle = handle),
                start = CoroutineStart.LAZY,
            ) {
                val runningJob = checkNotNull(capturedJob)
                var primaryFailure: Throwable? = null
                val outcome = try {
                    WorkspaceSubscriptionOutcome.Completed(delivery.run(admitted.cursor, sink))
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    val teardownFailure = withContext(NonCancellable) {
                        handle.releaseDownstreamThenLease(primaryFailure, expectedJob = runningJob)
                    }
                    if (primaryFailure == null && teardownFailure != null) {
                        throw teardownFailure
                    }
                }
                onComplete?.invoke(outcome)
            }
            capturedJob = job
            handle.bindLaunchedJob(job)
            job.invokeOnCompletion {
                handle.onLaunchedJobCompleted(job)
            }
            job.start()
            job
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                handle.releaseDownstreamThenLease(failure, expectedJob = null)
            }
            throw failure
        }
        return WorkspaceSubscriptionStartResult.Started(
            handle = handle,
            job = launched,
        )
    }

    private suspend fun admitRequest(
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor,
    ): AdmissionResult {
        currentCoroutineContext().ensureActive()
        if (reviewAgentAccess(caller, AgentAction.Personal) != AgentScope.Self) {
            return AdmissionResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val verifiedCaller = when (val auth = authorizer.verifyPersonalWorkspaceCaller(caller)) {
            is WorkspaceSubscriptionAuthResult.Denied -> return AdmissionResult.Denied(auth.reason)
            is WorkspaceSubscriptionAuthResult.Authorized -> auth.caller
        }
        check(verifiedCaller.tenantId == caller.tenantId && verifiedCaller.userId == caller.userId) {
            "WorkspaceSubscriptionAuthorizer returned mismatched principal " +
                "(${verifiedCaller.tenantId}/${verifiedCaller.userId}) for caller " +
                "(${caller.tenantId}/${caller.userId})."
        }
        if (reviewAgentAccess(verifiedCaller, AgentAction.Personal) != AgentScope.Self) {
            return AdmissionResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val validatedCursor = when (requestedCursor) {
            WorkspaceRequestedCursor.None -> null
            is WorkspaceRequestedCursor.Raw -> validateReplayCursorOrNull(
                streamId = requestedCursor.streamId,
                offset = requestedCursor.offset,
            ) ?: return AdmissionResult.RejectedCursor(WorkspaceResumeRejectReason.MalformedCursor)

            is WorkspaceRequestedCursor.Validated -> validateReplayCursorOrNull(
                streamId = requestedCursor.cursor.streamId,
                offset = requestedCursor.cursor.offset,
            ) ?: return AdmissionResult.RejectedCursor(WorkspaceResumeRejectReason.MalformedCursor)
        }
        val owner = ProjectionOwner(
            tenantId = verifiedCaller.tenantId,
            ownerUserId = verifiedCaller.userId,
        )
        return AdmissionResult.Admitted(
            caller = verifiedCaller,
            owner = owner,
            cursor = validatedCursor,
        )
    }

    private suspend fun acquireVerifiedLease(
        owner: ProjectionOwner,
    ): WorkspaceOwnerLease<WorkspaceOwnerObserver<A, F>> {
        val lease = registry.acquire(owner)
        if (lease.owner != owner || lease.instance.owner != owner) {
            val mismatch = IllegalStateException(
                "Acquired WorkspaceOwnerLease/observer owner mismatch: expected=$owner, " +
                    "lease=${lease.owner}, observer=${lease.instance.owner}.",
            )
            closeLeaseAfterFailure(lease, mismatch)
            throw mismatch
        }
        return lease
    }

    private fun createDelivery(
        owner: ProjectionOwner,
        observer: WorkspaceOwnerObserver<A, F>,
    ): WorkspaceSubscriberDelivery<A, E, F> = WorkspaceSubscriberDelivery(
        owner = owner,
        upstream = observer.newSubscriberUpstream(),
        baselineEncoder = baselineEncoder,
        downstreamBudget = downstreamBudget,
        baselineBudget = baselineBudget,
    )

    private suspend fun closeLeaseAfterFailure(
        lease: WorkspaceOwnerLease<WorkspaceOwnerObserver<A, F>>,
        primaryFailure: Throwable,
    ) {
        withContext(NonCancellable) {
            try {
                lease.close()
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== primaryFailure) {
                    primaryFailure.addSuppressed(cleanupFailure)
                }
            }
        }
    }

    private sealed interface AdmissionResult {
        data class Admitted(
            val caller: UserContext,
            val owner: ProjectionOwner,
            val cursor: OwnerReplayCursor?,
        ) : AdmissionResult

        data class Denied(
            val reason: WorkspaceSubscriptionAuthDenyReason,
        ) : AdmissionResult

        data class RejectedCursor(
            val reason: WorkspaceResumeRejectReason,
        ) : AdmissionResult
    }

    private class SubscriptionExecutionContext(
        val handle: ManagedWorkspaceSubscription<*, *, *>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<SubscriptionExecutionContext>
    }

    private class ManagedWorkspaceSubscription<A, E, F>(
        override val owner: ProjectionOwner,
        override val caller: UserContext,
        private val lease: WorkspaceOwnerLease<WorkspaceOwnerObserver<A, F>>,
        private val delivery: WorkspaceSubscriberDelivery<A, E, F>,
        initialJob: Job?,
    ) : WorkspaceSubscriptionHandle {
        private val stateLock: Any = Any()
        private var subscriptionJob: Job? = initialJob
        private var pendingJoinJob: Job? = null
        private var revoked: Boolean = false
        private var closed: Boolean = false
        private var leaseReleased: Boolean = false

        override val hasCommittedFirstBusinessFrame: Boolean
            get() = delivery.hasCommittedFirstBusinessFrame

        override val canEmitKeepalive: Boolean
            get() = delivery.canEmitKeepalive

        override val confirmedCursor: ObservationCursor?
            get() = delivery.confirmedCursor

        override val isActive: Boolean
            get() = synchronized(stateLock) { !revoked && !closed } && !delivery.isClosed && lease.isActive

        override val isClosed: Boolean
            get() = synchronized(stateLock) { closed } || delivery.isClosed

        override fun downstreamSnapshot(): WorkspaceDownstreamSnapshot = delivery.downstreamSnapshot()

        fun bindLaunchedJob(job: Job) {
            synchronized(stateLock) {
                check(subscriptionJob == null) {
                    "ManagedWorkspaceSubscription already has a bound Job."
                }
                subscriptionJob = job
            }
        }

        fun onLaunchedJobCompleted(completed: Job) {
            val shouldRevokeLease = synchronized(stateLock) {
                if (subscriptionJob === completed) {
                    subscriptionJob = null
                }
                if (pendingJoinJob === completed) {
                    pendingJoinJob = null
                }
                closed = true
                revoked = true
                // If a LAZY job was cancelled before entering its body, release downstream first,
                // then revoke the original lease so neither resource leaks.
                if (!leaseReleased) {
                    leaseReleased = true
                    true
                } else {
                    false
                }
            }
            delivery.revoke()
            if (shouldRevokeLease) {
                lease.revoke()
            }
        }

        override fun revoke(): Boolean {
            val capturedJob: Job?
            val releaseLeaseDirectly: Boolean
            synchronized(stateLock) {
                if (revoked) return false
                revoked = true
                capturedJob = subscriptionJob
                pendingJoinJob = capturedJob
                // When a delivery coroutine is still active, cancel it and let its finally (or close())
                // release delivery BEFORE returning the lease. Only revoke lease directly when no job remains.
                releaseLeaseDirectly = if (capturedJob == null && !leaseReleased) {
                    leaseReleased = true
                    true
                } else {
                    false
                }
            }
            delivery.revoke()
            capturedJob?.cancel()
            if (releaseLeaseDirectly) {
                lease.revoke()
            }
            return true
        }

        override suspend fun close() {
            revoke()
            val jobToJoin = synchronized(stateLock) { pendingJoinJob }
            val isSelf = currentCoroutineContext()[SubscriptionExecutionContext]?.handle === this ||
                (jobToJoin != null && currentCoroutineContext()[Job] === jobToJoin)
            if (isSelf) {
                // Self-close inside the subscription coroutine: revoke() already revoked delivery and
                // cancelled this Job; let the unwinding finally release delivery before returning lease.
                return
            }
            if (jobToJoin != null) {
                try {
                    jobToJoin.join()
                } finally {
                    synchronized(stateLock) {
                        if (pendingJoinJob === jobToJoin) {
                            pendingJoinJob = null
                        }
                        if (subscriptionJob === jobToJoin) {
                            subscriptionJob = null
                        }
                    }
                }
            }
            val teardownFailure = withContext(NonCancellable) {
                releaseDownstreamThenLease(primaryFailure = null, expectedJob = jobToJoin)
            }
            if (teardownFailure != null) {
                throw teardownFailure
            }
        }

        /**
         * Strict two-phase teardown: ALWAYS closes THIS subscriber's [delivery] FIRST, and ONLY
         * AFTER [delivery] finishes closing returns THIS subscriber's original [lease] (`lease.close()`).
         * Never closes the shared [WorkspaceOwnerObserver] directly.
         */
        suspend fun releaseDownstreamThenLease(
            primaryFailure: Throwable?,
            expectedJob: Job?,
        ): Throwable? {
            var recordedFailure: Throwable? = null
            fun record(failure: Throwable) {
                if (primaryFailure != null) {
                    if (failure !== primaryFailure) {
                        primaryFailure.addSuppressed(failure)
                    }
                } else if (recordedFailure == null) {
                    recordedFailure = failure
                } else if (failure !== recordedFailure) {
                    recordedFailure.addSuppressed(failure)
                }
            }

            try {
                delivery.close()
            } catch (failure: Throwable) {
                record(failure)
            }

            val shouldCloseLease = synchronized(stateLock) {
                revoked = true
                closed = true
                if (expectedJob != null) {
                    if (subscriptionJob === expectedJob) {
                        subscriptionJob = null
                    }
                    if (pendingJoinJob === expectedJob) {
                        pendingJoinJob = null
                    }
                }
                if (!leaseReleased) {
                    leaseReleased = true
                    true
                } else {
                    false
                }
            }
            // Always ensure lease.close() completes (idempotent on already-revoked lease, awaits
            // zero-linger teardown if needed without closing a newer observer for the same owner).
            if (shouldCloseLease || lease.isActive) {
                try {
                    lease.close()
                } catch (failure: Throwable) {
                    record(failure)
                }
            }
            return recordedFailure
        }
    }
}
