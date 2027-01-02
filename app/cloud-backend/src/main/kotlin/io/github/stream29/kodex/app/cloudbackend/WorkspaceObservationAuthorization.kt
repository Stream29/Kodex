package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.readActivePrimaryWorkspacePrincipal
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Default maximum interval between authoritative outbound credential/principal re-checks on a G168 stream (§4.1–4.3). */
internal val DefaultWorkspaceOutboundReverifyInterval: Duration = 5.seconds

/**
 * Narrow authoritative principal-liveness and role-resolution port backed by primary PostgreSQL
 * (`users` joined with `tenants`, both `deleting_at IS NULL`) without reading passwords or secrets
 * (§2.6, §4.1–4.3, U14).
 */
internal fun interface WorkspaceAuthoritativePrincipalReader {
    /**
     * Reads the current active, non-deleting [UserContext] (`tenantId`, `userId`, live `TenantRole`)
     * for [owner], returning `null` if either the user or tenant is missing, deleting, or carries
     * an unrecognized role.
     */
    suspend fun readActivePrincipal(owner: ProjectionOwner): UserContext?
}

/**
 * Production PostgreSQL implementation of [WorkspaceAuthoritativePrincipalReader] querying primary
 * `users` joined with `tenants` under `users.deleting_at IS NULL AND tenants.deleting_at IS NULL`
 * without touching `password_hash` or any credential table (§2.6, §4.1–4.3).
 */
internal class PostgresWorkspaceAuthoritativePrincipalReader(
    private val database: PostgresDatabase,
) : WorkspaceAuthoritativePrincipalReader {
    override suspend fun readActivePrincipal(owner: ProjectionOwner): UserContext? =
        database.readActivePrimaryWorkspacePrincipal(owner)
}

/**
 * Fail-closed exception raised strictly BEFORE forwarding an outbound G168 frame when the
 * subscriber's credential, role, tenant/user liveness, or `Personal/Self` authorization has been
 * lost (§4.1–4.3, U14).
 */
internal class WorkspaceOutboundAuthorizationLostException(
    val owner: ProjectionOwner,
    val reason: WorkspaceSubscriptionAuthDenyReason,
    val hasCommittedFirstBusinessFrame: Boolean,
    val wholePrincipalUnavailable: Boolean,
    cause: Throwable? = null,
) : IllegalStateException(
    "G168 outbound authorization lost for $owner: reason=$reason, " +
        "wholePrincipalUnavailable=$wholePrincipalUnavailable, " +
        "committedFirst=$hasCommittedFirstBusinessFrame",
    cause,
)

/**
 * Summary of one authoritative user/scope re-verification sweep separating individual-subscription
 * revocations from whole-owner revocations (§4.2–4.3).
 */
internal data class WorkspaceAuthReverifyReport(
    val checkedSubscriptions: Int,
    val revokedSubscriptions: Int,
    val revokedOwners: Set<ProjectionOwner>,
)

/**
 * Production G168 personal-workspace authority coordinator providing concrete
 * [WorkspaceOwnerCallerResolver] and [WorkspaceSubscriptionAuthorizer] implementations backed by
 * [WorkspaceAuthoritativePrincipalReader] and real authenticated [CloudBusinessIdentity] callers
 * (§2.6, §3.3, §4.1–4.5, U14).
 *
 * Invariants:
 * - **No self-authorization from `owner` ID or bare `UserContext`**: both [callerResolver] and
 *   [authorizer] fail closed unless backed by a real, currently active authenticated subscriber
 *   admission carrying a verified [CloudBusinessIdentity] + live [BusinessCredential] (never
 *   forging authentication and never accepting `EnvironmentAgent` or `Unauthenticated` callers).
 * - **No stale `UserContext` reuse**: initial subscribe, reconnect, shared observer creation, and
 *   outbound delivery all freshly query [principalReader] (`users` joined with `tenants`, both
 *   `deleting_at IS NULL`, exact current `TenantRole`), verify `Personal/Self`, and re-verify the
 *   subscriber's original [BusinessCredential] without copying or impersonating that credential
 *   onto the shared observer.
 * - **Strict separation of individual-subscription revocation vs whole-principal revocation**:
 *   revoking one browser session, device token, AgentCli credential, or subscription handle stops
 *   strictly that subscriber without disturbing sibling sessions or tearing down the shared
 *   `WorkspaceOwnerObserver`; revoking a user or tenant tears down all matching subscriptions AND
 *   invokes [WorkspaceObservationLifecycleHandle.revokeOwner] / `revokeTenant`.
 * - **Explicit real event hooks only**: exposes explicit entry points for browser/device/AgentCli
 *   credential revocation, user/scope authoritative re-verification, and whole-owner/user/tenant
 *   revocation without fabricating missing event sources.
 */
