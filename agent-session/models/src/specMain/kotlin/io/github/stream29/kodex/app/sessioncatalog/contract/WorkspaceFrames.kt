package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.identity.ResourceKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Frozen G168 workspace wire syntax and folded-locator limits (§4.2, §4.3). */
public object WorkspaceWireLimits {
    /** Maximum printable non-whitespace ASCII length of [ObservationCursor.streamId]. */
    public const val MAX_STREAM_ID_LENGTH: Int = 128

    /** Maximum printable non-whitespace ASCII length of a baseline `snapshotId`. */
    public const val MAX_SNAPSHOT_ID_LENGTH: Int = 128

    /** Per-dimension folded locator ceiling defined in §4.2 ("单次折叠定位项 256"). */
    public const val MAX_FOLDED_LOCATOR_ITEMS: Int = 256
}

/**
 * G168 personal workspace SSE subscribe request (`POST /api/session-catalog/state/changes`, §4.1, §4.3).
 *
 * Carries strictly the optional continuity [cursor] and nothing else: never accepts `owner`,
 * `tenantId`, `userId`, `heldQueries`, `heldAgents`, or `detailDemand` (the target
 * [ProjectionOwner] is derived exclusively from the verified authenticated caller).
 * Switching tabs, expanding groups, filtering, or paginating never rebuilds G168.
 */
@Serializable
public data class WorkspaceSubscribeRequest(
    public val cursor: ObservationCursor? = null,
) {
    init {
        if (cursor != null) {
            require(isValidWorkspaceCursor(cursor)) {
                "WorkspaceSubscribeRequest.cursor is malformed: $cursor."
            }
        }
    }
}

/** Non-sensitive live observation pause category carried in G168 baseline recovery markers (§3.3, §4.3). */
@Serializable
public enum class WorkspaceLivePauseKind {
    @SerialName("gate_closed")
    GateClosed,

    @SerialName("awaiting_complete_discovery")
    AwaitingCompleteDiscovery,

    @SerialName("circuit_breaker_open")
    CircuitBreakerOpen,
}

/**
 * Minimal public recovery markers attached to [WorkspaceFrame.SnapshotBegin] (§3.3 step 6, §3.5, §4.3).
 *
 * Strictly mirrors Cloud `WorkspaceBaselineRecoveryFlags` without exposing internal recovery
 * obligations (`cancelling_handoff_pending`), lease deadlines, work boundaries, failure bodies, or
 * cold history lists. [unconfirmedTurnAgentIds] is strictly ascending and deduplicated for
 * deterministic canonical encoding.
 */
@Serializable
public data class WorkspaceRecoveryMarkers(
    public val unconfirmedTurnAgentIds: List<AgentId> = emptyList(),
    public val liveObservationPaused: Boolean = false,
    public val livePauseKind: WorkspaceLivePauseKind? = null,
) {
    init {
        requireStrictlyAscendingUniqueAgentIds(
            agentIds = unconfirmedTurnAgentIds,
            fieldName = "WorkspaceRecoveryMarkers.unconfirmedTurnAgentIds",
        )
        if (liveObservationPaused) {
            require(livePauseKind != null) {
                "WorkspaceRecoveryMarkers requires livePauseKind when liveObservationPaused is true."
            }
        } else {
            require(livePauseKind == null) {
                "WorkspaceRecoveryMarkers forbids livePauseKind when liveObservationPaused is false."
            }
        }
    }

    /** True iff any unconfirmed turn agent or live observation pause marker is present. */
    public val hasRecoveryMarkers: Boolean
        get() = unconfirmedTurnAgentIds.isNotEmpty() || liveObservationPaused
}

/**
 * One owner-scoped active agent entry carried inside [WorkspaceFrame.SnapshotChunk] (§4.3).
 *
 * Maps 1-to-1 with Cloud `WorkspaceBaselineActiveEntry`: pairs complete `H`-aligned durable state
 * [durable] (`D`) and confirmed active live state [live] (`LiveTurnState.Active`, statically
 * excluding cold/idle agents) with PG's independent [committedTurnClock] proof.
 */
@Serializable
public data class WorkspaceActiveAgentEntry(
    public val durable: DurableAgentState,
    public val live: LiveTurnState.Active,
    public val committedTurnClock: TurnClock,
) {
    init {
        require(durable.durableVersion >= InitialDurableVersion) {
            "WorkspaceActiveAgentEntry.durable.durableVersion must be >= $InitialDurableVersion (got ${durable.durableVersion})."
        }
        require(isValidLiveTurnState(live)) {
            "WorkspaceActiveAgentEntry.live violates LiveTurnState.Active invariants: $live."
        }
        require(committedTurnClock.value >= live.turnClock.value) {
            "WorkspaceActiveAgentEntry.committedTurnClock ($committedTurnClock) cannot precede active turnClock (${live.turnClock})."
        }
    }

    public val identity: AgentIdentity
        get() = durable.identity

    public val agentId: AgentId
        get() = durable.identity.agentId

    /** Constructs the verified [AgentProjection] pairing [durable] and [live]. */
    public fun toAgentProjection(): AgentProjection =
        AgentProjection.fromVerifiedComponents(durable = durable, live = live)

    /** Projects the durable half plus independent [committedTurnClock] proof as [AgentRead]. */
    public fun toAgentRead(): AgentRead =
        AgentRead(durable = durable, committedTurnClock = committedTurnClock)

    /** Projects the source-verified live half paired with [identity]. */
    public fun toIdentifiedLiveTurnState(): IdentifiedLiveTurnState =
        IdentifiedLiveTurnState(identity = durable.identity, state = live)
}

/**
 * One source-verified live state transition carried inside [WorkspaceFrame.Delta.liveChanges]
 * (§1.5, §3.3, §4.2).
 *
 * Pairs authoritative [identity] with [state] (`LiveTurnState.Active` for entry or in-turn updates,
 * or `LiveTurnState.Idle(turnClock, FINAL_SEQ)` for confirmed terminal exit from `ActiveSet`).
 */
@Serializable
public data class WorkspaceLiveChange(
    public val identity: AgentIdentity,
    public val state: LiveTurnState,
) {
    init {
        require(isValidLiveTurnState(state)) {
            "WorkspaceLiveChange for ${identity.agentId} violates LiveTurnState invariants: $state."
        }
    }

    public val agentId: AgentId
        get() = identity.agentId

    public fun toIdentifiedLiveTurnState(): IdentifiedLiveTurnState =
        IdentifiedLiveTurnState(identity = identity, state = state)
}

/**
 * Wire replacement entry for one Tasks durable aggregate partition `(statusBucket, environmentId,
 * lifecycle)` (1-to-1 with U13 `RootDurableAggregateReplacements.tasksByKey`, §5.1, §5.2).
 */
