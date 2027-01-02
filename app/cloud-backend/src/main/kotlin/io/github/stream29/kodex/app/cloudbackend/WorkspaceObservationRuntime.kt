package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Mandatory authoritative owner principal-resolution port invoked inside
 * [workspaceOwnerObserverFactory] to load a fresh, active, non-deleting [UserContext] matching the
 * exact [ProjectionOwner] before creating a shared [WorkspaceOwnerObserver] (§4.1–4.3, U12).
 *
 * Implementations must resolve from the authoritative store (never from request-supplied owner
 * parameters and never from cached stale authorization). Returning `null` fails closed.
 */
internal fun interface WorkspaceOwnerCallerResolver {
    suspend fun resolveAuthorizedOwner(owner: ProjectionOwner): UserContext?
}

/** Fail-closed authorization exception thrown inside [workspaceOwnerObserverFactory] when owner verification fails. */
internal class WorkspaceOwnerPrincipalUnavailableException(
    val owner: ProjectionOwner,
    val reason: WorkspaceSubscriptionAuthDenyReason,
) : IllegalStateException("Owner $owner is not authorized for personal workspace observation: $reason")

/** Validated process-level configuration for [WorkspaceObservationRuntime] (§4.2–4.3). */
internal data class WorkspaceObservationRuntimeConfig(
    val replayBudgetConfig: WorkspaceReplayBudgetConfig = WorkspaceReplayBudgetConfig(),
    val ringConfig: OwnerReplayRingConfig = OwnerReplayRingConfig(),
    val registryConfig: WorkspaceOwnerRegistryConfig = WorkspaceOwnerRegistryConfig(),
    val bindOptions: WorkspaceOwnerUpstreamBindOptions = WorkspaceOwnerUpstreamBindOptions(),
    val downstreamBudget: WorkspaceDownstreamBudget = WorkspaceDownstreamBudget(),
    val baselineBudget: WorkspaceBaselineChunkBudget = WorkspaceBaselineChunkBudget(
        maxDownstreamQueueBytes = minOf(downstreamBudget.maxBytes, BusinessBudget.S.responseBytes),
        maxChunkEncodedBytes = minOf(
            minOf(downstreamBudget.maxBytes, BusinessBudget.S.responseBytes),
            DefaultWorkspaceBaselineMaxChunkEncodedBytes,
        ),
    ),
)

/**
 * Builds a [WorkspaceOwnerFactory] producing canonical [WorkspaceOwnerObserver] instances bound to
 * the API process's single [CloudApiProjectionRuntime] and registry-supplied [WorkspaceReplayBudget]
 * (§3.5, §4.1–4.3, U12).
 *
 * Re-resolves and re-authorizes the full [ProjectionOwner] freshly via mandatory [callerResolver],
 * `reviewAgentAccess(..., AgentAction.Personal) == AgentScope.Self`, and mandatory [authorizer]
 * before invoking [WorkspaceOwnerObserver.openOrThrow]. Never accepts self-reported owner fields,
 * never caches stale authorization, and never supplies fake U13/U14/resource-rebuild stubs.
 */
internal fun <A, F> workspaceOwnerObserverFactory(
    apiRuntime: CloudApiProjectionRuntime,
    callerResolver: WorkspaceOwnerCallerResolver,
    authorizer: WorkspaceSubscriptionAuthorizer,
    aggregateReader: PersonalDurableAggregateReader<A>,
    deltaEncoder: WorkspaceDeltaEncoder<A, F>,
    resourceCoverageRebuildHandler: WorkspaceResourceCoverageRebuildHandler,
    ringConfig: OwnerReplayRingConfig = OwnerReplayRingConfig(),
    bindOptions: WorkspaceOwnerUpstreamBindOptions = WorkspaceOwnerUpstreamBindOptions(),
    streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
    snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
    onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
): WorkspaceOwnerFactory<WorkspaceOwnerObserver<A, F>> = WorkspaceOwnerFactory { owner, replayBudget ->
    currentCoroutineContext().ensureActive()
    val resolvedCaller = callerResolver.resolveAuthorizedOwner(owner)
        ?: throw WorkspaceOwnerPrincipalUnavailableException(
            owner = owner,
            reason = WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
        )
    val resolvedOwner = ProjectionOwner(
        tenantId = resolvedCaller.tenantId,
        ownerUserId = resolvedCaller.userId,
    )
    check(resolvedOwner == owner) {
        "WorkspaceOwnerCallerResolver returned mismatched principal $resolvedOwner for owner $owner."
    }
    if (reviewAgentAccess(resolvedCaller, AgentAction.Personal) != AgentScope.Self) {
        throw WorkspaceOwnerPrincipalUnavailableException(
            owner = owner,
            reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
        )
    }
    val verifiedCaller = when (val auth = authorizer.verifyPersonalWorkspaceCaller(resolvedCaller)) {
        is WorkspaceSubscriptionAuthResult.Denied ->
            throw WorkspaceOwnerPrincipalUnavailableException(owner = owner, reason = auth.reason)
        is WorkspaceSubscriptionAuthResult.Authorized -> auth.caller
    }
    val verifiedOwner = ProjectionOwner(
        tenantId = verifiedCaller.tenantId,
        ownerUserId = verifiedCaller.userId,
    )
    check(verifiedOwner == owner) {
        "WorkspaceSubscriptionAuthorizer returned mismatched principal $verifiedOwner for owner $owner."
    }
    if (reviewAgentAccess(verifiedCaller, AgentAction.Personal) != AgentScope.Self) {
        throw WorkspaceOwnerPrincipalUnavailableException(
            owner = owner,
            reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
        )
    }
    WorkspaceOwnerObserver.openOrThrow(
        caller = verifiedCaller,
        runtime = apiRuntime,
        replayBudget = replayBudget,
        aggregateReader = aggregateReader,
        deltaEncoder = deltaEncoder,
        resourceCoverageRebuildHandler = resourceCoverageRebuildHandler,
        expectedOwner = owner,
        ringConfig = ringConfig,
        bindOptions = bindOptions,
        streamIdGenerator = streamIdGenerator,
        snapshotIdGenerator = snapshotIdGenerator,
        onResourcePrincipalUnavailable = onResourcePrincipalUnavailable,
    )
}