internal class WorkspaceObservationAuthorization(
    private val principalReader: WorkspaceAuthoritativePrincipalReader,
    private val lifecycleHandleProvider: () -> WorkspaceObservationLifecycleHandle? = { null },
    private val clock: Clock = Clock.System,
    private val outboundReverifyInterval: Duration = DefaultWorkspaceOutboundReverifyInterval,
) {
    constructor(
        database: PostgresDatabase,
        lifecycleHandleProvider: () -> WorkspaceObservationLifecycleHandle? = { null },
        clock: Clock = Clock.System,
        outboundReverifyInterval: Duration = DefaultWorkspaceOutboundReverifyInterval,
    ) : this(
        principalReader = PostgresWorkspaceAuthoritativePrincipalReader(database),
        lifecycleHandleProvider = lifecycleHandleProvider,
        clock = clock,
        outboundReverifyInterval = outboundReverifyInterval,
    )

    init {
        require(!outboundReverifyInterval.isNegative()) {
            "WorkspaceObservationAuthorization.outboundReverifyInterval must not be negative, got $outboundReverifyInterval."
        }
    }

    private val stateLock: Any = Any()
    private val nextSubscriptionId = AtomicLong(0L)
    private val activeSubscriptions = LinkedHashMap<Long, ActiveSubscriptionAdmission>()
    private val creationProofsByJob = LinkedHashMap<Job, ObserverCreationProof>()

    /**
     * Concrete [WorkspaceOwnerCallerResolver] for `WorkspaceObservationRuntime` /
     * `WorkspaceObservationHostDependencies`.
     *
     * Never resolves from a bare [ProjectionOwner] ID alone: requires at least one currently active,
     * non-revoked authenticated subscriber admission for [owner], freshly verifies primary PG
     * `(tenant, user, deleting_at IS NULL, current role)` + `Personal/Self`, verifies live
     * credential validity of an active subscriber without impersonating or transferring credentials,
     * and records a job-bound one-shot [ObserverCreationProof] for the immediate paired
     * [authorizer] check on the same creation coroutine.
     */
    val callerResolver: WorkspaceOwnerCallerResolver = WorkspaceOwnerCallerResolver { owner ->
        resolveAuthorizedOwnerForObserverCreation(owner)
    }

    /**
     * Concrete [WorkspaceSubscriptionAuthorizer] for `WorkspaceObservationRuntime` /
     * `WorkspaceSubscriptionService` / `WorkspaceObservationHostDependencies`.
     *
     * Verifies either:
     * 1. A real subscriber coroutine carrying [WorkspaceAuthenticatedCallerContext] (initial
     *    subscribe or reconnect), re-checking bound coroutine identity, `Personal/Self`, live
     *    original [BusinessCredential], and fresh primary PG `(tenant, user, deleting_at IS NULL,
     *    exact role)`; OR
     * 2. The immediate observer-creation verification step on a creation coroutine holding a valid
     *    job-bound [ObserverCreationProof] issued by [callerResolver], re-checking fresh primary PG
     *    liveness/role, `Personal/Self`, and at least one surviving live subscriber admission.
     *
     * Never authorizes a bare [UserContext] lacking both verified contexts.
     */
    val authorizer: WorkspaceSubscriptionAuthorizer = WorkspaceSubscriptionAuthorizer { caller ->
        verifyPersonalWorkspaceCallerInternal(caller)
    }

    /** Snapshot of currently tracked active individual subscription IDs (diagnostics/testing only). */
    fun activeSubscriptionCount(): Int = synchronized(stateLock) { activeSubscriptions.size }

    /** Snapshot of active individual subscription count for one [owner]. */
    fun activeSubscriptionCountForOwner(owner: ProjectionOwner): Int = synchronized(stateLock) {
        activeSubscriptions.values.count { it.owner == owner && !it.isRevoked }
    }

    /**
     * Authorizes one real authenticated [identity] (initial subscribe or reconnect), registers an
     * isolated per-subscription admission, wraps [sink] with [WorkspaceAuthorizingOutboundSink] so
     * mid-stream revocation or principal deletion closes delivery strictly before emitting any
     * unauthorized frame, and executes [run] on the caller's coroutine (§4.1–4.3).
     *
     * Never impersonates credentials, never reuses a stale `UserContext`, and releases strictly this
     * subscription's admission on exit without disturbing sibling subscriptions of the same owner.
     */
    suspend fun <A, E, F> runAuthorizedSubscription(
        hostBinding: WorkspaceObservationHostBinding<A, E, F>,
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        lease: CloudBusinessSubscriptions.Lease? = null,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)? = null,
    ): WorkspaceSubscriptionOutcome = executeAuthorizedSubscription(
        identity = identity,
        request = request,
        sink = sink,
        lease = lease,
        onHandleReady = onHandleReady,
    ) { caller, requestedCursor, guardedSink, handleCallback ->
        hostBinding.runSubscription(
            caller = caller,
            requestedCursor = requestedCursor,
            sink = guardedSink,
            onHandleReady = handleCallback,
        )
    }

    /**
     * Same-scope overload targeting [WorkspaceObservationRuntime] directly (without requiring a
     * [WorkspaceObservationHostBinding] wrapper).
     */
    suspend fun <A, E, F> runAuthorizedSubscription(
        runtime: WorkspaceObservationRuntime<A, E, F>,
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        lease: CloudBusinessSubscriptions.Lease? = null,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)? = null,
    ): WorkspaceSubscriptionOutcome = executeAuthorizedSubscription(
        identity = identity,
        request = request,
        sink = sink,
        lease = lease,
        onHandleReady = onHandleReady,
    ) { caller, requestedCursor, guardedSink, handleCallback ->
        runtime.runSubscription(
            caller = caller,
            requestedCursor = requestedCursor,
            sink = guardedSink,
            onHandleReady = handleCallback,
        )
    }

    private suspend fun <A, E, F> executeAuthorizedSubscription(
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        lease: CloudBusinessSubscriptions.Lease?,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)?,
        runWithVerifiedCaller: suspend (
            caller: UserContext,
            requestedCursor: WorkspaceRequestedCursor,
            guardedSink: WorkspaceOutboundFrameSink<E, A, F>,
            handleCallback: (WorkspaceSubscriptionHandle) -> Unit,
        ) -> WorkspaceSubscriptionOutcome,
    ): WorkspaceSubscriptionOutcome {
        currentCoroutineContext().ensureActive()
        val preAuth = verifyIdentityAuthoritatively(identity = identity, lease = lease)
        val verifiedCaller = when (preAuth) {
            is WorkspaceSubscriptionAuthResult.Denied ->
                return WorkspaceSubscriptionOutcome.AuthorizationDenied(preAuth.reason)

            is WorkspaceSubscriptionAuthResult.Authorized -> preAuth.caller
        }
        val credential = identity.credential
            ?: return WorkspaceSubscriptionOutcome.AuthorizationDenied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        val owner = ProjectionOwner(
            tenantId = verifiedCaller.tenantId,
            ownerUserId = verifiedCaller.userId,
        )
        val admission = ActiveSubscriptionAdmission(
            subscriptionId = nextSubscriptionId.incrementAndGet(),
            owner = owner,
            identity = identity,
            credential = credential,
            lease = lease,
            initialVerifiedAt = clock.now(),
        )
        synchronized(stateLock) {
            activeSubscriptions[admission.subscriptionId] = admission
        }
        val guardedSink = WorkspaceAuthorizingOutboundSink(
            admission = admission,
            delegate = sink,
            authorization = this,
        )
        return try {
            withContext(WorkspaceAuthenticatedCallerContext(admission)) {
                runWithVerifiedCaller(
                    verifiedCaller,
                    WorkspaceFrameEncoding.toRequestedCursor(request),
                    guardedSink,
                ) { handle ->
                    admission.bindHandle(handle)
                    onHandleReady?.invoke(handle)
                }
            }
        } finally {
            withContext(NonCancellable) {
                synchronized(stateLock) {
                    activeSubscriptions.remove(admission.subscriptionId, admission)
                }
                admission.clearHandleReference()
            }
        }
    }

    /**
     * Authorizes [identity] directly (without opening a subscription) against live credential state,
     * `Personal/Self`, bound coroutine caller consistency, and fresh primary PG liveness/role.
     */
    suspend fun verifyIdentityAuthoritatively(
        identity: CloudBusinessIdentity,
        lease: CloudBusinessSubscriptions.Lease? = null,
    ): WorkspaceSubscriptionAuthResult {
        currentCoroutineContext().ensureActive()
        if (!isPersonalWorkspaceBusinessCaller(identity.caller)) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val credential = identity.credential
            ?: return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        val claimedUser = identity.user
        if (!isSelfPersonalScopeAuthorized(claimedUser)) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        if (!matchesBoundCoroutineCallerIfPresent(claimedUser)) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        if (lease != null) {
            val leaseDeny = checkLeaseActiveOrDenyReason(lease)
            if (leaseDeny != null) {
                return WorkspaceSubscriptionAuthResult.Denied(leaseDeny)
            }
        }
        val owner = ProjectionOwner(
            tenantId = claimedUser.tenantId,
            ownerUserId = claimedUser.userId,
        )
        val freshPrincipal = principalReader.readActivePrincipal(owner)
            ?: return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable)
        if (freshPrincipal != claimedUser) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        }
        if (!isSelfPersonalScopeAuthorized(freshPrincipal)) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val credentialDeny = verifyCredentialLiveOrDenyReason(credential)
        if (credentialDeny != null) {
            return WorkspaceSubscriptionAuthResult.Denied(credentialDeny)
        }
        return WorkspaceSubscriptionAuthResult.Authorized(freshPrincipal)
    }

    // =========================================================================
    // Per-Subscription Revocation (isolated: NEVER tears down shared owner observer)
    // =========================================================================

    /** Revokes strictly subscriptions bound to browser session [sessionId] (leaves sibling sessions & observer alive). */
    fun revokeBrowserSession(sessionId: String): Int {
        if (sessionId.isEmpty()) return 0
        return revokeBrowserSessionHash(sha256Hex(sessionId))
    }

    /** Revokes strictly subscriptions bound to hashed browser session [sessionHash]. */
    fun revokeBrowserSessionHash(sessionHash: String): Int =
        revokeCredentialKey(BusinessCredentialKey.Browser(sessionHash))

    /**
     * Revokes strictly subscriptions bound directly to device token [tokenId] or to a browser
     * session backed by [tokenId] (`parentDeviceId == tokenId`), leaving sibling sessions alive.
     */
    fun revokeDeviceToken(tokenId: String): Int {
        if (tokenId.isBlank()) return 0
        return revokeMatchingSubscriptions(WorkspaceSubscriptionAuthDenyReason.Revoked) { admission ->
            val key = admission.credential.key
            (key is BusinessCredentialKey.Device && key.tokenId == tokenId) ||
                admission.credential.parentDeviceId == tokenId
        }
    }

    /** Revokes strictly subscriptions bound to any AgentCli credential ID in [credentialIds]. */
    fun revokeAgentCliCredentials(credentialIds: Set<String>): Int {
        if (credentialIds.isEmpty()) return 0
        return revokeMatchingSubscriptions(WorkspaceSubscriptionAuthDenyReason.Revoked) { admission ->
            val key = admission.credential.key
            key is BusinessCredentialKey.AgentCli && key.credentialId in credentialIds
        }
    }

    /** Revokes strictly subscriptions matching exact [key] (never revokes whole owner observer). */
    fun revokeCredentialKey(key: BusinessCredentialKey): Int =
        revokeMatchingSubscriptions(WorkspaceSubscriptionAuthDenyReason.Revoked) { admission ->
            admission.credential.key == key
        }

    /** Revokes strictly one tracked subscription by its unique [subscriptionId]. */
    fun revokeSubscription(
        subscriptionId: Long,
        reason: WorkspaceSubscriptionAuthDenyReason = WorkspaceSubscriptionAuthDenyReason.Revoked,
    ): Boolean {
        val target = synchronized(stateLock) { activeSubscriptions[subscriptionId] } ?: return false
        return target.revokeLocally(reason)
    }

    // =========================================================================
    // Whole-Owner / Whole-User / Whole-Tenant Revocation (tears down shared observer)
    // =========================================================================

    /**
     * Revokes the ENTIRE personal workspace principal [owner]: immediately revokes every active
     * subscription for [owner], invalidates any in-flight observer-creation proofs for [owner], and
     * tears down the shared `WorkspaceOwnerObserver` via [WorkspaceObservationLifecycleHandle.revokeOwner].
     */
    suspend fun revokeOwnerPrincipal(
        owner: ProjectionOwner,
        lifecycleHandle: WorkspaceObservationLifecycleHandle? = lifecycleHandleProvider(),
        subscriptionDenyReason: WorkspaceSubscriptionAuthDenyReason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
    ): Boolean {
        revokeMatchingSubscriptions(subscriptionDenyReason) { it.owner == owner }
        invalidateCreationProofs { it.owner == owner }
        return lifecycleHandle?.revokeOwner(owner) ?: false
    }

    /** Whole-principal revocation for `(tenantId, userId)` delegating to [revokeOwnerPrincipal]. */
    suspend fun revokeUserPrincipal(
        tenantId: TenantId,
        userId: UserId,
        lifecycleHandle: WorkspaceObservationLifecycleHandle? = lifecycleHandleProvider(),
        subscriptionDenyReason: WorkspaceSubscriptionAuthDenyReason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
    ): Boolean = revokeOwnerPrincipal(
        owner = ProjectionOwner(tenantId = tenantId, ownerUserId = userId),
        lifecycleHandle = lifecycleHandle,
        subscriptionDenyReason = subscriptionDenyReason,
    )

    /**
     * Revokes EVERY personal workspace principal belonging to [tenantId] (e.g. tenant deletion):
     * revokes all subscriptions and creation proofs in [tenantId], then tears down every shared
     * observer in [tenantId] via [WorkspaceObservationLifecycleHandle.revokeTenant].
     */
    suspend fun revokeTenantPrincipal(
        tenantId: TenantId,
        lifecycleHandle: WorkspaceObservationLifecycleHandle? = lifecycleHandleProvider(),
        subscriptionDenyReason: WorkspaceSubscriptionAuthDenyReason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
    ): Int {
        revokeMatchingSubscriptions(subscriptionDenyReason) { it.owner.tenantId == tenantId }
        invalidateCreationProofs { it.owner.tenantId == tenantId }
        return lifecycleHandle?.revokeTenant(tenantId) ?: 0
    }

    // =========================================================================
    // Authoritative Re-Verification Entry Points (for monitorCloudCredentialRevocations)
    // =========================================================================

    /**
     * Authoritatively re-verifies every active subscription belonging to [userId] (explicit hook
     * compatible with `monitorCloudCredentialRevocations`'s `reverifyUser: suspend (UserId) -> Unit`).
     *
     * - If the principal `(tenant, user)` is missing or deleting in primary PG: triggers whole-owner
     *   revocation ([revokeOwnerPrincipal]), tearing down the shared observer and all its streams.
     * - If only a specific credential expired/revoked or a role-stale session failed while the
     *   principal remains alive: revokes strictly those affected subscriptions without tearing down
     *   unaffected sibling sessions or the shared observer.
     */
    suspend fun reverifyUserSubscriptions(
        userId: UserId,
        lifecycleHandle: WorkspaceObservationLifecycleHandle? = lifecycleHandleProvider(),
    ): WorkspaceAuthReverifyReport = reverifyMatchingSubscriptions(
        lifecycleHandle = lifecycleHandle,
    ) { admission -> admission.owner.ownerUserId == userId }

    /**
     * Authoritatively re-verifies active subscriptions matching [scope] (explicit hook compatible
     * with `monitorCloudCredentialRevocations`'s `reverifySubscriptions: suspend (AuthRevocationScope) -> Unit`).
     */
    suspend fun reverifyActiveSubscriptions(
        scope: AuthRevocationScope = AuthRevocationScope.All,
        lifecycleHandle: WorkspaceObservationLifecycleHandle? = lifecycleHandleProvider(),
    ): WorkspaceAuthReverifyReport = reverifyMatchingSubscriptions(
        lifecycleHandle = lifecycleHandle,
    ) { admission ->
        when (scope) {
            AuthRevocationScope.All -> true
            AuthRevocationScope.AgentCli -> admission.credential.key is BusinessCredentialKey.AgentCli
        }
    }

    /** Marks active subscriptions matching [owner] dirty so their next outbound frame forces immediate re-verification. */
    fun markOwnerOutboundReverifyRequired(owner: ProjectionOwner): Int = synchronized(stateLock) {
        var marked = 0
        for (admission in activeSubscriptions.values) {
            if (admission.owner == owner && !admission.isRevoked) {
                admission.markReverifyDirty()
                marked += 1
            }
        }
        marked
    }

    internal suspend fun verifyBeforeOutboundFrame(
        admission: ActiveSubscriptionAdmission,
        hasCommittedFirstBusinessFrame: Boolean,
    ) {
        currentCoroutineContext().ensureActive()
        admission.revocationReasonOrNull()?.let { denyReason ->
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = denyReason,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = denyReason == WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
            )
        }
        val lease = admission.lease
        if (lease != null) {
            val leaseDeny = checkLeaseActiveOrDenyReason(lease)
            if (leaseDeny != null) {
                admission.revokeLocally(leaseDeny)
                throw WorkspaceOutboundAuthorizationLostException(
                    owner = admission.owner,
                    reason = leaseDeny,
                    hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                    wholePrincipalUnavailable = false,
                )
            }
        }
        val now = clock.now()
        if (isCredentialExpiredAt(admission.credential, now)) {
            admission.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Revoked)
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Revoked,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = false,
            )
        }
        if (!admission.needsAuthoritativeReverify(now, outboundReverifyInterval)) {
            return
        }
        val freshPrincipal = principalReader.readActivePrincipal(admission.owner)
        if (freshPrincipal == null) {
            revokeOwnerPrincipal(
                owner = admission.owner,
                subscriptionDenyReason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
            )
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = true,
            )
        }
        if (freshPrincipal != admission.identity.user) {
            revokeMatchingSubscriptions(WorkspaceSubscriptionAuthDenyReason.Revoked) {
                it.owner == admission.owner && it.identity.user != freshPrincipal
            }
            admission.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Revoked)
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Revoked,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = false,
            )
        }
        if (!isSelfPersonalScopeAuthorized(freshPrincipal)) {
            admission.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Forbidden)
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = false,
            )
        }
        val credentialDeny = verifyCredentialLiveOrDenyReason(admission.credential)
        if (credentialDeny != null) {
            admission.revokeLocally(credentialDeny)
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = credentialDeny,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = false,
            )
        }
        if (admission.isRevoked) {
            val reason = admission.revocationReasonOrNull() ?: WorkspaceSubscriptionAuthDenyReason.Revoked
            throw WorkspaceOutboundAuthorizationLostException(
                owner = admission.owner,
                reason = reason,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                wholePrincipalUnavailable = reason == WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
            )
        }
        admission.recordOutboundVerified(clock.now())
    }

    private suspend fun resolveAuthorizedOwnerForObserverCreation(owner: ProjectionOwner): UserContext? {
        currentCoroutineContext().ensureActive()
        val candidates = snapshotActiveAdmissionsForOwner(owner)
        if (candidates.isEmpty()) {
            // Fail closed: never self-authorize an observer from an owner ID alone.
            return null
        }
        val freshPrincipal = principalReader.readActivePrincipal(owner)
        if (freshPrincipal == null) {
            revokeMatchingSubscriptions(WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable) {
                it.owner == owner
            }
            return null
        }
        if (freshPrincipal.tenantId != owner.tenantId || freshPrincipal.userId != owner.ownerUserId) {
            return null
        }
        if (!isSelfPersonalScopeAuthorized(freshPrincipal)) {
            return null
        }
        val hasLiveVerifiedSubscriber = verifyAtLeastOneActiveSubscriberForOwner(
            candidates = candidates,
            freshPrincipal = freshPrincipal,
        )
        if (!hasLiveVerifiedSubscriber) {
            return null
        }
        val creationJob = currentCoroutineContext()[Job] ?: return null
        val proof = ObserverCreationProof(
            owner = owner,
            verifiedPrincipal = freshPrincipal,
            creationJob = creationJob,
        )
        synchronized(stateLock) {
            creationProofsByJob[creationJob] = proof
        }
        creationJob.invokeOnCompletion {
            synchronized(stateLock) {
                creationProofsByJob.remove(creationJob, proof)
            }
        }
        return freshPrincipal
    }

    private suspend fun verifyPersonalWorkspaceCallerInternal(caller: UserContext): WorkspaceSubscriptionAuthResult {
        currentCoroutineContext().ensureActive()
        if (!isSelfPersonalScopeAuthorized(caller)) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val subscriberContext = currentCoroutineContext()[WorkspaceAuthenticatedCallerContext]
        if (subscriberContext != null) {
            val admission = subscriberContext.admission
            val registered = synchronized(stateLock) {
                activeSubscriptions[admission.subscriptionId] === admission
            }
            if (!registered || admission.isRevoked) {
                return WorkspaceSubscriptionAuthResult.Denied(
                    admission.revocationReasonOrNull() ?: WorkspaceSubscriptionAuthDenyReason.Revoked,
                )
            }
            if (admission.identity.user != caller ||
                admission.owner.tenantId != caller.tenantId ||
                admission.owner.ownerUserId != caller.userId
            ) {
                return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
            }
            val auth = verifyIdentityAuthoritatively(
                identity = admission.identity,
                lease = admission.lease,
            )
            if (auth is WorkspaceSubscriptionAuthResult.Authorized) {
                admission.recordAdmissionVerified(clock.now())
            } else if (auth is WorkspaceSubscriptionAuthResult.Denied) {
                admission.revokeLocally(auth.reason)
            }
            return auth
        }

        val currentJob = currentCoroutineContext()[Job]
            ?: return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        val proof = synchronized(stateLock) {
            val existing = creationProofsByJob[currentJob]
            if (existing != null) {
                creationProofsByJob.remove(currentJob, existing)
            }
            existing
        } ?: return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)

        val callerOwner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (proof.owner != callerOwner || proof.verifiedPrincipal != caller) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val candidates = snapshotActiveAdmissionsForOwner(proof.owner)
        if (candidates.isEmpty()) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        }
        val freshPrincipal = principalReader.readActivePrincipal(proof.owner)
            ?: return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable)
        if (freshPrincipal != caller) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        }
        if (!isSelfPersonalScopeAuthorized(freshPrincipal)) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Forbidden)
        }
        val stillHasLiveSubscriber = verifyAtLeastOneActiveSubscriberForOwner(
            candidates = candidates,
            freshPrincipal = freshPrincipal,
        )
        if (!stillHasLiveSubscriber) {
            return WorkspaceSubscriptionAuthResult.Denied(WorkspaceSubscriptionAuthDenyReason.Revoked)
        }
        return WorkspaceSubscriptionAuthResult.Authorized(freshPrincipal)
    }

    private suspend fun verifyAtLeastOneActiveSubscriberForOwner(
        candidates: List<ActiveSubscriptionAdmission>,
        freshPrincipal: UserContext,
    ): Boolean {
        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            if (candidate.isRevoked) continue
            if (!isPersonalWorkspaceBusinessCaller(candidate.identity.caller)) {
                candidate.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Forbidden)
                continue
            }
            if (candidate.identity.user != freshPrincipal) {
                candidate.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Revoked)
                continue
            }
            val lease = candidate.lease
            if (lease != null) {
                val leaseDeny = checkLeaseActiveOrDenyReason(lease)
                if (leaseDeny != null) {
                    candidate.revokeLocally(leaseDeny)
                    continue
                }
            }
            val credentialDeny = verifyCredentialLiveOrDenyReason(candidate.credential)
            if (credentialDeny != null) {
                candidate.revokeLocally(credentialDeny)
                continue
            }
            if (!candidate.isRevoked) {
                candidate.recordAdmissionVerified(clock.now())
                return true
            }
        }
        return false
    }

    private suspend fun reverifyMatchingSubscriptions(
        lifecycleHandle: WorkspaceObservationLifecycleHandle?,
        matches: (ActiveSubscriptionAdmission) -> Boolean,
    ): WorkspaceAuthReverifyReport {
        currentCoroutineContext().ensureActive()
        val snapshot = synchronized(stateLock) {
            activeSubscriptions.values.filter { !it.isRevoked && matches(it) }
        }
        if (snapshot.isEmpty()) {
            return WorkspaceAuthReverifyReport(
                checkedSubscriptions = 0,
                revokedSubscriptions = 0,
                revokedOwners = emptySet(),
            )
        }
        val byOwner = LinkedHashMap<ProjectionOwner, MutableList<ActiveSubscriptionAdmission>>()
        for (admission in snapshot) {
            admission.markReverifyDirty()
            byOwner.getOrPut(admission.owner) { mutableListOf() }.add(admission)
        }
        var checked = 0
        var revokedSubs = 0
        val revokedOwners = LinkedHashSet<ProjectionOwner>()
        for ((owner, admissions) in byOwner) {
            currentCoroutineContext().ensureActive()
            val freshPrincipal = principalReader.readActivePrincipal(owner)
            if (freshPrincipal == null) {
                checked += admissions.size
                for (admission in admissions) {
                    if (admission.revokeLocally(WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable)) {
                        revokedSubs += 1
                    }
                }
                revokeOwnerPrincipal(
                    owner = owner,
                    lifecycleHandle = lifecycleHandle,
                    subscriptionDenyReason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
                )
                revokedOwners.add(owner)
                continue
            }
            val selfPersonalAllowed = isSelfPersonalScopeAuthorized(freshPrincipal)
            for (admission in admissions) {
                currentCoroutineContext().ensureActive()
                checked += 1
                if (!selfPersonalAllowed || !isPersonalWorkspaceBusinessCaller(admission.identity.caller)) {
                    if (admission.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Forbidden)) {
                        revokedSubs += 1
                    }
                    continue
                }
                if (admission.identity.user != freshPrincipal) {
                    if (admission.revokeLocally(WorkspaceSubscriptionAuthDenyReason.Revoked)) {
                        revokedSubs += 1
                    }
                    continue
                }
                val leaseDeny = admission.lease?.let { checkLeaseActiveOrDenyReason(it) }
                if (leaseDeny != null) {
                    if (admission.revokeLocally(leaseDeny)) {
                        revokedSubs += 1
                    }
                    continue
                }
                val credentialDeny = verifyCredentialLiveOrDenyReason(admission.credential)
                if (credentialDeny != null) {
                    if (admission.revokeLocally(credentialDeny)) {
                        revokedSubs += 1
                    }
                    continue
                }
                admission.recordAdmissionVerified(clock.now())
            }
        }
        return WorkspaceAuthReverifyReport(
            checkedSubscriptions = checked,
            revokedSubscriptions = revokedSubs,
            revokedOwners = revokedOwners,
        )
    }

    private fun snapshotActiveAdmissionsForOwner(owner: ProjectionOwner): List<ActiveSubscriptionAdmission> =
        synchronized(stateLock) {
            activeSubscriptions.values.filter { it.owner == owner && !it.isRevoked }
        }

    private fun revokeMatchingSubscriptions(
        reason: WorkspaceSubscriptionAuthDenyReason,
        predicate: (ActiveSubscriptionAdmission) -> Boolean,
    ): Int {
        val targets = synchronized(stateLock) {
            activeSubscriptions.values.filter { !it.isRevoked && predicate(it) }
        }
        var count = 0
        for (admission in targets) {
            if (admission.revokeLocally(reason)) {
                count += 1
            }
        }
        return count
    }

    private fun invalidateCreationProofs(predicate: (ObserverCreationProof) -> Boolean) {
        synchronized(stateLock) {
            val iterator = creationProofsByJob.entries.iterator()
            while (iterator.hasNext()) {
                if (predicate(iterator.next().value)) {
                    iterator.remove()
                }
            }
        }
    }

    private suspend fun verifyCredentialLiveOrDenyReason(
        credential: BusinessCredential,
    ): WorkspaceSubscriptionAuthDenyReason? {
        if (isCredentialExpiredAt(credential, clock.now())) {
            return WorkspaceSubscriptionAuthDenyReason.Revoked
        }
        return try {
            if (credential.verify(afterOwnershipTransfer = false)) {
                null
            } else {
                WorkspaceSubscriptionAuthDenyReason.Revoked
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: AuthRejected) {
            when (rejected.reason) {
                AuthReason.FORBIDDEN -> WorkspaceSubscriptionAuthDenyReason.Forbidden
                else -> WorkspaceSubscriptionAuthDenyReason.Revoked
            }
        } catch (rejected: BusinessRejected) {
            when (rejected.code) {
                BusinessErrorCode.FORBIDDEN -> WorkspaceSubscriptionAuthDenyReason.Forbidden
                BusinessErrorCode.UNAUTHENTICATED -> WorkspaceSubscriptionAuthDenyReason.Revoked
                else -> throw rejected
            }
        }
    }

    private suspend fun checkLeaseActiveOrDenyReason(
        lease: CloudBusinessSubscriptions.Lease,
    ): WorkspaceSubscriptionAuthDenyReason? = try {
        lease.ensureActive()
        null
    } catch (stopped: BusinessSubscriptionStopped) {
        when (stopped.reason) {
            BusinessSubscriptionEnd.Revoked,
            BusinessSubscriptionEnd.Expired,
            -> WorkspaceSubscriptionAuthDenyReason.Revoked

            BusinessSubscriptionEnd.RecheckUnavailable,
            BusinessSubscriptionEnd.RecheckTimeout,
            BusinessSubscriptionEnd.Stopping,
            BusinessSubscriptionEnd.UpgradeRequired,
            -> throw BusinessRejected(stopped.reason.code, message = stopped.message, cause = stopped)
        }
    }

    private fun isCredentialExpiredAt(credential: BusinessCredential, now: Instant): Boolean =
        credential.expiresAt?.let { expiry -> now >= expiry } == true
}