@Serializable
public data class WorkspaceTasksAggregateReplacement(
    public val key: TasksAggregateKey,
    public val counts: DurableBucketCounts,
)

/**
 * Wire replacement entry for one Sessions `(environmentId, cwdPath, lifecycle)` durable group
 * aggregate (1-to-1 with U13 `RootDurableAggregateReplacements.sessionGroupsByKey`, §5.2).
 */
@Serializable
public data class WorkspaceSessionGroupAggregateReplacement(
    public val key: SessionGroupAggregateKey,
    public val aggregate: DurableSessionGroupAggregate,
)

/**
 * Wire key for one Sessions environment parent durable aggregate `(environmentId, filter)`
 * (1-to-1 with U13 `EnvironmentSessionAggregateKey`, §5.2).
 */
@Serializable
public data class WorkspaceEnvironmentSessionKey(
    public val environmentId: String,
    public val filter: RootLifecycleFilter,
) {
    init {
        require(environmentId.isNotBlank()) {
            "WorkspaceEnvironmentSessionKey.environmentId must not be blank."
        }
    }
}

/**
 * Wire replacement entry for one Sessions environment parent durable aggregate with deduplicated
 * `distinctCwdCount` (1-to-1 with U13 `RootDurableAggregateReplacements.environmentSessionsByKey`, §5.2).
 */
@Serializable
public data class WorkspaceEnvironmentSessionAggregateReplacement(
    public val key: WorkspaceEnvironmentSessionKey,
    public val aggregate: DurableEnvironmentSessionAggregate,
)

/**
 * Wire direct-child durable aggregate replacement for one affected Subagents parent (1-to-1 with
 * U13 `ChildDurableParentReplacement`, §5.2), strictly separating zero-child parents from deleted
 * parents.
 */
@Serializable
public sealed interface WorkspaceSubagentParentReplacement {
    public val parentAgentId: AgentId

    /** Parent exists for this owner; [aggregate] carries exact `(childCount, durableAwaitCount)` (including `Zero`). */
    @Serializable
    @SerialName("present")
    public data class Present(
        public override val parentAgentId: AgentId,
        public val aggregate: DurableSubagentParentAggregate,
    ) : WorkspaceSubagentParentReplacement

    /** Parent no longer exists for this owner in the cut. */
    @Serializable
    @SerialName("parent_removed")
    public data class ParentRemoved(
        public override val parentAgentId: AgentId,
    ) : WorkspaceSubagentParentReplacement
}

/**
 * Minimal durable root state accompanying a Schedules root aggregate replacement (1-to-1 with U13
 * `ScheduleRootDurableState`, §5.2), preserving independent wait/error indicators without copying
 * Redis live state or internal recovery flags.
 */
@Serializable
public data class WorkspaceScheduleRootDurableState(
    public val rootAgentId: AgentId,
    public val environmentId: String,
    public val lifecycleKind: SessionLifecycleKind,
    public val durableVersion: Long,
    public val durablePhase: DurablePhase,
    public val hasPendingAsk: Boolean,
    public val updatedAt: Instant? = null,
) {
    init {
        require(environmentId.isNotBlank()) {
            "WorkspaceScheduleRootDurableState.environmentId must not be blank."
        }
        require(durableVersion >= InitialDurableVersion) {
            "WorkspaceScheduleRootDurableState.durableVersion must be >= $InitialDurableVersion (got $durableVersion)."
        }
    }

    public val awaitingEvent: Boolean
        get() = durablePhase.awaitingEvent

    public val hasError: Boolean
        get() = durablePhase.hasError

    public val durableTaskBucket: TaskSessionStatus
        get() = TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = false,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )

    public val isScheduledRoot: Boolean
        get() = lifecycleKind == SessionLifecycleKind.Scheduled
}

/**
 * Wire durable absolute replacement for one affected Schedules root (1-to-1 with U13
 * `ScheduleRootAggregateReplacement`, §5.2), strictly separating active scheduled roots, cleared
 * existing roots (`scheduleCount == 0`), and deleted/absent roots.
 */
@Serializable
public sealed interface WorkspaceScheduleRootReplacement {
    public val rootAgentId: AgentId
    public val aggregate: DurableScheduleRootAggregate
    public val rootState: WorkspaceScheduleRootDurableState?

    public val scheduleCount: Long
        get() = aggregate.scheduleCount

    /** Active scheduled root (`SessionLifecycleKind.Scheduled`) with `scheduleCount >= 1L`. */
    @Serializable
    @SerialName("scheduled")
    public data class Scheduled(
        public override val aggregate: DurableScheduleRootAggregate,
        public override val rootState: WorkspaceScheduleRootDurableState,
    ) : WorkspaceScheduleRootReplacement {
        init {
            require(aggregate.rootAgentId == rootState.rootAgentId) {
                "WorkspaceScheduleRootReplacement.Scheduled aggregate.rootAgentId (${aggregate.rootAgentId}) " +
                    "must match rootState.rootAgentId (${rootState.rootAgentId})."
            }
            require(aggregate.scheduleCount > 0L) {
                "WorkspaceScheduleRootReplacement.Scheduled requires scheduleCount > 0 (got ${aggregate.scheduleCount})."
            }
            require(rootState.isScheduledRoot) {
                "WorkspaceScheduleRootReplacement.Scheduled requires SessionLifecycleKind.Scheduled (got ${rootState.lifecycleKind})."
            }
        }

        public override val rootAgentId: AgentId
            get() = aggregate.rootAgentId
    }

    /** Existing root whose schedule count transitioned to zero (`scheduleCount == 0L`). */
    @Serializable
    @SerialName("cleared")
    public data class Cleared(
        public override val rootAgentId: AgentId,
        public override val rootState: WorkspaceScheduleRootDurableState,
    ) : WorkspaceScheduleRootReplacement {
        init {
            require(rootState.rootAgentId == rootAgentId) {
                "WorkspaceScheduleRootReplacement.Cleared rootAgentId ($rootAgentId) must match rootState (${rootState.rootAgentId})."
            }
            require(!rootState.isScheduledRoot) {
                "WorkspaceScheduleRootReplacement.Cleared cannot carry SessionLifecycleKind.Scheduled."
            }
        }

        public override val aggregate: DurableScheduleRootAggregate
            get() = DurableScheduleRootAggregate(rootAgentId = rootAgentId, scheduleCount = 0L)
    }

    /** Root no longer exists for this owner (`scheduleCount == 0L`, `rootState == null`). */
    @Serializable
    @SerialName("absent")
    public data class Absent(
        public override val rootAgentId: AgentId,
    ) : WorkspaceScheduleRootReplacement {
        public override val aggregate: DurableScheduleRootAggregate
            get() = DurableScheduleRootAggregate(rootAgentId = rootAgentId, scheduleCount = 0L)

        public override val rootState: WorkspaceScheduleRootDurableState?
            get() = null
    }
}

