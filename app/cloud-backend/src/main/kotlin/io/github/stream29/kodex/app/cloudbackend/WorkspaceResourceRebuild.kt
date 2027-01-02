package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.AcpResourceInvalidation
import io.github.stream29.kodex.agentsession.postgres.ResourceCoverageRebuildSignal
import io.github.stream29.kodex.agentsession.postgres.ResourceProjectionReader
import io.github.stream29.kodex.agentsession.postgres.ResourceWatermarkReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceLaneBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.ResourceKind
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Default bounded maximum authorized ACP client configs accepted in one resource rebuild without truncation. */
internal const val DefaultMaxRebuiltAcpClientConfigs: Int = 512

/** Default bounded maximum active owners rebuilt per tenant-wide resource rebuild pass without truncation. */
internal const val DefaultMaxResourceRebuildOwnersPerTenant: Int = 256

/** Default bounded maximum watermark-stability attempts to prove completeness across a resource rebuild read. */
internal const val DefaultMaxResourceRebuildStabilityAttempts: Int = 3

/** Validated bounded configuration for [WorkspaceResourceCoverageRebuilder] (§2.6, §4.2, U14). */
internal data class WorkspaceResourceRebuildConfig(
    val maxAuthorizedAcpClientConfigs: Int = DefaultMaxRebuiltAcpClientConfigs,
    val maxOwnersPerTenantRebuild: Int = DefaultMaxResourceRebuildOwnersPerTenant,
    val maxStabilityAttempts: Int = DefaultMaxResourceRebuildStabilityAttempts,
) {
    init {
        require(maxAuthorizedAcpClientConfigs >= 1) {
            "WorkspaceResourceRebuildConfig.maxAuthorizedAcpClientConfigs must be >= 1, got $maxAuthorizedAcpClientConfigs."
        }
        require(maxOwnersPerTenantRebuild >= 1) {
            "WorkspaceResourceRebuildConfig.maxOwnersPerTenantRebuild must be >= 1, got $maxOwnersPerTenantRebuild."
        }
        require(maxStabilityAttempts >= 1) {
            "WorkspaceResourceRebuildConfig.maxStabilityAttempts must be >= 1, got $maxStabilityAttempts."
        }
    }
}

/**
 * Mandatory existing-permission ACP resource read port consumed by [WorkspaceResourceCoverageRebuilder]
 * (§2.6, §4.2, U14).
 *
 * Production hosts bind this directly to [acpClientConfigServiceResourceReader] over
 * [AcpClientConfigService.listClientConfigs], reusing existing entity ownership, visibility, and
 * read-only candidate projection rules without inventing parallel authorization logic.
 */
internal fun interface WorkspaceAuthorizedAcpResourceReader {
    suspend fun listAuthorizedAcpClientConfigs(caller: UserContext): List<AcpClientConfig>
}

/** Production adapter binding [WorkspaceAuthorizedAcpResourceReader] directly to [AcpClientConfigService]. */
internal fun acpClientConfigServiceResourceReader(
    service: AcpClientConfigService,
): WorkspaceAuthorizedAcpResourceReader = WorkspaceAuthorizedAcpResourceReader { caller ->
    service.listClientConfigs(caller)
}

/**
 * Optional authoritative custom-role coverage verifier required before allowing a rebuild under
 * [ProjectionResyncReason.JournalCorruption] (which [ResourceProjectionReader] also emits when
 * `RoleRef.Custom` visibility cannot be evaluated because `customRoleResolver == null`, §2.6).
 *
 * Never defaulted to allow: when absent (`null`), [WorkspaceResourceCoverageRebuilder] fails
 * closed on [ProjectionResyncReason.JournalCorruption] without advancing any `h_resource` ticket.
 */
internal fun interface WorkspaceResourceCustomRoleAuthority {
    suspend fun verifyCustomRoleCoverageAuthorized(
        caller: UserContext,
        signal: ResourceCoverageRebuildSignal,
    ): Boolean
}

/**
 * Authoritative rebuilt ACP resource coverage for one verified [ProjectionOwner] at [rebuiltWatermark]
 * (`h_resource` only, §2.6, §4.2, U14).
 *
 * Strictly orthogonal to personal 8-lane `H_agent`, personal replay offsets, and `ActiveSet`:
 * carries only verified authorized [acpClientConfigs], authoritative tenant resource [bounds], and
 * optional monotonic [AcpResourceInvalidation] (`currentWatermark > previousWatermark`).
 */