/**
 * Single per-API closeable U12 observation runtime composing one [WorkspaceReplayBudget], one
 * [WorkspaceOwnerRegistry] backed by [workspaceOwnerObserverFactory], and one
 * [WorkspaceSubscriptionService] over the host's [CloudApiProjectionRuntime] (§3.5, §4.1–4.3, U12).
 *
 * Invariants:
 * - Reuses the single process [WorkspaceReplayBudget] (32 MiB), single [WorkspaceOwnerRegistry]
 *   (object-identity reclamation, 5s no-listener linger, concurrent subscribe coalescing), and
 *   single [WorkspaceSubscriptionService] without creating any duplicate registry, budget, or ring.
 * - Requires real caller resolution ([callerResolver]), real authorization ([authorizer]), U13
 *   same-RR aggregation ([aggregateReader]), U14 delta/baseline encoders ([deltaEncoder],
 *   [baselineEncoder]), and orthogonal resource rebuild handling ([resourceCoverageRebuildHandler]).
 * - Derives target [ProjectionOwner] exclusively from verified authenticated [UserContext]; never
 *   accepts request-supplied owner fields, never caches stale authorization, and never defaults allow.
 * - Closing tears down only this U12 runtime ([WorkspaceOwnerRegistry.close], which closes every
 *   shared [WorkspaceOwnerObserver] and reclaims its ring/upstream registrations) without closing
 *   the host-owned borrowed [CloudApiProjectionRuntime].
 */