/**
 * Wire durable replacement entry for one Schedules environment parent deduplicated by scheduled
 * root (1-to-1 with U13 `ScheduleDurableAggregateReplacements.environments`, §5.2).
 */
@Serializable
public data class WorkspaceScheduleEnvironmentReplacement(
    public val environmentId: String,
    public val aggregate: DurableScheduleEnvironmentAggregate,
) {
    init {
        require(environmentId.isNotBlank()) {
            "WorkspaceScheduleEnvironmentReplacement.environmentId must not be blank."
        }
    }
}

/**
 * Strongly-typed, `BusinessJson`-compatible wire representation of U13 `PersonalAggregateReplacements`
 * carried inside [WorkspaceFrame.Delta] (§2.6 step 5, §4.2, §5.2).
 *
 * Uses explicit typed lists (zero structured JSON map keys, zero arbitrary JSON) with strict
 * uniqueness and monotonic hot-path disjointness invariants so every affected key from `(oldH, newH]`
 * is represented deterministically without truncation or guessing.
 */
@Serializable
public data class WorkspaceDurableAggregateReplacements(
    public val tasks: List<WorkspaceTasksAggregateReplacement> = emptyList(),
    public val sessionGroups: List<WorkspaceSessionGroupAggregateReplacement> = emptyList(),
    public val monotonicSessionGroupKeys: List<SessionGroupAggregateKey> = emptyList(),
    public val environmentSessions: List<WorkspaceEnvironmentSessionAggregateReplacement> = emptyList(),
    public val monotonicEnvironmentKeys: List<WorkspaceEnvironmentSessionKey> = emptyList(),
    public val subagentParents: List<WorkspaceSubagentParentReplacement> = emptyList(),
    public val scheduleRoots: List<WorkspaceScheduleRootReplacement> = emptyList(),
    public val scheduleEnvironments: List<WorkspaceScheduleEnvironmentReplacement> = emptyList(),
) {
    init {
        val seenTasks = HashSet<TasksAggregateKey>(tasks.size)
        for (entry in tasks) {
            require(seenTasks.add(entry.key)) {
                "Duplicate TasksAggregateKey in WorkspaceDurableAggregateReplacements: ${entry.key}."
            }
        }
        val seenGroups = HashSet<SessionGroupAggregateKey>(sessionGroups.size)
        for (entry in sessionGroups) {
            require(seenGroups.add(entry.key)) {
                "Duplicate SessionGroupAggregateKey in sessionGroups: ${entry.key}."
            }
        }
        val seenMonotonicGroups = HashSet<SessionGroupAggregateKey>(monotonicSessionGroupKeys.size)
        for (key in monotonicSessionGroupKeys) {
            require(seenMonotonicGroups.add(key)) {
                "Duplicate SessionGroupAggregateKey in monotonicSessionGroupKeys: $key."
            }
            require(key !in seenGroups) {
                "SessionGroupAggregateKey $key cannot appear in both sessionGroups and monotonicSessionGroupKeys."
            }
        }
        val seenEnvs = HashSet<WorkspaceEnvironmentSessionKey>(environmentSessions.size)
        for (entry in environmentSessions) {
            require(seenEnvs.add(entry.key)) {
                "Duplicate WorkspaceEnvironmentSessionKey in environmentSessions: ${entry.key}."
            }
        }
        val seenMonotonicEnvs = HashSet<WorkspaceEnvironmentSessionKey>(monotonicEnvironmentKeys.size)
        for (key in monotonicEnvironmentKeys) {
            require(seenMonotonicEnvs.add(key)) {
                "Duplicate WorkspaceEnvironmentSessionKey in monotonicEnvironmentKeys: $key."
            }
            require(key !in seenEnvs) {
                "WorkspaceEnvironmentSessionKey $key cannot appear in both environmentSessions and monotonicEnvironmentKeys."
            }
        }
        val seenParents = HashSet<AgentId>(subagentParents.size)
        for (entry in subagentParents) {
            require(seenParents.add(entry.parentAgentId)) {
                "Duplicate parentAgentId in subagentParents: ${entry.parentAgentId}."
            }
        }
        val seenScheduleRoots = HashSet<AgentId>(scheduleRoots.size)
        for (entry in scheduleRoots) {
            require(seenScheduleRoots.add(entry.rootAgentId)) {
                "Duplicate rootAgentId in scheduleRoots: ${entry.rootAgentId}."
            }
        }
        val seenScheduleEnvs = HashSet<String>(scheduleEnvironments.size)
        for (entry in scheduleEnvironments) {
            require(seenScheduleEnvs.add(entry.environmentId)) {
                "Duplicate environmentId in scheduleEnvironments: '${entry.environmentId}'."
            }
        }
    }

    /** True iff every aggregate replacement and monotonic hot-path list is empty. */
    public val isEmpty: Boolean
        get() = tasks.isEmpty() &&
            sessionGroups.isEmpty() &&
            monotonicSessionGroupKeys.isEmpty() &&
            environmentSessions.isEmpty() &&
            monotonicEnvironmentKeys.isEmpty() &&
            subagentParents.isEmpty() &&
            scheduleRoots.isEmpty() &&
            scheduleEnvironments.isEmpty()

    /** True iff any Sessions group or environment parent relies on the §5.2 monotonic `max(updatedAt)` hot path. */
    public val hasMonotonicHotPathOmissions: Boolean
        get() = monotonicSessionGroupKeys.isNotEmpty() || monotonicEnvironmentKeys.isNotEmpty()

    /** Complete set of affected Tasks partition keys covered in this cut. */
    public val affectedTasksKeys: Set<TasksAggregateKey>
        get() = tasks.mapTo(LinkedHashSet(tasks.size)) { it.key }

    /** Complete set of affected Sessions group keys covered by replacements or monotonic hot-path markers. */
    public val affectedSessionGroupKeys: Set<SessionGroupAggregateKey>
        get() = buildSet(sessionGroups.size + monotonicSessionGroupKeys.size) {
            for (entry in sessionGroups) add(entry.key)
            addAll(monotonicSessionGroupKeys)
        }

    /** Complete set of affected Sessions environment IDs covered by replacements or monotonic hot-path markers. */
    public val affectedSessionEnvironmentIds: Set<String>
        get() = buildSet {
            for (entry in environmentSessions) add(entry.key.environmentId)
            for (key in monotonicEnvironmentKeys) add(key.environmentId)
        }

    /** Complete set of affected Subagents direct parent IDs covered in this cut. */
    public val affectedSubagentParentIds: Set<AgentId>
        get() = subagentParents.mapTo(LinkedHashSet(subagentParents.size)) { it.parentAgentId }

    /** Complete set of affected Schedules root IDs covered in this cut. */
    public val affectedScheduleRootIds: Set<AgentId>
        get() = scheduleRoots.mapTo(LinkedHashSet(scheduleRoots.size)) { it.rootAgentId }

    /** Complete set of affected Schedules environment IDs covered in this cut. */
    public val affectedScheduleEnvironmentIds: Set<String>
        get() = scheduleEnvironments.mapTo(LinkedHashSet(scheduleEnvironments.size)) { it.environmentId }

    /** Checks whether every individual aggregate dimension stays within [maxPerDimension] (`256`, §4.2). */
    public fun withinPerDimensionLocatorBudget(
        maxPerDimension: Int = WorkspaceWireLimits.MAX_FOLDED_LOCATOR_ITEMS,
    ): Boolean {
        require(maxPerDimension > 0) { "maxPerDimension must be positive, got $maxPerDimension." }
        return tasks.size <= maxPerDimension &&
            (sessionGroups.size + monotonicSessionGroupKeys.size) <= maxPerDimension &&
            affectedSessionEnvironmentIds.size <= maxPerDimension &&
            subagentParents.size <= maxPerDimension &&
            scheduleRoots.size <= maxPerDimension &&
            scheduleEnvironments.size <= maxPerDimension
    }

    public companion object {
        public val Empty: WorkspaceDurableAggregateReplacements = WorkspaceDurableAggregateReplacements()
    }
}