internal data class WorkspaceRebuiltResourceCoverage(
    val owner: ProjectionOwner,
    val caller: UserContext,
    val reason: ProjectionResyncReason,
    val bounds: ResourceLaneBounds,
    val previousWatermark: ResourceWatermark?,
    val rebuiltWatermark: ResourceWatermark,
    val acpClientConfigs: List<AcpClientConfig>,
    val invalidation: AcpResourceInvalidation?,
    val resourceKind: ResourceKind = ResourceKind.Acp,
    val mountIdentity: WorkspaceOwnerResourceMountIdentity? = null,
) {
    init {
        require(resourceKind == ResourceKind.Acp) {
            "WorkspaceRebuiltResourceCoverage supports only ResourceKind.Acp (got $resourceKind)."
        }
        require(owner.tenantId == caller.tenantId && owner.ownerUserId == caller.userId) {
            "WorkspaceRebuiltResourceCoverage caller ($caller) does not match owner ($owner)."
        }
        if (mountIdentity != null) {
            require(mountIdentity.owner == owner) {
                "WorkspaceRebuiltResourceCoverage mountIdentity.owner (${mountIdentity.owner}) != owner ($owner)."
            }
        }
        require(rebuiltWatermark == bounds.tail) {
            "WorkspaceRebuiltResourceCoverage.rebuiltWatermark (${rebuiltWatermark.position}) must equal bounds.tail (${bounds.tail.position})."
        }
        require(rebuiltWatermark >= bounds.retainedFrom) {
            "WorkspaceRebuiltResourceCoverage.rebuiltWatermark (${rebuiltWatermark.position}) < bounds.retainedFrom (${bounds.retainedFrom.position})."
        }
        if (previousWatermark != null) {
            require(rebuiltWatermark >= previousWatermark) {
                "WorkspaceRebuiltResourceCoverage.rebuiltWatermark (${rebuiltWatermark.position}) regressed behind previousWatermark (${previousWatermark.position})."
            }
        }
        if (invalidation != null) {
            require(invalidation.owner == owner) {
                "WorkspaceRebuiltResourceCoverage.invalidation.owner (${invalidation.owner}) != owner ($owner)."
            }
            require(invalidation.resourceKind == ResourceKind.Acp) {
                "WorkspaceRebuiltResourceCoverage.invalidation.resourceKind must be Acp (got ${invalidation.resourceKind})."
            }
            require(invalidation.currentWatermark == rebuiltWatermark) {
                "WorkspaceRebuiltResourceCoverage.invalidation.currentWatermark (${invalidation.currentWatermark.position}) != rebuiltWatermark (${rebuiltWatermark.position})."
            }
            if (previousWatermark != null) {
                require(invalidation.previousWatermark == previousWatermark) {
                    "WorkspaceRebuiltResourceCoverage.invalidation.previousWatermark (${invalidation.previousWatermark.position}) != previousWatermark (${previousWatermark.position})."
                }
            }
        }
        val seenIds = HashSet<String>(acpClientConfigs.size)
        for (config in acpClientConfigs) {
            require(isAuthorizedAcpConfigProjection(config, caller)) {
                "WorkspaceRebuiltResourceCoverage contains unauthorized or improperly projected ACP config '${config.id}' for $owner."
            }
            require(seenIds.add(config.id)) {
                "WorkspaceRebuiltResourceCoverage contains duplicate ACP config id '${config.id}'."
            }
        }
    }
}

/**
 * Mandatory downstream incorporation sink for a rebuilt authorized ACP resource coverage snapshot
 * (§2.6, §4.2, U14).
 *
 * Implementations must return `true` strictly after the rebuilt coverage (and any required G168
 * orthogonal [WorkspaceRebuiltResourceCoverage.invalidation]) has been genuinely incorporated;
 * returning `false` or throwing defers confirmation without advancing `h_resource` tickets and
 * without mutating personal 8-lane `H_agent`, personal replay offsets, or `ActiveSet`.
 */
internal fun interface WorkspaceRebuiltResourceCoverageSink {
    suspend fun incorporateRebuiltResourceCoverage(coverage: WorkspaceRebuiltResourceCoverage): Boolean
}

/**
 * Adapts an active owner's controlled [WorkspaceOwnerResourcePublishSlot] (e.g., obtained via
 * [WorkspaceOwnerObserver.resourcePublishSlotOrNull]) into a fail-closed
 * [WorkspaceRebuiltResourceCoverageSink] without exposing raw [WorkspaceOwnerJournal] internals or
 * mutating personal `H_agent` / `ActiveSet` (§2.6, §4.2, U14).
 *
 * - Returns `false` if the publish slot is absent, inactive, owner-mismatched, or mount-mismatched.
 * - Invokes optional [onCoverageCaptured] first; returns `false` if it defers.
 * - Publishes via [WorkspaceOwnerResourcePublishSlot.publishRebuiltResource] and returns `true`
 *   strictly on matching [WorkspaceResourcePublishResult.Published].
 */
internal fun publishSlotRebuildSink(
    resolvePublishSlot: (ProjectionOwner) -> WorkspaceOwnerResourcePublishSlot?,
    onCoverageCaptured: (suspend (WorkspaceRebuiltResourceCoverage) -> Boolean)? = null,
): WorkspaceRebuiltResourceCoverageSink = WorkspaceRebuiltResourceCoverageSink { coverage ->
    currentCoroutineContext().ensureActive()
    val slot = resolvePublishSlot(coverage.owner) ?: return@WorkspaceRebuiltResourceCoverageSink false
    if (!slot.isMountActive || slot.owner != coverage.owner) {
        return@WorkspaceRebuiltResourceCoverageSink false
    }
    val expectedMount = coverage.mountIdentity
    if (expectedMount != null && slot.mountIdentity != expectedMount) {
        return@WorkspaceRebuiltResourceCoverageSink false
    }
    if (onCoverageCaptured != null && !onCoverageCaptured(coverage)) {
        return@WorkspaceRebuiltResourceCoverageSink false
    }
    when (val result = slot.publishRebuiltResource(coverage.rebuiltWatermark, coverage.invalidation)) {
        is WorkspaceResourcePublishResult.Published ->
            result.owner == coverage.owner &&
                result.mountIdentity == slot.mountIdentity &&
                result.confirmedWatermark == coverage.rebuiltWatermark &&
                slot.isMountActive
        is WorkspaceResourcePublishResult.Rejected -> false
    }
}

/**
 * Adapts an active owner's canonical [WorkspaceOwnerJournal] via its controlled
 * [WorkspaceOwnerJournal.resourcePublishSlot] into a fail-closed [WorkspaceRebuiltResourceCoverageSink]
 * without touching personal `H_agent`, personal baselines, or `ActiveSet` (§2.6, §4.2).
 */
internal fun journalAcpInvalidationRebuildSink(
    resolveJournal: (ProjectionOwner) -> WorkspaceOwnerJournal<*, *>?,
    onCoverageCaptured: (suspend (WorkspaceRebuiltResourceCoverage) -> Boolean)? = null,
): WorkspaceRebuiltResourceCoverageSink = publishSlotRebuildSink(
    resolvePublishSlot = { owner -> resolveJournal(owner)?.takeIf { it.isResourceMountActive }?.resourcePublishSlot },
    onCoverageCaptured = onCoverageCaptured,
)