/**
 * Outbound per-subscriber de-authorization barrier wrapping any [WorkspaceOutboundFrameSink] so
 * every outbound `Baseline` and `Delta` frame is gated by live credential + primary PG principal
 * verification BEFORE reaching the transport (§4.1–4.3, U14).
 */
internal class WorkspaceAuthorizingOutboundSink<E, A, F> internal constructor(
    private val admission: ActiveSubscriptionAdmission,
    private val delegate: WorkspaceOutboundFrameSink<E, A, F>,
    private val authorization: WorkspaceObservationAuthorization,
) : WorkspaceOutboundFrameSink<E, A, F> {
    private val stateLock = Any()
    private var committedFirstBusinessFrame: Boolean = false

    override suspend fun emit(frame: WorkspaceOutboundFrame<E, A, F>) {
        when (frame) {
            is WorkspaceOutboundFrame.Baseline,
            is WorkspaceOutboundFrame.Delta,
            -> {
                val committed = synchronized(stateLock) { committedFirstBusinessFrame }
                authorization.verifyBeforeOutboundFrame(
                    admission = admission,
                    hasCommittedFirstBusinessFrame = committed,
                )
                delegate.emit(frame)
                synchronized(stateLock) {
                    committedFirstBusinessFrame = true
                }
            }

            is WorkspaceOutboundFrame.ContinuityRevoked -> {
                delegate.emit(frame)
            }
        }
    }
}