/**
 * Orthogonal tenant ACP resource invalidation carried on G168 (1-to-1 with `AcpResourceInvalidation`,
 * §2.6, §4.2). Applies strictly to ACP resource list refresh and never alters personal `H_agent`,
 * `ActiveSet`, or personal query coverage.
 */
@Serializable
public data class WorkspaceResourceInvalidation(
    public val resourceKind: ResourceKind = ResourceKind.Acp,
    public val previousWatermark: ResourceWatermark,
    public val currentWatermark: ResourceWatermark,
) {
    init {
        require(resourceKind == ResourceKind.Acp) {
            "WorkspaceResourceInvalidation supports only ResourceKind.Acp on G168 (got $resourceKind)."
        }
        require(currentWatermark > previousWatermark) {
            "WorkspaceResourceInvalidation requires currentWatermark (${currentWatermark.position}) > " +
                "previousWatermark (${previousWatermark.position})."
        }
    }
}

/**
 * Closed G168 personal-workspace SSE wire frame hierarchy (`POST /api/session-catalog/state/changes`,
 * §2.6, §4.1–§4.3).
 *
 * Every variant is strictly typed, `@Serializable` under the default `"type"` discriminator with
 * explicit snake_case `@SerialName`, carries authoritative [owner] for identity verification, and
 * maps 1-to-1 with Cloud `WorkspaceBaselineFrame` and `CanonicalWorkspaceDelta` without exposing
 * JVM/PG types, internal recovery obligations, Redis run generations, arbitrary JSON, or cold
 * agent lists.
 */
@Serializable
public sealed interface WorkspaceFrame {
    /** Authoritative personal workspace owner `(tenantId, ownerUserId)` verified on every frame (§4.3). */
    public val owner: ProjectionOwner

    /**
     * Explicit resync boundary preceding a full replacement baseline (§4.2, §4.3).
     * Mid-stream [Resync] revokes prior cursor/watermark continuity until a replacement
     * `SnapshotBegin -> SnapshotChunk* -> SnapshotEnd -> Ready(resumed = false)` completes.
     */
    @Serializable
    @SerialName("resync")
    public data class Resync(
        public override val owner: ProjectionOwner,
        public val reason: ProjectionResyncReason,
    ) : WorkspaceFrame

    /**
     * Opening baseline frame declaring snapshot identity, base cursor, personal 8-lane cut [watermark]
     * (`H_agent`), [liveBaselineMode] (`merge` / `replace`), and minimal [recoveryMarkers] (§4.3).
     */
    @Serializable
    @SerialName("snapshot_begin")
    public data class SnapshotBegin(
        public override val owner: ProjectionOwner,
        public val snapshotId: String,
        public val baseCursor: ObservationCursor,
        public val watermark: AgentWatermark,
        public val liveBaselineMode: LiveBaselineMode,
        public val recoveryMarkers: WorkspaceRecoveryMarkers = WorkspaceRecoveryMarkers(),
    ) : WorkspaceFrame {
        init {
            require(isValidWorkspaceSnapshotId(snapshotId)) {
                "WorkspaceFrame.SnapshotBegin.snapshotId is invalid."
            }
            require(isValidWorkspaceCursor(baseCursor)) {
                "WorkspaceFrame.SnapshotBegin.baseCursor is invalid: $baseCursor."
            }
        }
    }

    /**
     * Contiguous 0-based active-set baseline chunk carrying strictly owned [activeEntries] sorted
     * in strictly ascending unique `agentId` order (never empty, never carrying cold agents, §4.3).
     */
    @Serializable
    @SerialName("snapshot_chunk")
    public data class SnapshotChunk(
        public override val owner: ProjectionOwner,
        public val snapshotId: String,
        public val index: Int,
        public val activeEntries: List<WorkspaceActiveAgentEntry>,
    ) : WorkspaceFrame {
        init {
            require(isValidWorkspaceSnapshotId(snapshotId)) {
                "WorkspaceFrame.SnapshotChunk.snapshotId is invalid."
            }
            require(index >= 0) {
                "WorkspaceFrame.SnapshotChunk.index must be non-negative, got $index."
            }
            require(activeEntries.isNotEmpty()) {
                "WorkspaceFrame.SnapshotChunk.activeEntries must not be empty."
            }
            var previousAgentId: Int? = null
            for (entry in activeEntries) {
                require(entry.identity.owner == owner) {
                    "WorkspaceFrame.SnapshotChunk entry ${entry.agentId} does not belong to owner $owner."
                }
                val currentId = entry.agentId.value
                require(previousAgentId == null || currentId > previousAgentId) {
                    "WorkspaceFrame.SnapshotChunk activeEntries must be strictly ascending and unique by agentId."
                }
                previousAgentId = currentId
            }
        }
    }