/**
 * Fail-closed per-owner outcome of rebuilding G168 independent ACP resource coverage (`h_resource`
 * only, §2.6, §4.2, U14).
 *
 * Only [Rebuilt] permits confirming `WorkspaceResourceCoverageRebuildHandler` (`true`) or advancing
 * `ResourceProjectionCursor` via `ResourceProjectionReader`; every non-[Rebuilt] variant preserves
 * the rebuild obligation without advancing any ticket.
 */
internal sealed interface WorkspaceResourceRebuildOutcome {
    /** Authorized ACP resource coverage was proven complete at [coverage.rebuiltWatermark] and incorporated. */
    data class Rebuilt(
        val coverage: WorkspaceRebuiltResourceCoverage,
    ) : WorkspaceResourceRebuildOutcome

    /** Signal tenant did not match the target owner's tenant (cross-tenant boundary violation). */
    data class CrossTenantRejected(
        val owner: ProjectionOwner,
        val signalTenantId: TenantId,
    ) : WorkspaceResourceRebuildOutcome

    /** Caller failed self-only personal workspace authorization or identity matching. */
    data class Unauthorized(
        val owner: ProjectionOwner,
        val reason: WorkspaceSubscriptionAuthDenyReason,
    ) : WorkspaceResourceRebuildOutcome

    /** Owner user or tenant is missing, deleting (`deleting_at IS NOT NULL`), or role-drifted. */
    data class PrincipalUnavailable(
        val owner: ProjectionOwner,
    ) : WorkspaceResourceRebuildOutcome

    /** Tenant resource lane row could not be verified healthy in primary RR RO. */
    data class LaneRebuildUnavailable(
        val owner: ProjectionOwner,
        val reason: ProjectionResyncReason,
    ) : WorkspaceResourceRebuildOutcome

    /** Authorized ACP resource set exceeded [maxAllowed] without truncation. */
    data class BudgetExceeded(
        val owner: ProjectionOwner,
        val observedCount: Int,
        val maxAllowed: Int,
    ) : WorkspaceResourceRebuildOutcome

    /** One or more returned ACP configs violated existing entity ownership/visibility/readOnly rules. */
    data class AuthorizationViolation(
        val owner: ProjectionOwner,
        val configId: String,
    ) : WorkspaceResourceRebuildOutcome

    /**
     * Could not prove an atomic, complete resource snapshot covering [observedTail] without concurrent
     * resource mutations within the bounded retry budget (or behind required signal bounds).
     */
    data class CompletenessUnproven(
        val owner: ProjectionOwner,
        val previousTail: ResourceWatermark,
        val observedTail: ResourceWatermark,
    ) : WorkspaceResourceRebuildOutcome

    /** Observed tenant resource watermark regressed behind an earlier confirmed watermark. */
    data class WatermarkRegressed(
        val owner: ProjectionOwner,
        val confirmedWatermark: ResourceWatermark,
        val observedWatermark: ResourceWatermark,
    ) : WorkspaceResourceRebuildOutcome

    /** Downstream coverage sink deferred incorporation or owner was revoked concurrently; zero fake ack. */
    data class IncorporationDeferred(
        val owner: ProjectionOwner,
        val rebuiltWatermark: ResourceWatermark,
    ) : WorkspaceResourceRebuildOutcome

    /** Mounted observer/journal instance was revoked, closed, or superseded across a rebind race. */
    data class MountRevokedOrSuperseded(
        val owner: ProjectionOwner,
        val mountIdentity: WorkspaceOwnerResourceMountIdentity,
    ) : WorkspaceResourceRebuildOutcome

    /** Mounted observer caller's role drifted from freshly verified authority; fail closed until rebind. */
    data class PrincipalRoleDrifted(
        val owner: ProjectionOwner,
        val mountedRole: TenantRole,
        val verifiedRole: TenantRole,
    ) : WorkspaceResourceRebuildOutcome

    /**
     * `JournalCorruption` rebuild cannot be proven authorized without an active custom-role authority
     * source (never relaxing missing `RoleRef.Custom` resolution to allow, §2.6).
     */
    data class CustomRoleOrCorruptionUnresolved(
        val owner: ProjectionOwner,
        val reason: ProjectionResyncReason,
    ) : WorkspaceResourceRebuildOutcome

    /** Controlled [WorkspaceOwnerResourcePublishSlot] rejected publication; ticket must not advance. */
    data class PublishRejected(
        val owner: ProjectionOwner,
        val mountIdentity: WorkspaceOwnerResourceMountIdentity,
        val reason: WorkspaceResourcePublishRejectReason,
    ) : WorkspaceResourceRebuildOutcome
}

/**
 * Independent G168 tenant resource coverage rebuilder (`h_resource` and `ResourceKind.Acp` only,
 * §2.6, §3.3, §4.1–§4.5, U14).
 *
 * Invariants:
 * - Strictly orthogonal to personal 8-lane `H_agent`, personal replay offsets, and `ActiveSet`:
 *   never reads, advances, blocks, or resyncs personal Agent projection state.
 * - Reuses existing principal resolution ([WorkspaceOwnerCallerResolver]), personal workspace
 *   authorization ([WorkspaceSubscriptionAuthorizer], `reviewAgentAccess(..., AgentAction.Personal)`),
 *   primary RR RO tenant/user/role & watermark verification ([ResourceProjectionReader.readWatermark]),
 *   and existing entity-level ACP visibility/writability gates ([WorkspaceAuthorizedAcpResourceReader],
 *   [ResourceOwner.isVisibleTo], [ResourceOwner.canWriteBy]) without inventing new authorization.
 * - Brackets each rebuild read with pre- and post-read primary RR RO resource watermarks so a
 *   rebuilt resource coverage is confirmed ONLY when completeness at a stable `h_resource` covering
 *   `signal.currentBounds` is proven; cross-tenant signals, revoked/unavailable principals,
 *   unauthorized configs, budget overflows, concurrent mutations exceeding bounded retries, watermark
 *   regressions, and deferred sink incorporation all fail closed without advancing any ticket.
 */
