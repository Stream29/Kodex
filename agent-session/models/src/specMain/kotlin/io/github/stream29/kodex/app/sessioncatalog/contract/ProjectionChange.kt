package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.identity.ResourceKind
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.RoleRef
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.isVisibleTo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Initial `schedules.version` assigned when a schedule projection is created or backfilled (§2.1, §2.5). */
public const val InitialScheduleVersion: Long = 1L

/** Typed owner principal `(tenantId, ownerUserId)` scoping personal projection lanes (§2.1, §2.2). */
@Serializable
public data class ProjectionOwner(
    public val tenantId: TenantId,
    public val ownerUserId: UserId,
)

/** Derives the personal [ProjectionOwner] of this [AgentIdentity]. */
public val AgentIdentity.owner: ProjectionOwner
    get() = ProjectionOwner(tenantId = tenantId, ownerUserId = ownerUserId)

/**
 * Typed non-nullable scope key partitioning `projection_lane` and `projection_change` (§2.1, §2.2).
 * Personal lanes scope `(tenantId, ownerUserId)`; the single tenant resource lane scopes `tenantId`.
 */
@Serializable
public sealed interface ProjectionScope {
    public val tenantId: TenantId

    @Serializable
    @SerialName("personal")
    public data class Personal(
        public val owner: ProjectionOwner,
    ) : ProjectionScope {
        public override val tenantId: TenantId get() = owner.tenantId
    }

    @Serializable
    @SerialName("tenant_resource")
    public data class TenantResource(
        public override val tenantId: TenantId,
    ) : ProjectionScope
}

/**
 * Immutable schedule identity bound to an owning personal tree (§2.1, §2.2, §2.5).
 * Maps strictly to the owning root's personal lane (`rootAgentId % 8`).
 */
@Serializable
public data class ScheduleIdentity(
    public val owner: ProjectionOwner,
    public val rootAgentId: AgentId,
    public val scheduleId: Long,
) {
    init {
        require(scheduleId >= 1L) {
            "ScheduleIdentity.scheduleId must be >= 1 (got $scheduleId)."
        }
    }

    public val lane: AgentProjectionLane
        get() = AgentProjectionLane.forRootAgent(rootAgentId)
}

/** Closed trigger specification stored on `schedules` (`one_shot` vs `cron + zone_id`, §2.5). */
@Serializable
public sealed interface ScheduleProjectionTrigger {
    @Serializable
    @SerialName("one_shot")
    public data class OneShot(
        public val triggerAt: Instant,
    ) : ScheduleProjectionTrigger

    @Serializable
    @SerialName("cron")
    public data class Cron(
        public val cron: String,
        public val zoneId: String,
    ) : ScheduleProjectionTrigger {
        init {
            require(cron.isNotBlank()) { "ScheduleProjectionTrigger.Cron.cron must not be blank." }
            require(zoneId.isNotBlank()) { "ScheduleProjectionTrigger.Cron.zoneId must not be blank." }
        }
    }
}

/** Result of evolving a [ScheduleProjection] against a candidate durable schedule snapshot (§2.5). */
public sealed interface ScheduleVersionAdvance {
    /** No outward schedule field changed (e.g., ordinary job claim/renew); version stays unchanged. */
    public data class Unchanged(public val projection: ScheduleProjection) : ScheduleVersionAdvance

    /** Outward schedule facts changed; [projection] carries `previous.version + 1L`. */
    public data class Advanced(public val projection: ScheduleProjection) : ScheduleVersionAdvance

    /** Outward schedule facts changed while `version == Long.MAX_VALUE`; never wraps around. */
    public data object GenerationExhausted : ScheduleVersionAdvance
}

/**
 * Advances a valid `schedules.version` (`>= 1L`) by `1L`, or returns `null` at [Long.MAX_VALUE]
 * without wrapping around (§2.1, §2.5).
 */
public fun nextScheduleVersionOrNull(current: Long): Long? {
    require(current >= InitialScheduleVersion) {
        "ScheduleProjection.version must be >= $InitialScheduleVersion (got $current)."
    }
    return if (current == Long.MAX_VALUE) null else current + 1L
}