    /**
     * Closing baseline frame sealing [snapshotId] at exact `(baseCursor, watermark)` with complete
     * [chunkCount] and [activeEntryCount] totals (§4.3).
     */
    @Serializable
    @SerialName("snapshot_end")
    public data class SnapshotEnd(
        public override val owner: ProjectionOwner,
        public val snapshotId: String,
        public val baseCursor: ObservationCursor,
        public val watermark: AgentWatermark,
        public val chunkCount: Int,
        public val activeEntryCount: Int,
    ) : WorkspaceFrame {
        init {
            require(isValidWorkspaceSnapshotId(snapshotId)) {
                "WorkspaceFrame.SnapshotEnd.snapshotId is invalid."
            }
            require(isValidWorkspaceCursor(baseCursor)) {
                "WorkspaceFrame.SnapshotEnd.baseCursor is invalid: $baseCursor."
            }
            require(chunkCount >= 0) {
                "WorkspaceFrame.SnapshotEnd.chunkCount must be non-negative, got $chunkCount."
            }
            require(activeEntryCount >= 0) {
                "WorkspaceFrame.SnapshotEnd.activeEntryCount must be non-negative, got $activeEntryCount."
            }
            require((chunkCount == 0) == (activeEntryCount == 0)) {
                "WorkspaceFrame.SnapshotEnd chunkCount ($chunkCount) and activeEntryCount ($activeEntryCount) must both be zero or both positive."
            }
            require(activeEntryCount >= chunkCount) {
                "WorkspaceFrame.SnapshotEnd activeEntryCount ($activeEntryCount) cannot be less than non-empty chunkCount ($chunkCount)."
            }
        }
    }

    /**
     * Handshake readiness frame (§4.3):
     * - `resumed == false`: strictly follows [SnapshotEnd], confirming `cursor == baseCursor`;
     * - `resumed == true`: confirms strictly the client's `requestCursor` (never pre-confirming tail).
     */
    @Serializable
    @SerialName("ready")
    public data class Ready(
        public override val owner: ProjectionOwner,
        public val cursor: ObservationCursor,
        public val resumed: Boolean,
    ) : WorkspaceFrame {
        init {
            require(isValidWorkspaceCursor(cursor)) {
                "WorkspaceFrame.Ready.cursor is invalid: $cursor."
            }
        }
    }

    /**
     * Canonical continuous delta frame assigned to a unique `(streamId, offset)` for [owner]
     * (1-to-1 with Cloud `CanonicalWorkspaceDelta`, §2.6, §3.3, §3.5, §4.2, §4.3).
     *
     * Enforces immediate cursor continuity (`cursor == previousCursor + 1`), monotonic personal
     * 8-lane watermarks (`newH covers oldH`), strict `(oldH, newH]` lane-position containment for
     * every durable agent/tree/schedule change, owner identity binding on every entity, zero
     * durable mutations when `oldH == newH`, and strict orthogonality of ACP [resourceInvalidations].
     */
    @Serializable
    @SerialName("delta")
    public data class Delta(
        public override val owner: ProjectionOwner,
        public val previousCursor: ObservationCursor,
        public val cursor: ObservationCursor,
        public val oldH: AgentWatermark,
        public val newH: AgentWatermark,
        public val liveBaselineMode: LiveBaselineMode,
        public val agentChanges: List<FoldedAgentChange> = emptyList(),
        public val treeRemovals: List<FoldedTreeRemoval> = emptyList(),
        public val alignedAgents: List<AgentRead> = emptyList(),
        public val liveChanges: List<WorkspaceLiveChange> = emptyList(),
        public val unconfirmedTurnAgentIds: List<AgentId> = emptyList(),
        public val scheduleChanges: List<FoldedScheduleChange> = emptyList(),
        public val durableAggregateReplacements: WorkspaceDurableAggregateReplacements = WorkspaceDurableAggregateReplacements.Empty,
        public val resourceInvalidations: List<WorkspaceResourceInvalidation> = emptyList(),
    ) : WorkspaceFrame {
        init {
            require(isValidWorkspaceCursor(previousCursor)) {
                "WorkspaceFrame.Delta.previousCursor is invalid: $previousCursor."
            }
            require(isValidWorkspaceCursor(cursor)) {
                "WorkspaceFrame.Delta.cursor is invalid: $cursor."
            }
            require(cursor.isImmediateSuccessorOf(previousCursor)) {
                "WorkspaceFrame.Delta cursors must be contiguous ($previousCursor -> $cursor)."
            }
            require(newH covers oldH) {
                "WorkspaceFrame.Delta.newH must cover oldH (oldH=$oldH, newH=$newH)."
            }
            val range = AgentWatermarkRange(oldWatermark = oldH, newWatermark = newH)
            if (!range.hasDurableChanges) {
                require(
                    agentChanges.isEmpty() &&
                        treeRemovals.isEmpty() &&
                        scheduleChanges.isEmpty() &&
                        durableAggregateReplacements.isEmpty,
                ) {
                    "WorkspaceFrame.Delta with unchanged watermark (oldH == newH) cannot carry durable changes or durableAggregateReplacements."
                }
            }
            val seenAgentChanges = HashSet<AgentId>(agentChanges.size)
            for (change in agentChanges) {
                require(change.identity.owner == owner) {
                    "WorkspaceFrame.Delta agentChange ${change.identity.agentId} does not belong to owner $owner."
                }
                require(seenAgentChanges.add(change.identity.agentId)) {
                    "Duplicate agentId in WorkspaceFrame.Delta.agentChanges: ${change.identity.agentId}."
                }
                require(range.containsPosition(change.lastPosition)) {
                    "WorkspaceFrame.Delta agentChange ${change.identity.agentId} lastPosition (${change.lastPosition}) " +
                        "must lie strictly inside (oldH, newH]."
                }
            }
            val seenTreeRemovals = HashSet<AgentId>(treeRemovals.size)
            for (removal in treeRemovals) {
                require(removal.owner == owner) {
                    "WorkspaceFrame.Delta treeRemoval ${removal.rootAgentId} does not belong to owner $owner."
                }
                require(seenTreeRemovals.add(removal.rootAgentId)) {
                    "Duplicate rootAgentId in WorkspaceFrame.Delta.treeRemovals: ${removal.rootAgentId}."
                }
                require(range.containsPosition(removal.lastPosition)) {
                    "WorkspaceFrame.Delta treeRemoval ${removal.rootAgentId} lastPosition (${removal.lastPosition}) " +
                        "must lie strictly inside (oldH, newH]."
                }
            }
            val seenAlignedAgents = HashSet<AgentId>(alignedAgents.size)
            for (read in alignedAgents) {
                require(read.identity.owner == owner) {
                    "WorkspaceFrame.Delta alignedAgent ${read.identity.agentId} does not belong to owner $owner."
                }
                require(seenAlignedAgents.add(read.identity.agentId)) {
                    "Duplicate agentId in WorkspaceFrame.Delta.alignedAgents: ${read.identity.agentId}."
                }
            }
            val seenLiveChanges = HashSet<AgentId>(liveChanges.size)
            for (liveChange in liveChanges) {
                require(liveChange.identity.owner == owner) {
                    "WorkspaceFrame.Delta liveChange ${liveChange.agentId} does not belong to owner $owner."
                }
                require(seenLiveChanges.add(liveChange.agentId)) {
                    "Duplicate agentId in WorkspaceFrame.Delta.liveChanges: ${liveChange.agentId}."
                }
            }
            requireStrictlyAscendingUniqueAgentIds(
                agentIds = unconfirmedTurnAgentIds,
                fieldName = "WorkspaceFrame.Delta.unconfirmedTurnAgentIds",
            )
            val seenSchedules = HashSet<Long>(scheduleChanges.size)
            for (scheduleChange in scheduleChanges) {
                require(scheduleChange.identity.owner == owner) {
                    "WorkspaceFrame.Delta scheduleChange ${scheduleChange.identity.scheduleId} does not belong to owner $owner."
                }
                require(seenSchedules.add(scheduleChange.identity.scheduleId)) {
                    "Duplicate scheduleId in WorkspaceFrame.Delta.scheduleChanges: ${scheduleChange.identity.scheduleId}."
                }
                require(range.containsPosition(scheduleChange.lastPosition)) {
                    "WorkspaceFrame.Delta scheduleChange ${scheduleChange.identity.scheduleId} lastPosition " +
                        "(${scheduleChange.lastPosition}) must lie strictly inside (oldH, newH]."
                }
            }
            val seenResourceKinds = HashSet<ResourceKind>(resourceInvalidations.size)
            for (invalidation in resourceInvalidations) {
                require(seenResourceKinds.add(invalidation.resourceKind)) {
                    "Duplicate resourceKind in WorkspaceFrame.Delta.resourceInvalidations: ${invalidation.resourceKind}."
                }
            }
            if (resourceInvalidations.isNotEmpty() &&
                !range.hasDurableChanges &&
                alignedAgents.isEmpty() &&
                liveChanges.isEmpty() &&
                unconfirmedTurnAgentIds.isEmpty()
            ) {
                require(liveBaselineMode == LiveBaselineMode.Merge) {
                    "Pure resource-invalidation WorkspaceFrame.Delta requires LiveBaselineMode.Merge, got $liveBaselineMode."
                }
            }
        }

        /** Half-open durable personal watermark span `(oldH, newH]`. */
        public val watermarkRange: AgentWatermarkRange
            get() = AgentWatermarkRange(oldWatermark = oldH, newWatermark = newH)

        /** True iff `(oldH, newH]` advanced at least one personal durable lane. */
        public val hasDurableChanges: Boolean
            get() = oldH != newH

        /** True iff this delta carries orthogonal ACP resource invalidation only without personal durable/live changes. */
        public val isPureResourceInvalidation: Boolean
            get() = resourceInvalidations.isNotEmpty() &&
                !hasDurableChanges &&
                alignedAgents.isEmpty() &&
                liveChanges.isEmpty() &&
                unconfirmedTurnAgentIds.isEmpty()
    }
}