internal class WorkspaceResourceCoverageRebuilder(
    private val resourceReader: ResourceProjectionReader,
    private val callerResolver: WorkspaceOwnerCallerResolver,
    private val authorizer: WorkspaceSubscriptionAuthorizer,
    private val acpResourceReader: WorkspaceAuthorizedAcpResourceReader,
    private val coverageSink: WorkspaceRebuiltResourceCoverageSink? = null,
    private val customRoleAuthority: WorkspaceResourceCustomRoleAuthority? = null,
    private val config: WorkspaceResourceRebuildConfig = WorkspaceResourceRebuildConfig(),
    private val isDraining: () -> Boolean = { false },
) {
    private class OwnerRebuildSlot {
        val mutex = Mutex()
        var confirmedWatermark: ResourceWatermark? = null
    }

    private val slotsLock = Any()
    private val ownerSlots = HashMap<ProjectionOwner, OwnerRebuildSlot>()
    private val mountSlots = HashMap<WorkspaceOwnerResourceMountIdentity, OwnerRebuildSlot>()
    private val tenantMutexes = HashMap<TenantId, Mutex>()

    /**
     * Principal- and mount-anchored rebuild entry bound strictly to one mounted
     * [WorkspaceOwnerObserver] / [WorkspaceOwnerJournal] instance via [context] (§2.6, §4.2, U14).
     *
     * Interlocks mount liveness, mounted caller identity/role, fresh principal & RR RO watermark
     * verification, bounded ACP entity permission verification, custom-role fail-closed guard, and
     * controlled publication through [context.publishSlot] without acquiring observer teardown locks
     * or touching personal `H_agent` / `ActiveSet`.
     */
    suspend fun rebuildForAnchoredMount(
        context: WorkspaceOwnerResourceRebuildContext,
        signal: ResourceCoverageRebuildSignal,
        onCoverageCaptured: (suspend (WorkspaceRebuiltResourceCoverage) -> Boolean)? = null,
    ): WorkspaceResourceRebuildOutcome {
        currentCoroutineContext().ensureActive()
        if (isDraining()) throw BackendStopping()
        val owner = context.owner
        val mountIdentity = context.mountIdentity
        val signalTenantId = signal.scope.tenantId
        if (signalTenantId != owner.tenantId) {
            return WorkspaceResourceRebuildOutcome.CrossTenantRejected(
                owner = owner,
                signalTenantId = signalTenantId,
            )
        }
        if (!context.isMountActive ||
            context.publishSlot.owner != owner ||
            context.publishSlot.mountIdentity != mountIdentity
        ) {
            forgetMount(mountIdentity)
            return WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                owner = owner,
                mountIdentity = mountIdentity,
            )
        }
        val slot = mountSlotFor(mountIdentity)
        return slot.mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isDraining()) throw BackendStopping()
            if (!context.isMountActive || !isCurrentMountSlot(mountIdentity, slot)) {
                forgetMount(mountIdentity)
                return@withLock WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                    owner = owner,
                    mountIdentity = mountIdentity,
                )
            }
            rebuildForOwnerLocked(
                owner = owner,
                slot = slot,
                signal = signal,
                anchoredContext = context,
                onAnchoredCoverageCaptured = onCoverageCaptured,
            )
        }
    }

    /**
     * Builds the primary principal- and mount-anchored [WorkspaceAnchoredResourceRebuildHandler]
     * directly pluggable into [WorkspaceObservationHostDependencies.resourceCoverageRebuildHandler]
     * without modifying outer U12 signatures (§2.6, §4.2, U14).
     *
     * Every [WorkspaceOwnerJournal.onRebuildResourceCoverage] call supplies its exact live
     * [WorkspaceOwnerResourceRebuildContext] (`owner`, `mountedCaller`, `mountIdentity`,
     * `publishSlot`). Unanchored calls without context fail closed (`false`).
     */
    fun anchoredRebuildHandler(
        onCoverageCaptured: (suspend (WorkspaceRebuiltResourceCoverage) -> Boolean)? = null,
    ): WorkspaceAnchoredResourceRebuildHandler =
        object : WorkspaceAnchoredResourceRebuildHandler {
            override suspend fun onRebuildResourceCoverage(
                context: WorkspaceOwnerResourceRebuildContext,
                signal: ResourceCoverageRebuildSignal,
            ): Boolean =
                rebuildForAnchoredMount(context, signal, onCoverageCaptured) is WorkspaceResourceRebuildOutcome.Rebuilt
        }

    /**
     * Rebuilds authorized ACP resource coverage for one [owner] against [signal], proving principal
     * validity, entity visibility, boundedness, watermark stability, and downstream confirmation
     * before recording the owner's independent `h_resource` progress.
     */
    suspend fun rebuildForOwner(
        owner: ProjectionOwner,
        signal: ResourceCoverageRebuildSignal,
    ): WorkspaceResourceRebuildOutcome {
        currentCoroutineContext().ensureActive()
        if (isDraining()) throw BackendStopping()
        val signalTenantId = signal.scope.tenantId
        if (signalTenantId != owner.tenantId) {
            return WorkspaceResourceRebuildOutcome.CrossTenantRejected(
                owner = owner,
                signalTenantId = signalTenantId,
            )
        }
        val slot = ownerSlotFor(owner)
        return slot.mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isDraining()) throw BackendStopping()
            if (!isCurrentOwnerSlot(owner, slot)) {
                return@withLock WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                    owner = owner,
                    rebuiltWatermark = signal.currentBounds?.tail ?: ResourceWatermark.Zero,
                )
            }
            rebuildForOwnerLocked(
                owner = owner,
                slot = slot,
                signal = signal,
                anchoredContext = null,
                onAnchoredCoverageCaptured = null,
            )
        }
    }

    /**
     * Adapts [rebuildForOwner] into a per-owner [WorkspaceResourceCoverageRebuildHandler] suitable
     * for direct binding on a single owner's [WorkspaceOwnerJournal].
     *
     * Returns `true` strictly on [WorkspaceResourceRebuildOutcome.Rebuilt]; returns `false` on any
     * boundary violation, deauthorization, unproven completeness, budget overflow, or deferred sink.
     */
    fun handlerForOwner(
        owner: ProjectionOwner,
    ): WorkspaceResourceCoverageRebuildHandler = WorkspaceResourceCoverageRebuildHandler { signal ->
        rebuildForOwner(owner, signal) is WorkspaceResourceRebuildOutcome.Rebuilt
    }

    /**
     * Adapts [rebuildForOwner] into the `onRebuildResourceCoverage` callback consumed by
     * [ResourceProjectionReader.pollForCaller] (`ResourceWatermark?`).
     *
     * Returns the confirmed rebuilt `ResourceWatermark` strictly on [WorkspaceResourceRebuildOutcome.Rebuilt];
     * returns `null` otherwise so `ResourceProjectionCursor` never advances unconfirmed.
     */
    fun callerPollRebuildCallback(
        owner: ProjectionOwner,
    ): suspend (ResourceCoverageRebuildSignal) -> ResourceWatermark? = { signal ->
        when (val outcome = rebuildForOwner(owner, signal)) {
            is WorkspaceResourceRebuildOutcome.Rebuilt -> outcome.coverage.rebuiltWatermark
            else -> null
        }
    }

    /**
     * Builds a host-shared [WorkspaceResourceCoverageRebuildHandler] directly pluggable into
     * [WorkspaceObservationHostDependencies.resourceCoverageRebuildHandler].
     *
     * Rebuilds every active subscribed owner in `signal.scope.tenantId` returned by
     * [activeOwnersForTenant] (strictly rejecting empty owner sets, cross-tenant owner leakage, and
     * tenant owner counts exceeding [WorkspaceResourceRebuildConfig.maxOwnersPerTenantRebuild]).
     * Returns `true` ONLY when every active owner in the tenant completes
     * [WorkspaceResourceRebuildOutcome.Rebuilt] covering `signal.currentBounds`.
     */
    fun hostRebuildHandler(
        activeOwnersForTenant: (TenantId) -> Set<ProjectionOwner>,
    ): WorkspaceResourceCoverageRebuildHandler = WorkspaceResourceCoverageRebuildHandler { signal ->
        rebuildActiveOwnersForTenant(signal, activeOwnersForTenant) != null
    }

    /**
     * Adapts tenant-wide active-owner rebuild into the `onRebuildResourceCoverage` callback
     * consumed by [ResourceProjectionReader.pollForTenant] (`ResourceWatermark?`).
     *
     * Returns the minimum proven rebuilt `ResourceWatermark` across all active owners in
     * `signal.scope.tenantId` ONLY when every owner succeeds and covers `signal.currentBounds`;
     * returns `null` otherwise so the tenant `ResourceProjectionCursor` never advances.
     */
    fun tenantPollRebuildCallback(
        activeOwnersForTenant: (TenantId) -> Set<ProjectionOwner>,
    ): suspend (ResourceCoverageRebuildSignal) -> ResourceWatermark? = { signal ->
        rebuildActiveOwnersForTenant(signal, activeOwnersForTenant)
    }

    /** Read-only inspection of the owner's last independently confirmed `h_resource` rebuild watermark. */
    fun confirmedResourceWatermark(owner: ProjectionOwner): ResourceWatermark? = synchronized(slotsLock) {
        ownerSlots[owner]?.confirmedWatermark
    }

    /** Read-only inspection of one mounted observer instance's confirmed `h_resource` rebuild watermark. */
    fun confirmedResourceWatermark(mountIdentity: WorkspaceOwnerResourceMountIdentity): ResourceWatermark? =
        synchronized(slotsLock) {
            mountSlots[mountIdentity]?.confirmedWatermark
        }

    /** Releases per-mount independent resource rebuild state by exact [mountIdentity]. */
    fun forgetMount(mountIdentity: WorkspaceOwnerResourceMountIdentity) {
        synchronized(slotsLock) {
            mountSlots.remove(mountIdentity)
        }
    }

    /** Releases per-owner independent resource rebuild state when an owner observer is revoked/closed. */
    fun forgetOwner(owner: ProjectionOwner) {
        synchronized(slotsLock) {
            ownerSlots.remove(owner)
            val mountIterator = mountSlots.entries.iterator()
            while (mountIterator.hasNext()) {
                if (mountIterator.next().key.owner == owner) {
                    mountIterator.remove()
                }
            }
        }
    }

    /** Releases all per-owner independent resource rebuild state for a revoked/deleted [tenantId]. */
    fun forgetTenant(tenantId: TenantId) {
        synchronized(slotsLock) {
            val iterator = ownerSlots.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().key.tenantId == tenantId) {
                    iterator.remove()
                }
            }
            val mountIterator = mountSlots.entries.iterator()
            while (mountIterator.hasNext()) {
                if (mountIterator.next().key.owner.tenantId == tenantId) {
                    mountIterator.remove()
                }
            }
            tenantMutexes.remove(tenantId)
        }
    }

    private suspend fun rebuildActiveOwnersForTenant(
        signal: ResourceCoverageRebuildSignal,
        activeOwnersForTenant: (TenantId) -> Set<ProjectionOwner>,
    ): ResourceWatermark? {
        currentCoroutineContext().ensureActive()
        if (isDraining()) throw BackendStopping()
        val tenantId = signal.scope.tenantId
        val signalBounds = signal.currentBounds
        val tenantMutex = tenantMutexFor(tenantId)
        return tenantMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isDraining()) throw BackendStopping()
            val owners = activeOwnersForTenant(tenantId)
            if (owners.isEmpty()) {
                return@withLock null
            }
            if (owners.size > config.maxOwnersPerTenantRebuild) {
                return@withLock null
            }
            for (owner in owners) {
                if (owner.tenantId != tenantId) {
                    return@withLock null
                }
            }
            val sortedOwners = owners.sortedBy { it.ownerUserId.value }
            var minConfirmedWatermark: ResourceWatermark? = null
            for (owner in sortedOwners) {
                val outcome = rebuildForOwner(owner, signal)
                if (outcome !is WorkspaceResourceRebuildOutcome.Rebuilt) {
                    return@withLock null
                }
                val rebuiltAt = outcome.coverage.rebuiltWatermark
                val currentMin = minConfirmedWatermark
                minConfirmedWatermark = if (currentMin == null || rebuiltAt < currentMin) rebuiltAt else currentMin
            }
            val confirmed = minConfirmedWatermark ?: return@withLock null
            if (signalBounds != null && (confirmed < signalBounds.retainedFrom || confirmed < signalBounds.tail)) {
                return@withLock null
            }
            confirmed
        }
    }

    private suspend fun rebuildForOwnerLocked(
        owner: ProjectionOwner,
        slot: OwnerRebuildSlot,
        signal: ResourceCoverageRebuildSignal,
        anchoredContext: WorkspaceOwnerResourceRebuildContext?,
        onAnchoredCoverageCaptured: (suspend (WorkspaceRebuiltResourceCoverage) -> Boolean)?,
    ): WorkspaceResourceRebuildOutcome {
        if (anchoredContext == null && coverageSink == null) {
            return WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                owner = owner,
                rebuiltWatermark = signal.currentBounds?.tail ?: ResourceWatermark.Zero,
            )
        }
        val resolvedCaller = callerResolver.resolveAuthorizedOwner(owner)
            ?: return WorkspaceResourceRebuildOutcome.PrincipalUnavailable(owner)
        if (resolvedCaller.tenantId != owner.tenantId || resolvedCaller.userId != owner.ownerUserId) {
            return WorkspaceResourceRebuildOutcome.Unauthorized(
                owner = owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
            )
        }
        if (!isPersonalScopeAuthorized(resolvedCaller)) {
            return WorkspaceResourceRebuildOutcome.Unauthorized(
                owner = owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
            )
        }
        val verifiedCaller = when (val auth = authorizer.verifyPersonalWorkspaceCaller(resolvedCaller)) {
            is WorkspaceSubscriptionAuthResult.Denied ->
                return WorkspaceResourceRebuildOutcome.Unauthorized(owner = owner, reason = auth.reason)
            is WorkspaceSubscriptionAuthResult.Authorized -> auth.caller
        }
        if (verifiedCaller.tenantId != owner.tenantId || verifiedCaller.userId != owner.ownerUserId) {
            return WorkspaceResourceRebuildOutcome.Unauthorized(
                owner = owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
            )
        }
        if (!isPersonalScopeAuthorized(verifiedCaller)) {
            return WorkspaceResourceRebuildOutcome.Unauthorized(
                owner = owner,
                reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
            )
        }
        val mountedCaller = anchoredContext?.mountedCaller
        if (mountedCaller != null) {
            if (mountedCaller.tenantId != verifiedCaller.tenantId || mountedCaller.userId != verifiedCaller.userId) {
                return WorkspaceResourceRebuildOutcome.Unauthorized(
                    owner = owner,
                    reason = WorkspaceSubscriptionAuthDenyReason.Forbidden,
                )
            }
            if (mountedCaller.role != verifiedCaller.role) {
                return WorkspaceResourceRebuildOutcome.PrincipalRoleDrifted(
                    owner = owner,
                    mountedRole = mountedCaller.role,
                    verifiedRole = verifiedCaller.role,
                )
            }
        }
        if (signal.reason == ProjectionResyncReason.JournalCorruption) {
            val authority = customRoleAuthority
                ?: return WorkspaceResourceRebuildOutcome.CustomRoleOrCorruptionUnresolved(
                    owner = owner,
                    reason = signal.reason,
                )
            if (!authority.verifyCustomRoleCoverageAuthorized(verifiedCaller, signal)) {
                return WorkspaceResourceRebuildOutcome.CustomRoleOrCorruptionUnresolved(
                    owner = owner,
                    reason = signal.reason,
                )
            }
        }

        val mountIdentity = anchoredContext?.mountIdentity
        val slotConfirmed = synchronized(slotsLock) {
            if (mountIdentity != null) {
                if (mountSlots[mountIdentity] === slot) slot.confirmedWatermark else null
            } else {
                if (ownerSlots[owner] === slot) slot.confirmedWatermark else null
            }
        }
        val publishedOnMount = anchoredContext?.publishSlot?.lastPublishedWatermark()
        if (slotConfirmed != null && publishedOnMount != null && publishedOnMount < slotConfirmed) {
            return WorkspaceResourceRebuildOutcome.WatermarkRegressed(
                owner = owner,
                confirmedWatermark = slotConfirmed,
                observedWatermark = publishedOnMount,
            )
        }
        val previousConfirmed = when {
            slotConfirmed == null -> publishedOnMount
            publishedOnMount == null -> slotConfirmed
            publishedOnMount > slotConfirmed -> publishedOnMount
            else -> slotConfirmed
        }
        val signalBounds = signal.currentBounds

        var stableBounds: ResourceLaneBounds? = null
        var verifiedConfigs: List<AcpClientConfig>? = null
        var lastPreTail: ResourceWatermark = ResourceWatermark.Zero
        var lastPostTail: ResourceWatermark = ResourceWatermark.Zero

        var attempt = 0
        while (attempt < config.maxStabilityAttempts) {
            attempt += 1
            currentCoroutineContext().ensureActive()
            if (isDraining()) throw BackendStopping()
            if (anchoredContext != null && !anchoredContext.isMountActive) {
                forgetMount(anchoredContext.mountIdentity)
                return WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                    owner = owner,
                    mountIdentity = anchoredContext.mountIdentity,
                )
            }

            val preRead = when (val read = resourceReader.readWatermark(verifiedCaller)) {
                is ResourceWatermarkReadResult.Ready -> read
                is ResourceWatermarkReadResult.TenantUnavailable ->
                    return WorkspaceResourceRebuildOutcome.PrincipalUnavailable(owner)
                is ResourceWatermarkReadResult.RebuildResourceCoverageRequired ->
                    return WorkspaceResourceRebuildOutcome.LaneRebuildUnavailable(owner = owner, reason = read.reason)
            }
            if (preRead.tenantId != owner.tenantId) {
                return WorkspaceResourceRebuildOutcome.CrossTenantRejected(
                    owner = owner,
                    signalTenantId = preRead.tenantId,
                )
            }
            if (previousConfirmed != null && preRead.watermark < previousConfirmed) {
                return WorkspaceResourceRebuildOutcome.WatermarkRegressed(
                    owner = owner,
                    confirmedWatermark = previousConfirmed,
                    observedWatermark = preRead.watermark,
                )
            }
            if (signalBounds != null &&
                (preRead.watermark < signalBounds.retainedFrom || preRead.watermark < signalBounds.tail)
            ) {
                return WorkspaceResourceRebuildOutcome.CompletenessUnproven(
                    owner = owner,
                    previousTail = signalBounds.tail,
                    observedTail = preRead.watermark,
                )
            }

            val rawConfigs = acpResourceReader.listAuthorizedAcpClientConfigs(verifiedCaller)
            if (rawConfigs.size > config.maxAuthorizedAcpClientConfigs) {
                return WorkspaceResourceRebuildOutcome.BudgetExceeded(
                    owner = owner,
                    observedCount = rawConfigs.size,
                    maxAllowed = config.maxAuthorizedAcpClientConfigs,
                )
            }
            val seenIds = HashSet<String>(rawConfigs.size)
            for (cfg in rawConfigs) {
                if (!isAuthorizedAcpConfigProjection(cfg, verifiedCaller) || !seenIds.add(cfg.id)) {
                    return WorkspaceResourceRebuildOutcome.AuthorizationViolation(
                        owner = owner,
                        configId = cfg.id,
                    )
                }
            }

            val postRead = when (val read = resourceReader.readWatermark(verifiedCaller)) {
                is ResourceWatermarkReadResult.Ready -> read
                is ResourceWatermarkReadResult.TenantUnavailable ->
                    return WorkspaceResourceRebuildOutcome.PrincipalUnavailable(owner)
                is ResourceWatermarkReadResult.RebuildResourceCoverageRequired ->
                    return WorkspaceResourceRebuildOutcome.LaneRebuildUnavailable(owner = owner, reason = read.reason)
            }
            if (postRead.tenantId != owner.tenantId) {
                return WorkspaceResourceRebuildOutcome.CrossTenantRejected(
                    owner = owner,
                    signalTenantId = postRead.tenantId,
                )
            }
            if (postRead.watermark < preRead.watermark) {
                return WorkspaceResourceRebuildOutcome.WatermarkRegressed(
                    owner = owner,
                    confirmedWatermark = preRead.watermark,
                    observedWatermark = postRead.watermark,
                )
            }
            lastPreTail = preRead.watermark
            lastPostTail = postRead.watermark
            if (postRead.watermark == preRead.watermark) {
                if (previousConfirmed != null && postRead.watermark < previousConfirmed) {
                    return WorkspaceResourceRebuildOutcome.WatermarkRegressed(
                        owner = owner,
                        confirmedWatermark = previousConfirmed,
                        observedWatermark = postRead.watermark,
                    )
                }
                if (signalBounds != null &&
                    (postRead.watermark < signalBounds.retainedFrom || postRead.watermark < signalBounds.tail)
                ) {
                    return WorkspaceResourceRebuildOutcome.CompletenessUnproven(
                        owner = owner,
                        previousTail = signalBounds.tail,
                        observedTail = postRead.watermark,
                    )
                }
                stableBounds = postRead.bounds
                verifiedConfigs = rawConfigs.sortedWith(AcpConfigDeterministicOrder)
                break
            }
        }

        val provenBounds = stableBounds
            ?: return WorkspaceResourceRebuildOutcome.CompletenessUnproven(
                owner = owner,
                previousTail = lastPreTail,
                observedTail = lastPostTail,
            )
        val provenConfigs = verifiedConfigs
            ?: return WorkspaceResourceRebuildOutcome.CompletenessUnproven(
                owner = owner,
                previousTail = lastPreTail,
                observedTail = lastPostTail,
            )

        val rebuiltWatermark = provenBounds.tail
        val invalidation = when {
            rebuiltWatermark == ResourceWatermark.Zero -> null
            previousConfirmed == null -> AcpResourceInvalidation(
                owner = owner,
                previousWatermark = ResourceWatermark.Zero,
                currentWatermark = rebuiltWatermark,
                resourceKind = ResourceKind.Acp,
            )
            rebuiltWatermark > previousConfirmed -> AcpResourceInvalidation(
                owner = owner,
                previousWatermark = previousConfirmed,
                currentWatermark = rebuiltWatermark,
                resourceKind = ResourceKind.Acp,
            )
            else -> null
        }

        if (anchoredContext != null) {
            if (!anchoredContext.isMountActive || !isCurrentMountSlot(anchoredContext.mountIdentity, slot)) {
                forgetMount(anchoredContext.mountIdentity)
                return WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                    owner = owner,
                    mountIdentity = anchoredContext.mountIdentity,
                )
            }
        } else if (!isCurrentOwnerSlot(owner, slot)) {
            return WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                owner = owner,
                rebuiltWatermark = rebuiltWatermark,
            )
        }

        val coverage = WorkspaceRebuiltResourceCoverage(
            owner = owner,
            caller = verifiedCaller,
            reason = signal.reason,
            bounds = provenBounds,
            previousWatermark = previousConfirmed,
            rebuiltWatermark = rebuiltWatermark,
            acpClientConfigs = provenConfigs,
            invalidation = invalidation,
            mountIdentity = mountIdentity,
        )
        if (anchoredContext != null) {
            if (onAnchoredCoverageCaptured != null && !onAnchoredCoverageCaptured(coverage)) {
                return WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                    owner = owner,
                    rebuiltWatermark = rebuiltWatermark,
                )
            }
            if (!anchoredContext.isMountActive || !isCurrentMountSlot(anchoredContext.mountIdentity, slot)) {
                forgetMount(anchoredContext.mountIdentity)
                return WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                    owner = owner,
                    mountIdentity = anchoredContext.mountIdentity,
                )
            }
            when (
                val published = anchoredContext.publishSlot.publishRebuiltResource(
                    rebuiltWatermark = rebuiltWatermark,
                    invalidation = invalidation,
                )
            ) {
                is WorkspaceResourcePublishResult.Rejected -> {
                    if (published.reason == WorkspaceResourcePublishRejectReason.MountInactiveOrRevoked ||
                        published.reason == WorkspaceResourcePublishRejectReason.JournalClosed
                    ) {
                        forgetMount(anchoredContext.mountIdentity)
                    }
                    return WorkspaceResourceRebuildOutcome.PublishRejected(
                        owner = owner,
                        mountIdentity = anchoredContext.mountIdentity,
                        reason = published.reason,
                    )
                }
                is WorkspaceResourcePublishResult.Published -> {
                    if (published.owner != owner ||
                        published.mountIdentity != anchoredContext.mountIdentity ||
                        published.confirmedWatermark != rebuiltWatermark ||
                        !anchoredContext.isMountActive
                    ) {
                        forgetMount(anchoredContext.mountIdentity)
                        return WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                            owner = owner,
                            mountIdentity = anchoredContext.mountIdentity,
                        )
                    }
                }
            }
        } else {
            val sink = coverageSink ?: return WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                owner = owner,
                rebuiltWatermark = rebuiltWatermark,
            )
            if (!sink.incorporateRebuiltResourceCoverage(coverage)) {
                return WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                    owner = owner,
                    rebuiltWatermark = rebuiltWatermark,
                )
            }
        }
        val committed = synchronized(slotsLock) {
            if (anchoredContext != null) {
                if (mountSlots[anchoredContext.mountIdentity] === slot && anchoredContext.isMountActive) {
                    slot.confirmedWatermark = rebuiltWatermark
                    true
                } else {
                    false
                }
            } else {
                if (ownerSlots[owner] === slot) {
                    slot.confirmedWatermark = rebuiltWatermark
                    true
                } else {
                    false
                }
            }
        }
        if (!committed) {
            return if (anchoredContext != null) {
                WorkspaceResourceRebuildOutcome.MountRevokedOrSuperseded(
                    owner = owner,
                    mountIdentity = anchoredContext.mountIdentity,
                )
            } else {
                WorkspaceResourceRebuildOutcome.IncorporationDeferred(
                    owner = owner,
                    rebuiltWatermark = rebuiltWatermark,
                )
            }
        }
        return WorkspaceResourceRebuildOutcome.Rebuilt(coverage = coverage)
    }

    private fun ownerSlotFor(owner: ProjectionOwner): OwnerRebuildSlot = synchronized(slotsLock) {
        ownerSlots.getOrPut(owner, ::OwnerRebuildSlot)
    }

    private fun isCurrentOwnerSlot(owner: ProjectionOwner, slot: OwnerRebuildSlot): Boolean = synchronized(slotsLock) {
        ownerSlots[owner] === slot
    }

    private fun mountSlotFor(mountIdentity: WorkspaceOwnerResourceMountIdentity): OwnerRebuildSlot =
        synchronized(slotsLock) {
            mountSlots.getOrPut(mountIdentity, ::OwnerRebuildSlot)
        }

    private fun isCurrentMountSlot(
        mountIdentity: WorkspaceOwnerResourceMountIdentity,
        slot: OwnerRebuildSlot,
    ): Boolean = synchronized(slotsLock) {
        mountSlots[mountIdentity] === slot
    }

    private fun tenantMutexFor(tenantId: TenantId): Mutex = synchronized(slotsLock) {
        tenantMutexes.getOrPut(tenantId, ::Mutex)
    }
}