/**
 * Closed public Schedule durable projection (§1.6, §2.5).
 *
 * Strictly maps persisted schedule fields and derived [nextRunAt]; joins root Agent facts via
 * [rootAgentId] without copying root name, running, error, or ask state. Excludes `lastRunAt`,
 * `lastResult`, internal claim owner, ticket, lease deadline, arbitrary job payload, and stack traces.
 */
@Serializable
public data class ScheduleProjection(
    public val scheduleId: Long,
    public val version: Long,
    public val rootAgentId: AgentId,
    public val description: String,
    public val message: String,
    public val enabled: Boolean,
    public val trigger: ScheduleProjectionTrigger,
    public val createdAt: Instant,
    public val nextRunAt: Instant? = null,
    public val deadLetterError: String? = null,
) {
    init {
        require(scheduleId >= 1L) {
            "ScheduleProjection.scheduleId must be >= 1 (got $scheduleId)."
        }
        require(version >= InitialScheduleVersion) {
            "ScheduleProjection.version must be >= $InitialScheduleVersion (got $version)."
        }
    }

    /** Compares schedule identity and all outward public schedule facts, ignoring [version]. */
    public fun hasSameScheduleFacts(other: ScheduleProjection): Boolean =
        scheduleId == other.scheduleId &&
            rootAgentId == other.rootAgentId &&
            description == other.description &&
            message == other.message &&
            enabled == other.enabled &&
            trigger == other.trigger &&
            createdAt == other.createdAt &&
            nextRunAt == other.nextRunAt &&
            deadLetterError == other.deadLetterError

    /**
     * Evolves this projection toward [next] for the same [scheduleId].
     * Unchanged facts (including ordinary claim/renew) preserve [version] even at [Long.MAX_VALUE];
     * changed facts advance [version] by `1L` or return [ScheduleVersionAdvance.GenerationExhausted].
     */
    public fun advanceTo(next: ScheduleProjection): ScheduleVersionAdvance {
        require(scheduleId == next.scheduleId) {
            "Cannot advance ScheduleProjection across different scheduleIds: $scheduleId vs ${next.scheduleId}."
        }
        if (hasSameScheduleFacts(next)) return ScheduleVersionAdvance.Unchanged(this)
        val nextVersion = nextScheduleVersionOrNull(version) ?: return ScheduleVersionAdvance.GenerationExhausted
        return ScheduleVersionAdvance.Advanced(next.copy(version = nextVersion))
    }
}

/**
 * Minimal previous grouping and aggregate contribution captured before updating or deleting a
 * schedule (§2.2, §2.5). Does not store full old schedule payloads or root Agent mirrors.
 */
@Serializable
public data class ScheduleIndexFacts(
    public val rootAgentId: AgentId,
    public val environmentId: String,
    public val enabled: Boolean,
    public val nextRunAt: Instant? = null,
) {
    init {
        require(environmentId.isNotBlank()) {
            "ScheduleIndexFacts.environmentId must not be blank."
        }
    }
}

/**
 * Tenant-scoped resource visibility set written once per resource transaction without per-user fan-out
 * (§1.6, §2.2, §2.6). Resource transfers carry both old and new [ResourceOwner] scopes, and role-based
 * visibility changes carry same-tenant [RoleRef] scopes, so users without referencing Agents still
 * observe visibility changes.
 */
@Serializable
public data class ResourceVisibilityScope(
    public val tenantId: TenantId,
    public val affectedOwners: Set<ResourceOwner> = emptySet(),
    public val affectedRoles: Set<RoleRef> = emptySet(),
) {
    init {
        require(affectedOwners.isNotEmpty() || affectedRoles.isNotEmpty()) {
            "ResourceVisibilityScope requires at least one affected owner or role."
        }
        for (owner in affectedOwners) {
            when (owner) {
                is ResourceOwner.User -> require(owner.tenantId == tenantId) {
                    "User ResourceOwner tenant ${owner.tenantId} must match scope tenant $tenantId."
                }
                is ResourceOwner.Tenant -> require(owner.tenantId == tenantId) {
                    "Tenant ResourceOwner tenant ${owner.tenantId} must match scope tenant $tenantId."
                }
                ResourceOwner.Platform -> throw IllegalArgumentException(
                    "Tenant-scoped ResourceVisibilityScope cannot carry ResourceOwner.Platform.",
                )
            }
        }
        for (role in affectedRoles) {
            require(role.tenantId == tenantId) {
                "RoleRef tenant ${role.tenantId} must match scope tenant $tenantId."
            }
        }
    }

    /**
     * Returns whether [caller] (with optional [callerCustomRoles]) is authorized to observe at
     * least one owner or role scope in this visibility set.
     */
    public fun matches(
        caller: UserContext,
        callerCustomRoles: Set<RoleRef.Custom> = emptySet(),
    ): Boolean {
        if (caller.tenantId != tenantId) return false
        if (affectedOwners.any { it.isVisibleTo(caller) }) return true
        return affectedRoles.any { role ->
            when (role) {
                is RoleRef.Tenant -> true
                is RoleRef.Personal -> role.userId == caller.userId
                is RoleRef.Custom -> role in callerCustomRoles
            }
        }
    }
}