/** Phase of a single G168 stream's §4.3 handshake and continuous-delta verification state machine (non-wire). */
public enum class WorkspaceFrameHandshakePhase {
    /** Strictly awaiting leading [WorkspaceFrame.Resync] prior to replacement baseline. */
    AwaitingResync,

    /** Fresh subscribe awaiting either optional leading [WorkspaceFrame.Resync] or [WorkspaceFrame.SnapshotBegin]. */
    AwaitingInitialSnapshotOrResync,

    /** Strictly awaiting [WorkspaceFrame.SnapshotBegin] (e.g. immediately after [WorkspaceFrame.Resync]). */
    AwaitingSnapshotBegin,

    /** Accumulating contiguous 0-based [WorkspaceFrame.SnapshotChunk] frames until [WorkspaceFrame.SnapshotEnd]. */
    ReceivingSnapshotChunks,

    /** Snapshot sealed by [WorkspaceFrame.SnapshotEnd]; strictly awaiting [WorkspaceFrame.Ready] with `resumed = false`. */
    AwaitingReadyAfterSnapshot,

    /** Strictly awaiting [WorkspaceFrame.Ready] with `resumed = true` matching `expectedResumeCursor`. */
    AwaitingResumeReady,

    /** Resume subscribe awaiting either `Ready(expectedResumeCursor, resumed = true)` or `Resync(reason)`. */
    AwaitingResumeReadyOrResync,

    /** Handshake completed; accepting strictly contiguous [WorkspaceFrame.Delta] frames or mid-stream [WorkspaceFrame.Resync]. */
    Streaming,
}

/** In-memory accumulator tracking an open baseline snapshot between `SnapshotBegin` and `Ready(false)` (non-wire). */
public data class WorkspaceInFlightSnapshot(
    public val snapshotId: String,
    public val baseCursor: ObservationCursor,
    public val watermark: AgentWatermark,
    public val liveBaselineMode: LiveBaselineMode,
    public val recoveryMarkers: WorkspaceRecoveryMarkers,
    public val nextChunkIndex: Int = 0,
    public val seenActiveIds: Set<AgentId> = emptySet(),
) {
    init {
        require(isValidWorkspaceSnapshotId(snapshotId)) {
            "WorkspaceInFlightSnapshot.snapshotId is invalid."
        }
        require(isValidWorkspaceCursor(baseCursor)) {
            "WorkspaceInFlightSnapshot.baseCursor is invalid: $baseCursor."
        }
        require(nextChunkIndex >= 0) {
            "WorkspaceInFlightSnapshot.nextChunkIndex must be non-negative, got $nextChunkIndex."
        }
        require((nextChunkIndex == 0) == seenActiveIds.isEmpty()) {
            "WorkspaceInFlightSnapshot nextChunkIndex ($nextChunkIndex) and seenActiveIds (${seenActiveIds.size}) disagree."
        }
        require(seenActiveIds.size >= nextChunkIndex) {
            "WorkspaceInFlightSnapshot seenActiveIds (${seenActiveIds.size}) cannot be less than non-empty chunks ($nextChunkIndex)."
        }
    }
}

/**
 * Immutable pure §4.3 handshake and continuity verification state for one G168 stream (non-wire).
 *
 * Shared by server encoders and client consumers to enforce identical legal frame ordering,
 * owner identity binding, keepalive/HTTP-200 gating (`canEmitKeepalive`), cursor continuity,
 * durable watermark continuity, and zero-frame / incomplete-handshake EOF rejection.
 */