internal class ActiveSubscriptionAdmission(
    val subscriptionId: Long,
    val owner: ProjectionOwner,
    val identity: CloudBusinessIdentity,
    val credential: BusinessCredential,
    val lease: CloudBusinessSubscriptions.Lease?,
    initialVerifiedAt: Instant,
) {
    private val lock = Any()
    private var handle: WorkspaceSubscriptionHandle? = null
    private var revoked: Boolean = false
    private var revokeReason: WorkspaceSubscriptionAuthDenyReason? = null
    private var lastVerifiedAt: Instant = initialVerifiedAt
    private var verifiedFirstOutbound: Boolean = false
    private var reverifyDirty: Boolean = false

    val isRevoked: Boolean
        get() = synchronized(lock) { revoked }

    fun revocationReasonOrNull(): WorkspaceSubscriptionAuthDenyReason? =
        synchronized(lock) { revokeReason }

    fun bindHandle(subscriptionHandle: WorkspaceSubscriptionHandle) {
        val shouldRevokeNow = synchronized(lock) {
            handle = subscriptionHandle
            revoked
        }
        if (shouldRevokeNow) {
            subscriptionHandle.revoke()
        }
    }

    fun clearHandleReference() {
        synchronized(lock) {
            handle = null
        }
    }

    fun markReverifyDirty() {
        synchronized(lock) {
            reverifyDirty = true
        }
    }

    fun needsAuthoritativeReverify(now: Instant, interval: Duration): Boolean = synchronized(lock) {
        !verifiedFirstOutbound || reverifyDirty || interval == Duration.ZERO || now >= lastVerifiedAt + interval
    }

    fun recordAdmissionVerified(at: Instant) {
        synchronized(lock) {
            reverifyDirty = false
            lastVerifiedAt = at
        }
    }

    fun recordOutboundVerified(at: Instant) {
        synchronized(lock) {
            verifiedFirstOutbound = true
            reverifyDirty = false
            lastVerifiedAt = at
        }
    }

    fun revokeLocally(reason: WorkspaceSubscriptionAuthDenyReason): Boolean {
        val targetHandle: WorkspaceSubscriptionHandle? = synchronized(lock) {
            if (revoked) return false
            revoked = true
            revokeReason = reason
            handle
        }
        targetHandle?.revoke()
        return true
    }
}

private class WorkspaceAuthenticatedCallerContext(
    val admission: ActiveSubscriptionAdmission,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceAuthenticatedCallerContext>
}

private data class ObserverCreationProof(
    val owner: ProjectionOwner,
    val verifiedPrincipal: UserContext,
    val creationJob: Job,
)

private fun isPersonalWorkspaceBusinessCaller(caller: BusinessCaller): Boolean = when (caller) {
    BusinessCaller.OperatorCookie,
    BusinessCaller.OperatorBearer,
    BusinessCaller.AgentCli,
    -> true

    BusinessCaller.EnvironmentAgent,
    BusinessCaller.Unauthenticated,
    -> false
}

private fun isSelfPersonalScopeAuthorized(user: UserContext): Boolean =
    reviewAgentAccess(user, AgentAction.Personal) == AgentScope.Self &&
        user.canAccessAgent(user, AgentAction.Personal)

private fun matchesBoundCoroutineCallerIfPresent(user: UserContext): Boolean {
    val bound = currentUserOrNull() ?: return true
    if (bound != user) return false
    val original = originalAgentCaller()
    if (original != user) return false
    return original.canAccessAgent(user, AgentAction.Personal)
}