/** Bounded reason attached to [ProjectionChange.ScopeResyncRequired] without free-form error text (§2.6, §4.2). */
@Serializable
public enum class ProjectionResyncReason {
    /** Transaction `change_set` exceeded [ProjectionJournalLimits.MAX_CHANGE_SET_BYTES] (16 KiB). */
    @SerialName("change_set_size_limit_exceeded")
    ChangeSetSizeLimitExceeded,

    /** Consumer watermark fell behind `retained_from` or ahead of `tail`. */
    @SerialName("lane_discontinuity")
    LaneDiscontinuity,

    /** Journal payload or version sequence violated invariants; fail closed and rebuild. */
    @SerialName("journal_corruption")
    JournalCorruption,

    /** Folded delta or replay frame exceeded transport/ring budget without truncation. */
    @SerialName("delta_budget_exceeded")
    DeltaBudgetExceeded,

    /** Replay ring evicted the requested cursor or the observation stream rotated. */
    @SerialName("replay_unavailable")
    ReplayUnavailable,
}

/**
 * Closed eight-variant transactional durable change set persisted in `projection_change.change_set`
 * (§1.6, §2.2, §2.5, §2.6).
 *
 * Never carries history bodies, tool payloads, credentials, full provider settings, or internal
 * `cancelling_handoff_pending` recovery flags.
 */
@Serializable
public sealed interface ProjectionChange {
    /** Target lane scope owning this change. */
    public val scope: ProjectionScope

    /**
     * Authoritative inline durable Agent upsert paired with its pre-change [previousIndexFacts]
     * (`null` on creation) and the independently committed PG [committedTurnClock] proof (§2.2).
     */
    @Serializable
    @SerialName("agent_upsert")
    public data class AgentUpsert(
        public val identity: AgentIdentity,
        public val previousIndexFacts: AgentIndexFacts?,
        public val durable: DurableAgentState,
        public val committedTurnClock: TurnClock,
    ) : ProjectionChange {
        init {
            require(identity == durable.identity) {
                "AgentUpsert identity ($identity) must match durable.identity (${durable.identity})."
            }
            if (previousIndexFacts != null) {
                if (identity.isRoot) {
                    require(previousIndexFacts is RootIndexFacts) {
                        "Root AgentUpsert requires RootIndexFacts for previousIndexFacts."
                    }
                } else {
                    require(previousIndexFacts is SubagentIndexFacts && previousIndexFacts.parentAgentId == identity.parentAgentId) {
                        "Subagent AgentUpsert requires matching SubagentIndexFacts for previousIndexFacts."
                    }
                }
            }
        }

        public override val scope: ProjectionScope.Personal get() = ProjectionScope.Personal(identity.owner)

        public val lane: AgentProjectionLane get() = AgentProjectionLane.forIdentity(identity)

        public val currentIndexFacts: AgentIndexFacts get() = durable.toIndexFacts()
    }