public data class WorkspaceFrameHandshakeState(
    public val owner: ProjectionOwner,
    public val phase: WorkspaceFrameHandshakePhase,
    public val hasCommittedFirstBusinessFrame: Boolean = false,
    public val expectedResumeCursor: ObservationCursor? = null,
    public val confirmedCursor: ObservationCursor? = null,
    public val confirmedWatermark: AgentWatermark? = null,
    public val lastLiveBaselineMode: LiveBaselineMode? = null,
    public val inFlightSnapshot: WorkspaceInFlightSnapshot? = null,
    public val maxActiveEntries: Int? = null,
) {
    init {
        if (expectedResumeCursor != null) {
            require(isValidWorkspaceCursor(expectedResumeCursor)) {
                "WorkspaceFrameHandshakeState.expectedResumeCursor is invalid: $expectedResumeCursor."
            }
        }
        if (confirmedCursor != null) {
            require(isValidWorkspaceCursor(confirmedCursor)) {
                "WorkspaceFrameHandshakeState.confirmedCursor is invalid: $confirmedCursor."
            }
        }
        if (maxActiveEntries != null) {
            require(maxActiveEntries > 0) {
                "WorkspaceFrameHandshakeState.maxActiveEntries must be positive, got $maxActiveEntries."
            }
        }
        when (phase) {
            WorkspaceFrameHandshakePhase.AwaitingResync,
            WorkspaceFrameHandshakePhase.AwaitingInitialSnapshotOrResync,
            WorkspaceFrameHandshakePhase.AwaitingSnapshotBegin,
            -> {
                require(expectedResumeCursor == null && confirmedCursor == null && inFlightSnapshot == null) {
                    "Phase $phase forbids expectedResumeCursor, confirmedCursor, and inFlightSnapshot."
                }
            }
            WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks,
            WorkspaceFrameHandshakePhase.AwaitingReadyAfterSnapshot,
            -> {
                require(hasCommittedFirstBusinessFrame && inFlightSnapshot != null && confirmedCursor == null && expectedResumeCursor == null) {
                    "Phase $phase requires committed first business frame and inFlightSnapshot without confirmed/resume cursors."
                }
            }
            WorkspaceFrameHandshakePhase.AwaitingResumeReady,
            WorkspaceFrameHandshakePhase.AwaitingResumeReadyOrResync,
            -> {
                require(!hasCommittedFirstBusinessFrame && expectedResumeCursor != null && confirmedCursor == null && inFlightSnapshot == null) {
                    "Phase $phase requires expectedResumeCursor prior to first committed business frame."
                }
            }
            WorkspaceFrameHandshakePhase.Streaming -> {
                require(hasCommittedFirstBusinessFrame && confirmedCursor != null && expectedResumeCursor == null && inFlightSnapshot == null) {
                    "Phase Streaming requires committed first business frame and confirmedCursor without in-flight snapshot or resume cursor."
                }
            }
        }
    }

    /** Keepalive is strictly forbidden before the first valid business frame is committed (§4.3). */
    public val canEmitKeepalive: Boolean
        get() = hasCommittedFirstBusinessFrame

    /** True strictly after handshake reaches [WorkspaceFrameHandshakePhase.Streaming]. */
    public val isReady: Boolean
        get() = phase == WorkspaceFrameHandshakePhase.Streaming

    public companion object {
        /** Client-side state for a fresh `WorkspaceSubscribeRequest(cursor = null)` accepting `[Resync] -> SnapshotBegin ...`. */
        public fun forFreshSubscribe(
            owner: ProjectionOwner,
            maxActiveEntries: Int? = null,
        ): WorkspaceFrameHandshakeState = WorkspaceFrameHandshakeState(
            owner = owner,
            phase = WorkspaceFrameHandshakePhase.AwaitingInitialSnapshotOrResync,
            maxActiveEntries = maxActiveEntries,
        )

        /** Server-side or strict state for an initial baseline or explicit rebuild (`expectPrecedingResync = true/false`). */
        public fun forInitialBaseline(
            owner: ProjectionOwner,
            expectPrecedingResync: Boolean = false,
            maxActiveEntries: Int? = null,
        ): WorkspaceFrameHandshakeState = WorkspaceFrameHandshakeState(
            owner = owner,
            phase = if (expectPrecedingResync) {
                WorkspaceFrameHandshakePhase.AwaitingResync
            } else {
                WorkspaceFrameHandshakePhase.AwaitingSnapshotBegin
            },
            maxActiveEntries = maxActiveEntries,
        )

        /**
         * Client-side state for a resume `WorkspaceSubscribeRequest(cursor = requestCursor)` accepting
         * either `Ready(requestCursor, resumed = true)` or `Resync(reason)` followed by a full baseline.
         */
        public fun forResumeSubscribe(
            owner: ProjectionOwner,
            requestCursor: ObservationCursor,
            lastConfirmedWatermark: AgentWatermark? = null,
            maxActiveEntries: Int? = null,
        ): WorkspaceFrameHandshakeState = WorkspaceFrameHandshakeState(
            owner = owner,
            phase = WorkspaceFrameHandshakePhase.AwaitingResumeReadyOrResync,
            expectedResumeCursor = requestCursor,
            confirmedWatermark = lastConfirmedWatermark,
            maxActiveEntries = maxActiveEntries,
        )

        /** Server-side or strict state requiring `Ready(expectedRequestCursor, resumed = true)` without fallback rebuild. */
        public fun forStrictResume(
            owner: ProjectionOwner,
            expectedRequestCursor: ObservationCursor,
            lastConfirmedWatermark: AgentWatermark? = null,
            maxActiveEntries: Int? = null,
        ): WorkspaceFrameHandshakeState = WorkspaceFrameHandshakeState(
            owner = owner,
            phase = WorkspaceFrameHandshakePhase.AwaitingResumeReady,
            expectedResumeCursor = expectedRequestCursor,
            confirmedWatermark = lastConfirmedWatermark,
            maxActiveEntries = maxActiveEntries,
        )
    }
}

/** Deterministic §4.3 protocol/handshake violation reason rejecting illegal G168 frame sequences (non-wire). */
public sealed interface WorkspaceFrameHandshakeViolation {
    /** Frame owner disagreed with the authenticated personal workspace owner. */
    public data class OwnerMismatch(
        public val expectedOwner: ProjectionOwner,
        public val actualOwner: ProjectionOwner,
    ) : WorkspaceFrameHandshakeViolation

    /** Frame type is illegal in the current handshake phase (e.g. `Ready(true)` without valid baseline or `Delta` before `Ready`). */
    public data class UnexpectedFrameOrder(
        public val phase: WorkspaceFrameHandshakePhase,
        public val receivedFrameType: String,
    ) : WorkspaceFrameHandshakeViolation

    /** `SnapshotChunk` or `SnapshotEnd` carried a different `snapshotId` than `SnapshotBegin`. */
    public data class SnapshotIdMismatch(
        public val expectedSnapshotId: String,
        public val actualSnapshotId: String,
    ) : WorkspaceFrameHandshakeViolation

