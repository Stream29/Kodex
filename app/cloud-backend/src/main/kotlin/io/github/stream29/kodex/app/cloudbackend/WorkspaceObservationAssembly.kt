@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalAggregateReader
import io.github.stream29.kodex.agentsession.postgres.ResourceProjectionReader
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Production revocation and principal-deletion classifier for the single API-process G168
 * personal workspace observation stack (§2.6, §4.1–§4.5, U14).
 *
 * Strictly separates single-session / per-credential revocations (browser session logout, device
 * token revocation, AgentCli credential revocation, stale-role session while principal remains
 * alive) from whole-principal revocations (member deletion/deleting, tenant deletion/deleting):
 * - Per-session / per-credential hooks terminate strictly matching active subscriptions without
 *   disturbing sibling sessions or tearing down the shared `WorkspaceOwnerObserver`.
 * - Authoritative user/scope re-verification re-reads primary PostgreSQL (`users` joined with
 *   `tenants`, both `deleting_at IS NULL`, live `TenantRole`) and also sweeps idle zero-subscriber
 *   retained `WorkspaceOwnerObserver`s whose principal is confirmed missing or deleting.
 * - Never simulates credential sources, never treats a null role as valid, and never silently
 *   swallows `CancellationException`.
 */
internal class WorkspaceObservationRevocationBridge(
    private val scope: CoroutineScope,
    private val principalReader: WorkspaceAuthoritativePrincipalReader,
    val authorization: WorkspaceObservationAuthorization,
    private val lifecycleHandleProvider: () -> WorkspaceObservationLifecycleHandle?,
    private val isDraining: () -> Boolean,
) {
    /** Revokes strictly subscriptions bound to browser session [sessionId] (leaves siblings & observer alive). */
    fun onBrowserSessionRevoked(sessionId: String): Int =
        authorization.revokeBrowserSession(sessionId)

    /** Revokes strictly subscriptions bound to device token [tokenId] or browser sessions derived from it. */
    fun onDeviceTokenRevoked(tokenId: String): Int =
        authorization.revokeDeviceToken(tokenId)

    /** Revokes strictly subscriptions bound to any device token in [tokenIds]. */
    fun onDeviceTokensRevoked(tokenIds: Collection<String>): Int {
        var revoked = 0
        for (tokenId in tokenIds) {
            revoked += authorization.revokeDeviceToken(tokenId)
        }
        return revoked
    }

    /** Revokes strictly subscriptions bound to any AgentCli credential ID in [credentialIds]. */
    fun onAgentCliCredentialsRevoked(credentialIds: Set<String>): Int =
        authorization.revokeAgentCliCredentials(credentialIds)

    /**
     * Authoritatively re-verifies all subscriptions and retained observers for [userId] upon real
     * `user:<id>` / `remove:<id>` revocation notifications from `monitorCloudCredentialRevocations`.
     *
     * Alive principals with a revoked token or changed role revoke strictly affected subscriptions;
     * missing/deleting principals tear down both active subscriptions and retained shared observers.
     */
    suspend fun onUserReverifyRequested(userId: UserId): WorkspaceAuthReverifyReport {
        currentCoroutineContext().ensureActive()
        if (isDraining()) {
            return WorkspaceAuthReverifyReport(
                checkedSubscriptions = 0,
                revokedSubscriptions = 0,
                revokedOwners = emptySet(),
            )
        }
        val handle = lifecycleHandleProvider()
        val baseReport = authorization.reverifyUserSubscriptions(
            userId = userId,
            lifecycleHandle = handle,
        )
        val extraRevokedOwners = revokeUnavailableRetainedOwners(
            lifecycleHandle = handle,
            alreadyRevoked = baseReport.revokedOwners,
        ) { owner -> owner.ownerUserId == userId }
        return if (extraRevokedOwners.isEmpty()) {
            baseReport
        } else {
            baseReport.copy(revokedOwners = baseReport.revokedOwners + extraRevokedOwners)
        }
    }

    /**
     * Authoritatively re-verifies subscriptions (and, for [AuthRevocationScope.All], retained shared
     * observers) upon real `all` / `cli` / reconnect / periodic sweeps from
     * `monitorCloudCredentialRevocations`.
     */
    suspend fun onScopeReverifyRequested(scope: AuthRevocationScope): WorkspaceAuthReverifyReport {
        currentCoroutineContext().ensureActive()
        if (isDraining()) {
            return WorkspaceAuthReverifyReport(
                checkedSubscriptions = 0,
                revokedSubscriptions = 0,
                revokedOwners = emptySet(),
            )
        }
        val handle = lifecycleHandleProvider()
        val baseReport = authorization.reverifyActiveSubscriptions(
            scope = scope,
            lifecycleHandle = handle,
        )
        val extraRevokedOwners = if (scope == AuthRevocationScope.All) {
            revokeUnavailableRetainedOwners(
                lifecycleHandle = handle,
                alreadyRevoked = baseReport.revokedOwners,
            ) { true }
        } else {
            emptySet()
        }
        return if (extraRevokedOwners.isEmpty()) {
            baseReport
        } else {
            baseReport.copy(revokedOwners = baseReport.revokedOwners + extraRevokedOwners)
        }
    }

    /** Whole-principal revocation for a verified deleted/unavailable [owner]. */
    suspend fun onOwnerPrincipalDeleted(owner: ProjectionOwner): Boolean =
        authorization.revokeOwnerPrincipal(
            owner = owner,
            lifecycleHandle = lifecycleHandleProvider(),
        )

    /** Whole-principal revocation for a verified deleted user `(tenantId, userId)`. */
    suspend fun onUserPrincipalDeleted(tenantId: TenantId, userId: UserId): Boolean =
        authorization.revokeUserPrincipal(
            tenantId = tenantId,
            userId = userId,
            lifecycleHandle = lifecycleHandleProvider(),
        )

    /** Whole-tenant revocation for a verified deleted [tenantId]. */
    suspend fun onTenantDeleted(tenantId: TenantId): Int =
        authorization.revokeTenantPrincipal(
            tenantId = tenantId,
            lifecycleHandle = lifecycleHandleProvider(),
        )

    /**
     * Non-blocking callback plugged into [WorkspaceObservationHostDependencies.onResourcePrincipalUnavailable].
     *
     * Dispatches authoritative primary-PG classification onto [scope]:
     * - [ResourcePrincipalUnavailableReason.TenantUnavailable] re-checks primary PG and tears down
     *   the whole tenant when confirmed unavailable;
     * - [ResourcePrincipalUnavailableReason.OwnerUnavailableOrRoleDrifted] runs [onUserReverifyRequested]
     *   so role drift revokes strictly stale-role sessions while principal deletion tears down the
     *   whole owner observer.
     */
    fun onResourcePrincipalUnavailable(event: WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) {
        if (isDraining() || !scope.isActive) return
        scope.launch(CoroutineName("workspace-resource-principal-reverify")) {
            try {
                if (isDraining()) return@launch
                when (event.reason) {
                    ResourcePrincipalUnavailableReason.TenantUnavailable -> {
                        val fresh = principalReader.readActivePrincipal(event.owner)
                        if (fresh == null) {
                            authorization.revokeTenantPrincipal(
                                tenantId = event.owner.tenantId,
                                lifecycleHandle = lifecycleHandleProvider(),
                            )
                        } else {
                            onUserReverifyRequested(event.owner.ownerUserId)
                        }
                    }

                    ResourcePrincipalUnavailableReason.OwnerUnavailableOrRoleDrifted -> {
                        onUserReverifyRequested(event.owner.ownerUserId)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Failed to classify workspace principal unavailability for owner ${event.owner.ownerUserId.value} (${event.reason})."
                }
            }
        }
    }

    private suspend fun revokeUnavailableRetainedOwners(
        lifecycleHandle: WorkspaceObservationLifecycleHandle?,
        alreadyRevoked: Set<ProjectionOwner>,
        predicate: (ProjectionOwner) -> Boolean,
    ): Set<ProjectionOwner> {
        val handle = lifecycleHandle ?: return emptySet()
        val candidates = handle.activeOwners().filter { owner ->
            owner !in alreadyRevoked && predicate(owner)
        }
        if (candidates.isEmpty()) return emptySet()
        val revoked = LinkedHashSet<ProjectionOwner>()
        for (owner in candidates) {
            currentCoroutineContext().ensureActive()
            if (isDraining()) break
            val freshPrincipal = principalReader.readActivePrincipal(owner)
            if (freshPrincipal == null) {
                authorization.revokeOwnerPrincipal(
                    owner = owner,
                    lifecycleHandle = handle,
                )
                revoked.add(owner)
            }
        }
        return revoked
    }
}

/**
 * Concrete single-process API G168 workspace observation installation bound to one
 * [CloudBackendAssembly] (§2.6, §3.3, §4.1–§4.5, U14).
 *
 * Composes strictly real production components with zero unchecked casts, zero fake resource acks,
 * and zero simulated credential sources:
 * - U12 [hostBinding] (`WorkspaceWireObservationHostBinding`),
 * - U13 [PersonalAggregateReader.Default],
 * - U14 [authorization] (`WorkspaceObservationAuthorization`),
 * - U14 [resourceRebuilder] (`WorkspaceResourceCoverageRebuilder` via `anchoredRebuildHandler()`),
 * - U14 [WorkspaceFrameEncoding] (`baselineEncoder` & `deltaEncoder`),
 * - U14 [revocations] (`WorkspaceObservationRevocationBridge`),
 * - U14 [gateway] (`WorkspaceObservationGateway`, ready for direct route binding).
 */
internal class InstalledWorkspaceObservation(
    val hostBinding: WorkspaceWireObservationHostBinding,
    val authorization: WorkspaceObservationAuthorization,
    val resourceRebuilder: WorkspaceResourceCoverageRebuilder,
    val revocations: WorkspaceObservationRevocationBridge,
    val gateway: WorkspaceObservationGateway,
) : WorkspaceObservationLifecycleHandle {
    override val isClosed: Boolean
        get() = hostBinding.isClosed

    override fun activeOwners(): Set<ProjectionOwner> = hostBinding.activeOwners()

    override fun snapshot(): WorkspaceOwnerRegistrySnapshot = hostBinding.snapshot()

    override fun replayBudgetSnapshot(): WorkspaceReplayBudgetSnapshot = hostBinding.replayBudgetSnapshot()

    override suspend fun revokeOwner(owner: ProjectionOwner): Boolean =
        authorization.revokeOwnerPrincipal(owner = owner, lifecycleHandle = hostBinding)

    override suspend fun revokeUser(tenantId: TenantId, userId: UserId): Boolean =
        authorization.revokeUserPrincipal(
            tenantId = tenantId,
            userId = userId,
            lifecycleHandle = hostBinding,
        )

    override suspend fun revokeTenant(tenantId: TenantId): Int =
        authorization.revokeTenantPrincipal(tenantId = tenantId, lifecycleHandle = hostBinding)

    override suspend fun close() {
        hostBinding.close()
    }
}

/**
 * Installs the single API-process G168 [InstalledWorkspaceObservation] bundle onto [hostSlot] after
 * U11 [CloudApiProjectionRuntime] activation succeeds (§2.6, §3.3, §4.1–§4.5, U14).
 *
 * Enforces API-only execution, forbids duplicate installation in the same process via [hostSlot],
 * wires real U13 [PersonalAggregateReader], real [WorkspaceObservationAuthorization], real
 * [WorkspaceResourceCoverageRebuilder.anchoredRebuildHandler] (fail-closed when
 * [customRoleAuthority] is absent; never fake-acks `h_resource`), and real [WorkspaceFrameEncoding],
 * and rolls back cleanly inside [NonCancellable] on concurrent drain, cancellation, or failure.
 */
internal suspend fun installCloudWorkspaceObservation(
    hostSlot: WorkspaceObservationHostSlot,
    scope: CoroutineScope,
    database: PostgresDatabase,
    acpClientConfigService: AcpClientConfigService,
    isDraining: () -> Boolean,
    clock: Clock = Clock.System,
    runtimeConfig: WorkspaceObservationRuntimeConfig = WorkspaceObservationRuntimeConfig(),
    gatewayConfig: WorkspaceObservationGatewayConfig = WorkspaceObservationGatewayConfig(),
    resourceRebuildConfig: WorkspaceResourceRebuildConfig = WorkspaceResourceRebuildConfig(),
    aggregateReader: PersonalAggregateReader = PersonalAggregateReader.Default,
    customRoleAuthority: WorkspaceResourceCustomRoleAuthority? = null,
): InstalledWorkspaceObservation {
    currentCoroutineContext().ensureActive()
    if (isDraining() || hostSlot.isClosed) {
        throw BackendStopping()
    }
    val principalReader = PostgresWorkspaceAuthoritativePrincipalReader(database)
    val authorization = WorkspaceObservationAuthorization(
        principalReader = principalReader,
        lifecycleHandleProvider = { hostSlot.activeLifecycleHandle },
        clock = clock,
    )
    val revocations = WorkspaceObservationRevocationBridge(
        scope = scope,
        principalReader = principalReader,
        authorization = authorization,
        lifecycleHandleProvider = { hostSlot.activeLifecycleHandle },
        isDraining = isDraining,
    )
    val resourceRebuilder = WorkspaceResourceCoverageRebuilder(
        resourceReader = ResourceProjectionReader(
            database = database,
            dispatcher = database.ioDispatcher,
        ),
        callerResolver = authorization.callerResolver,
        authorizer = authorization.authorizer,
        acpResourceReader = acpClientConfigServiceResourceReader(acpClientConfigService),
        coverageSink = null,
        customRoleAuthority = customRoleAuthority,
        config = resourceRebuildConfig,
        isDraining = isDraining,
    )
    val dependencies = WorkspaceObservationHostDependencies(
        callerResolver = authorization.callerResolver,
        authorizer = authorization.authorizer,
        aggregateReader = aggregateReader,
        deltaEncoder = WorkspaceFrameEncoding.deltaEncoder,
        baselineEncoder = WorkspaceFrameEncoding.baselineEncoder,
        resourceCoverageRebuildHandler = resourceRebuilder.anchoredRebuildHandler(),
        config = runtimeConfig,
        onResourcePrincipalUnavailable = revocations::onResourcePrincipalUnavailable,
    )
    val hostBinding = hostSlot.install(dependencies)
    return try {
        if (isDraining() || hostSlot.isClosed || !currentCoroutineContext().isActive) {
            throw if (isDraining() || hostSlot.isClosed) {
                BackendStopping()
            } else {
                CancellationException("WorkspaceObservationGateway installation cancelled.")
            }
        }
        val gateway = WorkspaceObservationGateway(
            hostBinding = hostBinding,
            authorization = authorization,
            config = gatewayConfig,
        )
        InstalledWorkspaceObservation(
            hostBinding = hostBinding,
            authorization = authorization,
            resourceRebuilder = resourceRebuilder,
            revocations = revocations,
            gateway = gateway,
        )
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) {
                hostBinding.close()
            }
        } catch (closeFailure: Throwable) {
            if (closeFailure !== failure) {
                failure.addSuppressed(closeFailure)
            }
        }
        throw failure
    }
}

/**
 * Runs both [primary] and [secondary] authoritative re-verification actions, propagating
 * [CancellationException] immediately and aggregating any non-cancellation failures so neither
 * listener can silence the other.
 */
internal suspend fun runPairedAuthReverify(
    primary: suspend () -> Unit,
    secondary: suspend () -> Unit,
) {
    var primaryFailure: Throwable? = null
    try {
        primary()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        primaryFailure = failure
    }
    try {
        secondary()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        val existing = primaryFailure
        if (existing == null) {
            primaryFailure = failure
        } else if (existing !== failure) {
            existing.addSuppressed(failure)
        }
    }
    primaryFailure?.let { throw it }
}