    /** Single-agent removal retaining pre-removal [previousIndexFacts] and [lastDurableVersion] (§2.2). */
    @Serializable
    @SerialName("agent_removed")
    public data class AgentRemoved(
        public val identity: AgentIdentity,
        public val previousIndexFacts: AgentIndexFacts,
        public val lastDurableVersion: Long,
    ) : ProjectionChange {
        init {
            require(lastDurableVersion >= InitialDurableVersion) {
                "AgentRemoved.lastDurableVersion must be >= $InitialDurableVersion (got $lastDurableVersion)."
            }
            if (identity.isRoot) {
                require(previousIndexFacts is RootIndexFacts) {
                    "Root AgentRemoved requires RootIndexFacts for previousIndexFacts."
                }
            } else {
                require(previousIndexFacts is SubagentIndexFacts && previousIndexFacts.parentAgentId == identity.parentAgentId) {
                    "Subagent AgentRemoved requires matching SubagentIndexFacts for previousIndexFacts."
                }
            }
        }

        public override val scope: ProjectionScope.Personal get() = ProjectionScope.Personal(identity.owner)

        public val lane: AgentProjectionLane get() = AgentProjectionLane.forIdentity(identity)
    }

    /** Whole-tree removal eliminating [rootAgentId], its descendants, and its schedules (§2.2). */
    @Serializable
    @SerialName("tree_removed")
    public data class TreeRemoved(
        public val owner: ProjectionOwner,
        public val rootAgentId: AgentId,
        public val previousRootIndexFacts: RootIndexFacts,
    ) : ProjectionChange {
        public override val scope: ProjectionScope.Personal get() = ProjectionScope.Personal(owner)

        public val lane: AgentProjectionLane get() = AgentProjectionLane.forRootAgent(rootAgentId)

        public val rootIdentity: AgentIdentity
            get() = AgentIdentity(
                tenantId = owner.tenantId,
                ownerUserId = owner.ownerUserId,
                agentId = rootAgentId,
                rootAgentId = rootAgentId,
                parentAgentId = null,
            )
    }

    /** Authoritative schedule upsert with minimal [previousIndexFacts] (`null` on creation, §2.2, §2.5). */
    @Serializable
    @SerialName("schedule_upsert")
    public data class ScheduleUpsert(
        public val identity: ScheduleIdentity,
        public val previousIndexFacts: ScheduleIndexFacts?,
        public val projection: ScheduleProjection,
    ) : ProjectionChange {
        init {
            require(identity.scheduleId == projection.scheduleId) {
                "ScheduleUpsert identity.scheduleId (${identity.scheduleId}) must match projection.scheduleId (${projection.scheduleId})."
            }
            require(identity.rootAgentId == projection.rootAgentId) {
                "ScheduleUpsert identity.rootAgentId (${identity.rootAgentId}) must match projection.rootAgentId (${projection.rootAgentId})."
            }
        }

        public override val scope: ProjectionScope.Personal get() = ProjectionScope.Personal(identity.owner)

        public val lane: AgentProjectionLane get() = identity.lane
    }

    /** Schedule removal carrying pre-deletion [previousIndexFacts] captured before delete (§2.2, §2.5). */
    @Serializable
    @SerialName("schedule_removed")
    public data class ScheduleRemoved(
        public val identity: ScheduleIdentity,
        public val previousIndexFacts: ScheduleIndexFacts,
    ) : ProjectionChange {
        init {
            require(previousIndexFacts.rootAgentId == identity.rootAgentId) {
                "ScheduleRemoved previousIndexFacts.rootAgentId (${previousIndexFacts.rootAgentId}) must match identity.rootAgentId (${identity.rootAgentId})."
            }
        }

        public override val scope: ProjectionScope.Personal get() = ProjectionScope.Personal(identity.owner)

        public val lane: AgentProjectionLane get() = identity.lane
    }

    /** Pure PG turn-issuance proof updating [committedTurnClock] without bumping `D.durableVersion` (§2.2). */
    @Serializable
    @SerialName("turn_binding_changed")
    public data class TurnBindingChanged(
        public val identity: AgentIdentity,
        public val committedTurnClock: TurnClock,
    ) : ProjectionChange {
        init {
            require(committedTurnClock.value > 0L) {
                "TurnBindingChanged.committedTurnClock must be positive (got ${committedTurnClock.value})."
            }
        }

        public override val scope: ProjectionScope.Personal get() = ProjectionScope.Personal(identity.owner)

        public val lane: AgentProjectionLane get() = AgentProjectionLane.forIdentity(identity)
    }