    /** `SnapshotChunk.index` conflicted with or skipped the expected contiguous 0-based index. */
    public data class ChunkIndexConflictOrGap(
        public val expectedIndex: Int,
        public val actualIndex: Int,
    ) : WorkspaceFrameHandshakeViolation

    /** Cumulative active entries across snapshot chunks exceeded `maxActiveEntries`. */
    public data class ActiveSetExceedsLimit(
        public val count: Int,
        public val limit: Int,
    ) : WorkspaceFrameHandshakeViolation

    /** Same `AgentId` appeared in multiple chunks of the same snapshot. */
    public data class DuplicateActiveEntryInSnapshot(
        public val agentId: AgentId,
    ) : WorkspaceFrameHandshakeViolation

    /** `SnapshotEnd.baseCursor` disagreed with `SnapshotBegin.baseCursor`. */
    public data class SnapshotCursorMismatch(
        public val expectedBaseCursor: ObservationCursor,
        public val actualBaseCursor: ObservationCursor,
    ) : WorkspaceFrameHandshakeViolation

    /** `SnapshotEnd.watermark` disagreed with `SnapshotBegin.watermark`. */
    public data class SnapshotWatermarkMismatch(
        public val expectedWatermark: AgentWatermark,
        public val actualWatermark: AgentWatermark,
    ) : WorkspaceFrameHandshakeViolation

    /** `SnapshotEnd.chunkCount` disagreed with the number of chunks received. */
    public data class ChunkCountMismatch(
        public val expectedChunkCount: Int,
        public val actualChunkCount: Int,
    ) : WorkspaceFrameHandshakeViolation

    /** `SnapshotEnd.activeEntryCount` disagreed with the total active entries received across chunks. */
    public data class ActiveEntryCountMismatch(
        public val expectedActiveEntryCount: Int,
        public val actualActiveEntryCount: Int,
    ) : WorkspaceFrameHandshakeViolation

    /** `Ready.resumed` flag disagreed with whether a snapshot or resume handshake was in progress. */
    public data class UnexpectedReadyMode(
        public val expectedResumed: Boolean,
        public val actualResumed: Boolean,
    ) : WorkspaceFrameHandshakeViolation

    /** `Ready.cursor` disagreed with `baseCursor` (fresh/rebuild) or `expectedResumeCursor` (resume; never pre-confirms tail). */
    public data class ReadyCursorMismatch(
        public val expectedCursor: ObservationCursor,
        public val actualCursor: ObservationCursor,
    ) : WorkspaceFrameHandshakeViolation

    /** Post-Ready `Delta` cursor was not contiguous (`previousCursor == confirmedCursor`, `cursor == confirmedCursor + 1`). */
    public data class DiscontinuousDeltaCursor(
        public val expectedPreviousCursor: ObservationCursor,
        public val actualPreviousCursor: ObservationCursor,
        public val actualCursor: ObservationCursor,
    ) : WorkspaceFrameHandshakeViolation

    /** Post-Ready `Delta.oldH` disagreed with the last confirmed 8-lane `AgentWatermark`. */
    public data class WatermarkDiscontinuity(
        public val expectedOldH: AgentWatermark,
        public val actualOldH: AgentWatermark,
    ) : WorkspaceFrameHandshakeViolation

    /** Stream terminated with zero committed business frames (§4.3: unavailable). */
    public data object ZeroFrameEof : WorkspaceFrameHandshakeViolation

    /** Stream terminated before reaching [WorkspaceFrameHandshakePhase.Streaming] (e.g. missing `SnapshotEnd` or `Ready`). */
    public data class IncompleteHandshakeEof(
        public val phase: WorkspaceFrameHandshakePhase,
    ) : WorkspaceFrameHandshakeViolation
}

/** Pure result of validating one incoming [WorkspaceFrame] against [WorkspaceFrameHandshakeState] (non-wire). */
public sealed interface WorkspaceFrameHandshakeStepResult {
    public data class Accepted(
        public val nextState: WorkspaceFrameHandshakeState,
    ) : WorkspaceFrameHandshakeStepResult

    public data class Rejected(
        public val violation: WorkspaceFrameHandshakeViolation,
    ) : WorkspaceFrameHandshakeStepResult
}

/** Pure result of validating stream termination (EOF) for a G168 stream (non-wire). */
public sealed interface WorkspaceFrameHandshakeEndResult {
    public data object Valid : WorkspaceFrameHandshakeEndResult

    public data class Rejected(
        public val violation: WorkspaceFrameHandshakeViolation,
    ) : WorkspaceFrameHandshakeEndResult
}

/**
 * Validates a G168 `ObservationCursor.streamId` (`1..128` printable non-whitespace ASCII chars,
 * matching Cloud `WorkspaceReplayRing.isValidReplayStreamId`, §4.3).
 */
public expect fun isValidWorkspaceStreamId(streamId: String): Boolean

/** Validates a G168 baseline `snapshotId` (`1..128` printable non-whitespace ASCII chars, §4.3). */
public expect fun isValidWorkspaceSnapshotId(snapshotId: String): Boolean

/** Validates a G168 [ObservationCursor] (valid `streamId` and non-negative `offset`, §4.3). */
public expect fun isValidWorkspaceCursor(cursor: ObservationCursor): Boolean

/**
 * Validates a [WorkspaceSubscribeRequest] without throwing, returning `null` if [cursor] is
 * non-null and malformed (§4.3).
 */
public expect fun validateWorkspaceSubscribeRequestOrNull(
    cursor: ObservationCursor? = null,
): WorkspaceSubscribeRequest?

/**
 * Advances one G168 handshake & continuity state [state] by [frame], returning either the updated
 * [WorkspaceFrameHandshakeStepResult.Accepted] state or a deterministic
 * [WorkspaceFrameHandshakeStepResult.Rejected] violation without mutating [state] (§4.3).
 */
public expect fun advanceWorkspaceHandshake(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame,
): WorkspaceFrameHandshakeStepResult

/**
 * Validates G168 stream EOF against [state], rejecting zero-frame EOF and any incomplete handshake
 * phase prior to [WorkspaceFrameHandshakePhase.Streaming] (§4.3).
 */
public expect fun verifyWorkspaceStreamEnd(
    state: WorkspaceFrameHandshakeState,
): WorkspaceFrameHandshakeEndResult

private fun requireStrictlyAscendingUniqueAgentIds(
    agentIds: List<AgentId>,
    fieldName: String,
) {
    var previousId: Int? = null
    for (agentId in agentIds) {
        val currentId = agentId.value
        require(previousId == null || currentId > previousId) {
            "$fieldName must be strictly ascending and unique by agentId."
        }
        previousId = currentId
    }
}