private val AcpConfigDeterministicOrder: Comparator<AcpClientConfig> =
    compareBy<AcpClientConfig>({ it.name }, { it.id })

private fun isPersonalScopeAuthorized(caller: UserContext): Boolean =
    reviewAgentAccess(caller, AgentAction.Personal) == AgentScope.Self &&
        caller.canAccessAgent(caller, AgentAction.Personal)

private fun isAuthorizedAcpConfigProjection(
    config: AcpClientConfig,
    caller: UserContext,
): Boolean {
    if (config.id.isBlank()) return false
    val resourceOwner = config.owner ?: return false
    val ownerTenantId = when (resourceOwner) {
        is ResourceOwner.User -> resourceOwner.tenantId
        is ResourceOwner.Tenant -> resourceOwner.tenantId
        ResourceOwner.Platform -> return false
    }
    if (ownerTenantId != caller.tenantId) return false
    if (!resourceOwner.isVisibleTo(caller)) return false
    if (!resourceOwner.canWriteBy(caller)) {
        if (!config.readOnly ||
            config.command.isNotEmpty() ||
            config.args.isNotEmpty() ||
            config.defaults.isNotEmpty() ||
            config.cachedConfigOptions.isNotEmpty()
        ) {
            return false
        }
    }
    return true
}