    /** Single tenant-resource lane notification carrying affected authorization visibility (§1.6, §2.2, §2.6). */
    @Serializable
    @SerialName("resource_changed")
    public data class ResourceChanged(
        public val affectedVisibility: ResourceVisibilityScope,
        public val resourceKind: ResourceKind = ResourceKind.Acp,
    ) : ProjectionChange {
        public override val scope: ProjectionScope.TenantResource
            get() = ProjectionScope.TenantResource(affectedVisibility.tenantId)
    }

    /** Explicit bounded resync marker written instead of truncating or dropping facts (§2.2, §2.6). */
    @Serializable
    @SerialName("scope_resync_required")
    public data class ScopeResyncRequired(
        public override val scope: ProjectionScope,
        public val reason: ProjectionResyncReason,
    ) : ProjectionChange
}

/**
 * Single transactional `change_set` persisted to one `(scope, lane)` row in `projection_change` (§2.2, §2.6).
 *
 * Enforces uniform [scope], uniform personal lane across all lane-bound entries, and sole-entry
 * isolation for [ProjectionChange.ScopeResyncRequired].
 */
@Serializable
public data class ProjectionChangeSet(
    public val changes: List<ProjectionChange>,
) {
    init {
        require(changes.isNotEmpty()) { "ProjectionChangeSet.changes must not be empty." }
        val expectedScope = changes.first().scope
        var personalLane: AgentProjectionLane? = null
        var hasResync = false
        for (change in changes) {
            require(change.scope == expectedScope) {
                "All changes in a ProjectionChangeSet must share one scope: $expectedScope vs ${change.scope}."
            }
            if (change is ProjectionChange.ScopeResyncRequired) {
                hasResync = true
            }
            val lane = change.personalLaneOrNull()
            if (lane != null) {
                if (personalLane == null) {
                    personalLane = lane
                } else {
                    require(lane == personalLane) {
                        "All personal changes in one ProjectionChangeSet must share one lane: $personalLane vs $lane."
                    }
                }
            }
        }
        if (hasResync) {
            require(changes.size == 1) {
                "ScopeResyncRequired must be the sole entry in its ProjectionChangeSet without partial facts."
            }
        }
    }

    public val scope: ProjectionScope get() = changes.first().scope

    public val resyncMarker: ProjectionChange.ScopeResyncRequired?
        get() = changes.singleOrNull() as? ProjectionChange.ScopeResyncRequired
}

/** Returns the root-affined personal lane of a lane-bound personal change, or `null` for resource/resync markers. */
public fun ProjectionChange.personalLaneOrNull(): AgentProjectionLane? = when (this) {
    is ProjectionChange.AgentUpsert -> lane
    is ProjectionChange.AgentRemoved -> lane
    is ProjectionChange.TreeRemoved -> lane
    is ProjectionChange.ScheduleUpsert -> lane
    is ProjectionChange.ScheduleRemoved -> lane
    is ProjectionChange.TurnBindingChanged -> lane
    is ProjectionChange.ResourceChanged -> null
    is ProjectionChange.ScopeResyncRequired -> null
}

/** One committed row read from a personal `projection_change` lane (§2.6). */
@Serializable
public data class CommittedPersonalChangeEntry(
    public val position: AgentLanePosition,
    public val changeSet: ProjectionChangeSet,
    public val committedAt: Instant,
) {
    init {
        require(changeSet.scope is ProjectionScope.Personal) {
            "CommittedPersonalChangeEntry requires a Personal scope (got ${changeSet.scope})."
        }
        for (change in changeSet.changes) {
            val changeLane = change.personalLaneOrNull()
            if (changeLane != null) {
                require(changeLane == position.lane) {
                    "Change lane $changeLane must match entry position lane ${position.lane}."
                }
            }
        }
    }

    public val owner: ProjectionOwner
        get() = (changeSet.scope as ProjectionScope.Personal).owner
}