internal class WorkspaceObservationRuntime<A, E, F>(
    parentScope: CoroutineScope,
    apiRuntime: CloudApiProjectionRuntime,
    callerResolver: WorkspaceOwnerCallerResolver,
    authorizer: WorkspaceSubscriptionAuthorizer,
    aggregateReader: PersonalDurableAggregateReader<A>,
    deltaEncoder: WorkspaceDeltaEncoder<A, F>,
    baselineEncoder: WorkspaceBaselineFrameEncoder<E>,
    resourceCoverageRebuildHandler: WorkspaceResourceCoverageRebuildHandler,
    config: WorkspaceObservationRuntimeConfig = WorkspaceObservationRuntimeConfig(),
    replayBudget: WorkspaceReplayBudget = WorkspaceReplayBudget(config.replayBudgetConfig),
    private val isDraining: () -> Boolean = { false },
    streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
    snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
    onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
) : CoroutineCloseable {
    private val observerFactory: WorkspaceOwnerFactory<WorkspaceOwnerObserver<A, F>> =
        workspaceOwnerObserverFactory(
            apiRuntime = apiRuntime,
            callerResolver = callerResolver,
            authorizer = authorizer,
            aggregateReader = aggregateReader,
            deltaEncoder = deltaEncoder,
            resourceCoverageRebuildHandler = resourceCoverageRebuildHandler,
            ringConfig = config.ringConfig,
            bindOptions = config.bindOptions,
            streamIdGenerator = streamIdGenerator,
            snapshotIdGenerator = snapshotIdGenerator,
            onResourcePrincipalUnavailable = onResourcePrincipalUnavailable,
        )

    private val registry: WorkspaceOwnerRegistry<WorkspaceOwnerObserver<A, F>> =
        WorkspaceOwnerRegistry(
            parentScope = parentScope,
            factory = observerFactory,
            replayBudget = replayBudget,
            config = config.registryConfig,
            isDraining = isDraining,
        )

    private val subscriptions: WorkspaceSubscriptionService<A, E, F> =
        WorkspaceSubscriptionService(
            registry = registry,
            authorizer = authorizer,
            baselineEncoder = baselineEncoder,
            downstreamBudget = config.downstreamBudget,
            baselineBudget = config.baselineBudget,
        )

    val isClosed: Boolean
        get() = registry.isClosed

    /** Single shared per-API replay byte budget owned/bound to this runtime's [WorkspaceOwnerRegistry]. */
    val replayBudget: WorkspaceReplayBudget
        get() = registry.replayBudget

    /** Snapshot of currently registered active/lingering [ProjectionOwner]s on this API process. */
    fun activeOwners(): Set<ProjectionOwner> = registry.activeOwners()

    /** Read-only lookup of the active shared [WorkspaceOwnerObserver] for [owner], or `null`. */
    fun getActiveObserverOrNull(owner: ProjectionOwner): WorkspaceOwnerObserver<A, F>? =
        registry.getActiveOrNull(owner)

    /** Read-only slot diagnostics for [owner], or `null` when not currently registered. */
    fun slotSnapshotOrNull(owner: ProjectionOwner): WorkspaceOwnerSlotSnapshot? =
        registry.slotSnapshotOrNull(owner)

    /** Read-only diagnostics snapshot of registry occupancy and shared replay budget. */
    fun snapshot(): WorkspaceOwnerRegistrySnapshot = registry.snapshot()

    /** Read-only diagnostics snapshot of the single per-API [WorkspaceReplayBudget]. */
    fun replayBudgetSnapshot(): WorkspaceReplayBudgetSnapshot = registry.replayBudgetSnapshot()

    /**
     * Executes one full personal workspace subscription on the caller's cancellable coroutine
     * (suitable for G168 SSE routes, §4.1–4.3).
     *
     * @throws BackendStopping if this runtime is closed or draining.
     */
    suspend fun runSubscription(
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor = WorkspaceRequestedCursor.None,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)? = null,
    ): WorkspaceSubscriptionOutcome {
        currentCoroutineContext().ensureActive()
        if (isClosed || isDraining()) {
            throw BackendStopping()
        }
        return try {
            subscriptions.runSubscription(
                caller = caller,
                requestedCursor = requestedCursor,
                sink = sink,
                onHandleReady = onHandleReady,
            )
        } catch (denied: WorkspaceOwnerPrincipalUnavailableException) {
            WorkspaceSubscriptionOutcome.AuthorizationDenied(denied.reason)
        } catch (notEstablished: WorkspaceOwnerObserverNotEstablishedException) {
            if (notEstablished.outcome is JointInitialBaselineOutcome.PrincipalUnavailable) {
                WorkspaceSubscriptionOutcome.AuthorizationDenied(
                    WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
                )
            } else {
                throw notEstablished
            }
        }
    }

    /**
     * Admits caller/cursor, acquires the shared observer lease, and launches a scope-managed
     * single-subscriber delivery Job on [scope] (§4.1–4.3).
     *
     * @throws BackendStopping if this runtime is closed or draining.
     */
    suspend fun startSubscription(
        scope: CoroutineScope,
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor = WorkspaceRequestedCursor.None,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        name: String? = null,
        onComplete: ((WorkspaceSubscriptionOutcome) -> Unit)? = null,
    ): WorkspaceSubscriptionStartResult {
        currentCoroutineContext().ensureActive()
        if (isClosed || isDraining()) {
            throw BackendStopping()
        }
        return try {
            subscriptions.startSubscription(
                scope = scope,
                caller = caller,
                requestedCursor = requestedCursor,
                sink = sink,
                name = name,
                onComplete = onComplete,
            )
        } catch (denied: WorkspaceOwnerPrincipalUnavailableException) {
            WorkspaceSubscriptionStartResult.AuthorizationDenied(denied.reason)
        } catch (notEstablished: WorkspaceOwnerObserverNotEstablishedException) {
            if (notEstablished.outcome is JointInitialBaselineOutcome.PrincipalUnavailable) {
                WorkspaceSubscriptionStartResult.AuthorizationDenied(
                    WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
                )
            } else {
                throw notEstablished
            }
        }
    }

    /**
     * Immediately revokes and awaits teardown of the current shared observer slot for [owner] by
     * object identity (`===`), cancelling any creation/linger Job and closing its upstreams,
     * downstreams, and replay ring (§4.2).
     */
    suspend fun revokeOwner(owner: ProjectionOwner): Boolean = registry.revokeOwner(owner)

    /** Convenience revocation wrapper deriving exact [ProjectionOwner] from `(tenantId, userId)`. */
    suspend fun revokeUser(tenantId: TenantId, userId: UserId): Boolean =
        registry.revokeOwner(ProjectionOwner(tenantId = tenantId, ownerUserId = userId))

    /**
     * Permanently closes this U12 observation runtime, tearing down all active/lingering/creating
     * [WorkspaceOwnerObserver] instances and reclaiming all replay-ring bytes without closing the
     * borrowed host [CloudApiProjectionRuntime].
     */
    override suspend fun close() {
        registry.close()
    }
}