/** One committed row read from a tenant's independent resource lane (§2.6). */
@Serializable
public data class CommittedResourceChangeEntry(
    public val position: ResourceWatermark,
    public val changeSet: ProjectionChangeSet,
    public val committedAt: Instant,
) {
    init {
        require(position.position > 0L) {
            "CommittedResourceChangeEntry.position must be positive (got ${position.position})."
        }
        require(changeSet.scope is ProjectionScope.TenantResource) {
            "CommittedResourceChangeEntry requires a TenantResource scope (got ${changeSet.scope})."
        }
    }

    public val tenantId: TenantId
        get() = changeSet.scope.tenantId
}

/** Folded per-Agent durable outcome over `(H_old, H_new]` preserving first old contribution and `lastPosition` (§2.6 step 4). */
@Serializable
public sealed interface FoldedAgentChange {
    public val identity: AgentIdentity
    public val lastPosition: AgentLanePosition

    /** Authoritative final durable Agent state paired with its first pre-batch contribution (`null` if created in batch). */
    @Serializable
    @SerialName("upsert")
    public data class Upsert(
        public override val identity: AgentIdentity,
        public val firstPreviousIndexFacts: AgentIndexFacts?,
        public val durable: DurableAgentState,
        public val committedTurnClock: TurnClock,
        public override val lastPosition: AgentLanePosition,
    ) : FoldedAgentChange {
        init {
            require(identity == durable.identity) {
                "FoldedAgentChange.Upsert identity must match durable.identity."
            }
            require(lastPosition.matchesIdentity(identity)) {
                "FoldedAgentChange.Upsert lastPosition must belong to identity's personal lane."
            }
            if (firstPreviousIndexFacts != null) {
                if (identity.isRoot) {
                    require(firstPreviousIndexFacts is RootIndexFacts) {
                        "Root FoldedAgentChange.Upsert requires RootIndexFacts for firstPreviousIndexFacts."
                    }
                } else {
                    require(
                        firstPreviousIndexFacts is SubagentIndexFacts &&
                            firstPreviousIndexFacts.parentAgentId == identity.parentAgentId,
                    ) {
                        "Subagent FoldedAgentChange.Upsert requires matching SubagentIndexFacts for firstPreviousIndexFacts."
                    }
                }
            }
        }

        public val createdInBatch: Boolean get() = firstPreviousIndexFacts == null
    }

    /**
     * Authoritative Agent deletion retaining its final [lastPosition] and [firstPreviousIndexFacts]
     * (`null` when created and deleted inside the same batch, §2.6 step 4).
     */
    @Serializable
    @SerialName("removed")
    public data class Removed(
        public override val identity: AgentIdentity,
        public val firstPreviousIndexFacts: AgentIndexFacts?,
        public val lastDurableVersion: Long,
        public override val lastPosition: AgentLanePosition,
    ) : FoldedAgentChange {
        init {
            require(lastDurableVersion >= InitialDurableVersion) {
                "FoldedAgentChange.Removed.lastDurableVersion must be >= $InitialDurableVersion (got $lastDurableVersion)."
            }
            require(lastPosition.matchesIdentity(identity)) {
                "FoldedAgentChange.Removed lastPosition must belong to identity's personal lane."
            }
            if (firstPreviousIndexFacts != null) {
                if (identity.isRoot) {
                    require(firstPreviousIndexFacts is RootIndexFacts) {
                        "Root FoldedAgentChange.Removed requires RootIndexFacts for firstPreviousIndexFacts."
                    }
                } else {
                    require(
                        firstPreviousIndexFacts is SubagentIndexFacts &&
                            firstPreviousIndexFacts.parentAgentId == identity.parentAgentId,
                    ) {
                        "Subagent FoldedAgentChange.Removed requires matching SubagentIndexFacts for firstPreviousIndexFacts."
                    }
                }
            }
        }

        public val createdInBatch: Boolean get() = firstPreviousIndexFacts == null
    }

    /** Pure PG turn-clock binding advancement without durable `D` content changes (§2.2). */
    @Serializable
    @SerialName("turn_binding_only")
    public data class TurnBindingOnly(
        public override val identity: AgentIdentity,
        public val committedTurnClock: TurnClock,
        public override val lastPosition: AgentLanePosition,
    ) : FoldedAgentChange {
        init {
            require(committedTurnClock.value > 0L) {
                "FoldedAgentChange.TurnBindingOnly.committedTurnClock must be positive."
            }
            require(lastPosition.matchesIdentity(identity)) {
                "FoldedAgentChange.TurnBindingOnly lastPosition must belong to identity's personal lane."
            }
        }
    }
}

/**
 * Folded whole-tree deletion retaining [lastPosition] and [firstPreviousRootIndexFacts]
 * (`null` when the root was created and tree-deleted within the same batch, §2.6 step 4).
 */
@Serializable
public data class FoldedTreeRemoval(
    public val owner: ProjectionOwner,
    public val rootAgentId: AgentId,
    public val firstPreviousRootIndexFacts: RootIndexFacts?,
    public val lastPosition: AgentLanePosition,
) {
    init {
        require(lastPosition.matchesRootAgent(rootAgentId)) {
            "FoldedTreeRemoval.lastPosition must belong to rootAgentId's personal lane."
        }
    }

    public val createdInBatch: Boolean get() = firstPreviousRootIndexFacts == null
}

/** Folded per-Schedule outcome over `(H_old, H_new]` preserving first old contribution and `lastPosition` (§2.6 step 4). */
@Serializable
public sealed interface FoldedScheduleChange {
    public val identity: ScheduleIdentity
    public val lastPosition: AgentLanePosition

    @Serializable
    @SerialName("upsert")
    public data class Upsert(
        public override val identity: ScheduleIdentity,
        public val firstPreviousIndexFacts: ScheduleIndexFacts?,
        public val projection: ScheduleProjection,
        public override val lastPosition: AgentLanePosition,
    ) : FoldedScheduleChange {
        init {
            require(identity.scheduleId == projection.scheduleId && identity.rootAgentId == projection.rootAgentId) {
                "FoldedScheduleChange.Upsert identity must match projection."
            }
            require(lastPosition.matchesRootAgent(identity.rootAgentId)) {
                "FoldedScheduleChange.Upsert lastPosition must belong to rootAgentId's personal lane."
            }
        }

        public val createdInBatch: Boolean get() = firstPreviousIndexFacts == null
    }

    @Serializable
    @SerialName("removed")
    public data class Removed(
        public override val identity: ScheduleIdentity,
        public val firstPreviousIndexFacts: ScheduleIndexFacts?,
        public override val lastPosition: AgentLanePosition,
    ) : FoldedScheduleChange {
        init {
            require(lastPosition.matchesRootAgent(identity.rootAgentId)) {
                "FoldedScheduleChange.Removed lastPosition must belong to rootAgentId's personal lane."
            }
        }

        public val createdInBatch: Boolean get() = firstPreviousIndexFacts == null
    }
}

/**
 * Complete intermediate aggregate keys and pre-fold hot-path classifications collected across every
 * intermediate step in `(H_old, H_new]` before entity folding (§2.6 step 3, §5.2 condition 1).
 *
 * Ensures multi-hop transitions (`A -> B -> C`) cover every touched intermediate key and non-monotonic
 * timestamp sequences (`100 -> 200 -> 150`) exit the monotonic `max(updatedAt)` hot path.
 *
 * [scheduleRootIds] includes every root whose schedules or schedule-relevant root facts
 * (`environmentId`, `awaitingEvent`, `hasError`, lifecycle, or removal) changed, allowing RR
 * consumers to resolve current schedule environments for newly created schedules without duplicating
 * root `cwd` onto [ScheduleProjection]; [scheduleEnvironmentIds] retains known prior and changed
 * environments directly from pre-change index facts.
 */
@Serializable
public data class FoldedAffectedScopes(
    public val tasksKeys: Set<TasksAggregateKey> = emptySet(),
    public val sessionGroupHotPaths: Map<SessionGroupAggregateKey, HotPathEligibility> = emptyMap(),
    public val environmentHotPaths: Map<String, HotPathEligibility> = emptyMap(),
    public val subagentParentIds: Set<AgentId> = emptySet(),
    public val scheduleRootIds: Set<AgentId> = emptySet(),
    public val scheduleEnvironmentIds: Set<String> = emptySet(),
) {
    public val sessionGroupKeys: Set<SessionGroupAggregateKey>
        get() = sessionGroupHotPaths.keys

    public val environmentIds: Set<String>
        get() = environmentHotPaths.keys

    public companion object {
        public val Empty: FoldedAffectedScopes = FoldedAffectedScopes()
    }
}

/**
 * Losslessly folded personal durable change batch over `(H_old, H_new]` (§2.6 steps 3–4).
 *
 * Preserves all intermediate affected scopes prior to folding, first old contributions, final
 * authoritative components, committed `lastPosition` per entity, and same-batch create-then-delete
 * removals.
 */
@Serializable
public data class FoldedPersonalChangeBatch(
    public val owner: ProjectionOwner,
    public val agentChanges: Map<AgentId, FoldedAgentChange>,
    public val treeRemovals: Map<AgentId, FoldedTreeRemoval>,
    public val scheduleChanges: Map<Long, FoldedScheduleChange>,
    public val affectedScopes: FoldedAffectedScopes,
) {
    public val isEmpty: Boolean
        get() = agentChanges.isEmpty() && treeRemovals.isEmpty() && scheduleChanges.isEmpty()
}

/** Outcome of folding committed personal lane entries (§2.6). */
public sealed interface PersonalBatchFoldResult {
    public data class Folded(public val batch: FoldedPersonalChangeBatch) : PersonalBatchFoldResult

    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
    ) : PersonalBatchFoldResult
}

/** Folded tenant-scoped resource invalidations independent of personal Agent lanes (§2.6). */
@Serializable
public data class FoldedResourceChangeBatch(
    public val tenantId: TenantId,
    public val affectedByKind: Map<ResourceKind, ResourceVisibilityScope>,
    public val lastPosition: ResourceWatermark?,
) {
    public val isEmpty: Boolean get() = affectedByKind.isEmpty()

    /** Filters this batch to only resource kinds visible to [caller] (§1.6, §2.6). */
    public fun visibleResourceKindsFor(
        caller: UserContext,
        callerCustomRoles: Set<RoleRef.Custom> = emptySet(),
    ): Set<ResourceKind> =
        affectedByKind.entries.mapNotNullTo(LinkedHashSet()) { (kind, visibility) ->
            kind.takeIf { visibility.matches(caller, callerCustomRoles) }
        }
}

/** Outcome of folding committed tenant resource lane entries (§2.6). */
public sealed interface ResourceBatchFoldResult {
    public data class Folded(public val batch: FoldedResourceChangeBatch) : ResourceBatchFoldResult

    /** Discontinuity, overflow marker, or corruption rebuilds resource coverage only without blocking personal queries. */
    public data class RebuildResourceCoverageRequired(
        public val scope: ProjectionScope.TenantResource,
        public val reason: ProjectionResyncReason,
    ) : ResourceBatchFoldResult
}

/**
 * Enforces the bounded 16 KiB `projection_change.change_set` limit (§2.6): if [encodedByteSize]
 * exceeds [maxBytes], replaces the whole transaction payload with a single
 * [ProjectionChange.ScopeResyncRequired] marker instead of truncating entities or dropping facts.
 */
public expect fun boundChangeSetForPersistence(
    changeSet: ProjectionChangeSet,
    encodedByteSize: Int,
    maxBytes: Int = ProjectionJournalLimits.MAX_CHANGE_SET_BYTES,
): ProjectionChangeSet

/**
 * Collects all intermediate aggregate scopes and pre-fold hot-path classifications, then folds
 * committed personal entries for [owner] into one [FoldedPersonalChangeBatch] (§2.6 steps 3–4).
 *
 * Within each personal lane, entries must arrive in strictly ascending `position` order.
 * Any `ScopeResyncRequired` marker, cross-owner entry, non-increasing lane position, durable
 * version regression/conflict, or post-deletion revival fails closed with [PersonalBatchFoldResult.ResyncRequired].
 */
public expect fun foldPersonalChangeEntries(
    owner: ProjectionOwner,
    entries: List<CommittedPersonalChangeEntry>,
): PersonalBatchFoldResult

/**
 * Folds committed tenant resource lane entries for [tenantId] independently of personal Agent lanes
 * (§1.6, §2.6). Entries must arrive in strictly ascending [ResourceWatermark] order.
 */
public expect fun foldResourceChangeEntries(
    tenantId: TenantId,
    entries: List<CommittedResourceChangeEntry>,
): ResourceBatchFoldResult
