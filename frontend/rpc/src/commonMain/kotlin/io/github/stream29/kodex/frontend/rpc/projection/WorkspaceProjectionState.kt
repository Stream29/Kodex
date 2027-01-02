package io.github.stream29.kodex.frontend.rpc.projection

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailCommandBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AlignedAggregateResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayFourBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.InFlightPageRead
import io.github.stream29.kodex.app.sessioncatalog.contract.LocalMutationEpoch
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryCoverage
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceActiveAgentEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceRecoveryMarkers
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceScheduleRootReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTaskBucket
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot

/**
 * Single normalized personal Agent record held in [WorkspaceProjectionState.agents] (§1.5, §5.3, §6.1).
 *
 * - [durable] is the authoritative PG durable plane (`D`).
 * - [projection] pairs [durable] with a verified live plane (`L`) once confirmed; `null` strictly
 *   represents pending live turn discovery / unconfirmed termination (never fabricating `Idle`).
 * - [committedTurnClock] is PG's independent turn-issuance proof merged monotonically outside `D.durableVersion`.
 */
internal data class WorkspaceAgentRecord(
    val durable: DurableAgentState,
    val projection: AgentProjection? = null,
    val committedTurnClock: TurnClock = TurnClock(0L),
) {
    init {
        if (projection != null) {
            require(projection.durable == durable) {
                "WorkspaceAgentRecord.projection.durable must equal durable for agentId=${durable.identity.agentId}."
            }
        }
    }

    val identity: AgentIdentity
        get() = durable.identity

    val agentId: AgentId
        get() = durable.identity.agentId

    val live: LiveTurnState?
        get() = projection?.live

    val isLiveConfirmed: Boolean
        get() = projection != null

    val isActive: Boolean
        get() = projection?.live is LiveTurnState.Active

    val displayRunning: Boolean
        get() = (projection?.live is LiveTurnState.Active) || durable.awaitingEvent

    fun toAgentRead(): AgentRead = AgentRead(
        durable = durable,
        committedTurnClock = committedTurnClock,
    )

    fun toIdentifiedLiveOrNull(): IdentifiedLiveTurnState? =
        projection?.let { IdentifiedLiveTurnState(identity = durable.identity, state = it.live) }

    companion object {
        fun fromActiveEntry(entry: WorkspaceActiveAgentEntry): WorkspaceAgentRecord =
            WorkspaceAgentRecord(
                durable = entry.durable,
                projection = entry.toAgentProjection(),
                committedTurnClock = entry.committedTurnClock,
            )

        fun fromProjection(
            projection: AgentProjection,
            committedTurnClock: TurnClock = projection.live.turnClock,
        ): WorkspaceAgentRecord = WorkspaceAgentRecord(
            durable = projection.durable,
            projection = projection,
            committedTurnClock = committedTurnClock,
        )

        fun durableOnly(
            durable: DurableAgentState,
            committedTurnClock: TurnClock = TurnClock(0L),
        ): WorkspaceAgentRecord = WorkspaceAgentRecord(
            durable = durable,
            projection = null,
            committedTurnClock = committedTurnClock,
        )
    }
}

/** Orthogonal G36 environment reachability state derived independently of `DurableAgentState` (§1.6). */
internal enum class EnvironmentReachability {
    Unknown,
    Online,
    Offline,
    Revoked,
}

/** Orthogonal G36 environment inventory snapshot held independently from personal `H_agent` (§1.6, §6.1). */
internal data class WorkspaceEnvironmentState(
    val hasBaseline: Boolean = false,
    val descriptors: Map<EnvironmentId, EnvironmentDescriptor> = emptyMap(),
) {
    fun descriptorOrNull(environmentId: String): EnvironmentDescriptor? {
        if (!hasBaseline || environmentId.isBlank() || environmentId.length > 128) return null
        return descriptors[EnvironmentId(environmentId)]
    }

    fun reachabilityOf(environmentId: String): EnvironmentReachability {
        val descriptor = descriptorOrNull(environmentId) ?: return EnvironmentReachability.Unknown
        return when (descriptor.status) {
            EnvironmentStatus.Online -> EnvironmentReachability.Online
            EnvironmentStatus.Offline -> EnvironmentReachability.Offline
            EnvironmentStatus.Revoked -> EnvironmentReachability.Revoked
        }
    }
}

/**
 * Orthogonal tenant-scoped ACP resource catalog state tracked via [ResourceWatermark] (§1.6, §2.6, §6.1).
 * Never shares watermarks with personal `AgentWatermark` (`H_agent`) or blocks personal queries.
 */
internal data class WorkspaceAcpResourceState(
    val watermark: ResourceWatermark = ResourceWatermark.Zero,
    val hasBaseline: Boolean = false,
    val clients: List<AcpClientConfig> = emptyList(),
    val refreshRequired: Boolean = false,
)

/**
 * Normalized personal durable aggregate state aligned with `H_agent` (§5.1, §5.2, §6.1).
 *
 * Stores authoritative durable counts/aggregates only; live `ActiveSet` display corrections are
 * always derived through [WorkspaceAggregateCorrector] without mutating durable totals.
 */
internal data class WorkspaceDurableAggregatesState(
    val aligned: Boolean = false,
    val tasksByKey: Map<TasksAggregateKey, DurableBucketCounts> = emptyMap(),
    val sessionGroupsByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate> = emptyMap(),
    val completeSessionGroupKeys: Set<SessionGroupAggregateKey> = emptySet(),
    val invalidatedSessionGroupKeys: Set<SessionGroupAggregateKey> = emptySet(),
    val environmentSessionsByKey: Map<WorkspaceEnvironmentSessionKey, DurableEnvironmentSessionAggregate> = emptyMap(),
    val completeEnvironmentSessionKeys: Set<WorkspaceEnvironmentSessionKey> = emptySet(),
    val invalidatedEnvironmentSessionKeys: Set<WorkspaceEnvironmentSessionKey> = emptySet(),
    val subagentParentsById: Map<AgentId, DurableSubagentParentAggregate> = emptyMap(),
    val scheduleRootsById: Map<AgentId, WorkspaceScheduleRootReplacement.Scheduled> = emptyMap(),
    val scheduleEnvironmentsById: Map<String, DurableScheduleEnvironmentAggregate> = emptyMap(),
)

/**
 * Strongly-typed wrapper over one personal durable query partition coverage (§5.4, §5.6, §6.1).
 *
 * Stores only canonical IDs, frozen sort keys, segment bounds, `pageInfo`, and personal `cut`
 * (`AgentWatermark`), never duplicating writable Agent bodies.
 */
internal sealed interface WorkspaceQueryPartitionCoverage {
    val queryKey: PersonalQueryKey
    val cut: AgentWatermark
    val bindingToken: Long
    val retention: CatalogPartitionRetention
    val prefixComplete: Boolean

    fun withRetention(newRetention: CatalogPartitionRetention): WorkspaceQueryPartitionCoverage

    fun withPrefixComplete(complete: Boolean): WorkspaceQueryPartitionCoverage

    data class Tasks(
        val coverage: PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        override val retention: CatalogPartitionRetention = CatalogPartitionRetention(),
        override val prefixComplete: Boolean = true,
    ) : WorkspaceQueryPartitionCoverage {
        init {
            require(coverage.queryKey is PersonalQueryKey.TasksPartition) {
                "Tasks coverage requires PersonalQueryKey.TasksPartition (got ${coverage.queryKey})."
            }
        }

        override val queryKey: PersonalQueryKey.TasksPartition
            get() = coverage.queryKey as PersonalQueryKey.TasksPartition

        override val cut: AgentWatermark
            get() = coverage.cut

        override val bindingToken: Long
            get() = coverage.bindingToken

        override fun withRetention(newRetention: CatalogPartitionRetention): Tasks =
            copy(retention = newRetention)

        override fun withPrefixComplete(complete: Boolean): Tasks =
            copy(prefixComplete = complete)
    }

    data class SessionGroups(
        val coverage: PersonalQueryCoverage<AgentCwd, DurableSortKey.SessionGroupHeadKey>,
        override val retention: CatalogPartitionRetention = CatalogPartitionRetention(),
        override val prefixComplete: Boolean = true,
    ) : WorkspaceQueryPartitionCoverage {
        init {
            require(coverage.queryKey is PersonalQueryKey.SessionGroups) {
                "SessionGroups coverage requires PersonalQueryKey.SessionGroups (got ${coverage.queryKey})."
            }
        }

        override val queryKey: PersonalQueryKey.SessionGroups
            get() = coverage.queryKey as PersonalQueryKey.SessionGroups

        override val cut: AgentWatermark
            get() = coverage.cut

        override val bindingToken: Long
            get() = coverage.bindingToken

        override fun withRetention(newRetention: CatalogPartitionRetention): SessionGroups =
            copy(retention = newRetention)

        override fun withPrefixComplete(complete: Boolean): SessionGroups =
            copy(prefixComplete = complete)
    }

    data class SessionGroupPage(
        val coverage: PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        override val retention: CatalogPartitionRetention = CatalogPartitionRetention(),
        override val prefixComplete: Boolean = true,
    ) : WorkspaceQueryPartitionCoverage {
        init {
            require(coverage.queryKey is PersonalQueryKey.SessionGroupPage) {
                "SessionGroupPage coverage requires PersonalQueryKey.SessionGroupPage (got ${coverage.queryKey})."
            }
        }

        override val queryKey: PersonalQueryKey.SessionGroupPage
            get() = coverage.queryKey as PersonalQueryKey.SessionGroupPage

        override val cut: AgentWatermark
            get() = coverage.cut

        override val bindingToken: Long
            get() = coverage.bindingToken

        override fun withRetention(newRetention: CatalogPartitionRetention): SessionGroupPage =
            copy(retention = newRetention)

        override fun withPrefixComplete(complete: Boolean): SessionGroupPage =
            copy(prefixComplete = complete)
    }

    data class SubagentsHistory(
        val coverage: PersonalQueryCoverage<AgentId, DurableSortKey.ActivityAtDescAgentKey>,
        override val retention: CatalogPartitionRetention = CatalogPartitionRetention(),
        override val prefixComplete: Boolean = true,
    ) : WorkspaceQueryPartitionCoverage {
        init {
            require(coverage.queryKey is PersonalQueryKey.SubagentsHistory) {
                "SubagentsHistory coverage requires PersonalQueryKey.SubagentsHistory (got ${coverage.queryKey})."
            }
        }

        override val queryKey: PersonalQueryKey.SubagentsHistory
            get() = coverage.queryKey as PersonalQueryKey.SubagentsHistory

        override val cut: AgentWatermark
            get() = coverage.cut

        override val bindingToken: Long
            get() = coverage.bindingToken

        override fun withRetention(newRetention: CatalogPartitionRetention): SubagentsHistory =
            copy(retention = newRetention)

        override fun withPrefixComplete(complete: Boolean): SubagentsHistory =
            copy(prefixComplete = complete)
    }

    data class Schedules(
        val coverage: PersonalQueryCoverage<Long, DurableSortKey.ScheduleIdAscKey>,
        override val retention: CatalogPartitionRetention = CatalogPartitionRetention(),
        override val prefixComplete: Boolean = true,
    ) : WorkspaceQueryPartitionCoverage {
        init {
            require(coverage.queryKey is PersonalQueryKey.Schedules) {
                "Schedules coverage requires PersonalQueryKey.Schedules (got ${coverage.queryKey})."
            }
        }

        override val queryKey: PersonalQueryKey.Schedules
            get() = coverage.queryKey as PersonalQueryKey.Schedules

        override val cut: AgentWatermark
            get() = coverage.cut

        override val bindingToken: Long
            get() = coverage.bindingToken

        override fun withRetention(newRetention: CatalogPartitionRetention): Schedules =
            copy(retention = newRetention)

        override fun withPrefixComplete(complete: Boolean): Schedules =
            copy(prefixComplete = complete)
    }
}

/**
 * Strongly-typed in-flight personal page read slot bundling registration, concurrent delta buffer,
 * and optional deferred reply waiting for `H_agent >= Hq` (§5.3, §5.5, §6.1).
 *
 * Deferred entity payloads stay strictly isolated inside this slot until `H_agent` covers `Hq`,
 * preventing future `D` states from leaking into [WorkspaceProjectionState.agents] early.
 */
internal sealed interface WorkspaceInFlightPageEntry {
    val queryKey: PersonalQueryKey
    val bindingToken: Long
    val localMutationEpoch: LocalMutationEpoch
    val minWatermark: AgentWatermark
    val startCursor: ObservationCursor
    val hasDeferredReply: Boolean
    val maxEntries: Int
    val pendingRetention: CatalogPartitionRetention?

    data class Tasks(
        val read: InFlightPageRead<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        val deltaBuffer: InFlightPageDeltaBuffer<AgentId, DurableSortKey.UpdatedAtDescAgentKey> =
            InFlightPageDeltaBuffer(),
        val deferredReply: DeferredPageReply<AgentId, DurableSortKey.UpdatedAtDescAgentKey>? = null,
        val deferredAgentReads: Map<AgentId, AgentRead> = emptyMap(),
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val pendingRetention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageEntry {
        init {
            require(read.queryKey is PersonalQueryKey.TasksPartition) {
                "Tasks in-flight read requires PersonalQueryKey.TasksPartition."
            }
        }

        override val queryKey: PersonalQueryKey.TasksPartition
            get() = read.queryKey as PersonalQueryKey.TasksPartition

        override val bindingToken: Long get() = read.registration.bindingToken
        override val localMutationEpoch: LocalMutationEpoch get() = read.registration.localMutationEpoch
        override val minWatermark: AgentWatermark get() = read.registration.minWatermark
        override val startCursor: ObservationCursor get() = read.registration.startCursor
        override val hasDeferredReply: Boolean get() = deferredReply != null
    }

    data class SessionGroups(
        val read: InFlightPageRead<AgentCwd, DurableSortKey.SessionGroupHeadKey>,
        val deltaBuffer: InFlightPageDeltaBuffer<AgentCwd, DurableSortKey.SessionGroupHeadKey> =
            InFlightPageDeltaBuffer(),
        val deferredReply: DeferredPageReply<AgentCwd, DurableSortKey.SessionGroupHeadKey>? = null,
        val deferredGroupAggregates: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate> = emptyMap(),
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val pendingRetention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageEntry {
        init {
            require(read.queryKey is PersonalQueryKey.SessionGroups) {
                "SessionGroups in-flight read requires PersonalQueryKey.SessionGroups."
            }
        }

        override val queryKey: PersonalQueryKey.SessionGroups
            get() = read.queryKey as PersonalQueryKey.SessionGroups

        override val bindingToken: Long get() = read.registration.bindingToken
        override val localMutationEpoch: LocalMutationEpoch get() = read.registration.localMutationEpoch
        override val minWatermark: AgentWatermark get() = read.registration.minWatermark
        override val startCursor: ObservationCursor get() = read.registration.startCursor
        override val hasDeferredReply: Boolean get() = deferredReply != null
    }

    data class SessionGroupPage(
        val read: InFlightPageRead<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        val deltaBuffer: InFlightPageDeltaBuffer<AgentId, DurableSortKey.UpdatedAtDescAgentKey> =
            InFlightPageDeltaBuffer(),
        val deferredReply: DeferredPageReply<AgentId, DurableSortKey.UpdatedAtDescAgentKey>? = null,
        val deferredAgentReads: Map<AgentId, AgentRead> = emptyMap(),
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val pendingRetention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageEntry {
        init {
            require(read.queryKey is PersonalQueryKey.SessionGroupPage) {
                "SessionGroupPage in-flight read requires PersonalQueryKey.SessionGroupPage."
            }
        }

        override val queryKey: PersonalQueryKey.SessionGroupPage
            get() = read.queryKey as PersonalQueryKey.SessionGroupPage

        override val bindingToken: Long get() = read.registration.bindingToken
        override val localMutationEpoch: LocalMutationEpoch get() = read.registration.localMutationEpoch
        override val minWatermark: AgentWatermark get() = read.registration.minWatermark
        override val startCursor: ObservationCursor get() = read.registration.startCursor
        override val hasDeferredReply: Boolean get() = deferredReply != null
    }

    data class SubagentsHistory(
        val read: InFlightPageRead<AgentId, DurableSortKey.ActivityAtDescAgentKey>,
        val deltaBuffer: InFlightPageDeltaBuffer<AgentId, DurableSortKey.ActivityAtDescAgentKey> =
            InFlightPageDeltaBuffer(),
        val deferredReply: DeferredPageReply<AgentId, DurableSortKey.ActivityAtDescAgentKey>? = null,
        val deferredAgentReads: Map<AgentId, AgentRead> = emptyMap(),
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val pendingRetention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageEntry {
        init {
            require(read.queryKey is PersonalQueryKey.SubagentsHistory) {
                "SubagentsHistory in-flight read requires PersonalQueryKey.SubagentsHistory."
            }
        }

        override val queryKey: PersonalQueryKey.SubagentsHistory
            get() = read.queryKey as PersonalQueryKey.SubagentsHistory

        override val bindingToken: Long get() = read.registration.bindingToken
        override val localMutationEpoch: LocalMutationEpoch get() = read.registration.localMutationEpoch
        override val minWatermark: AgentWatermark get() = read.registration.minWatermark
        override val startCursor: ObservationCursor get() = read.registration.startCursor
        override val hasDeferredReply: Boolean get() = deferredReply != null
    }

    data class Schedules(
        val read: InFlightPageRead<Long, DurableSortKey.ScheduleIdAscKey>,
        val deltaBuffer: InFlightPageDeltaBuffer<Long, DurableSortKey.ScheduleIdAscKey> =
            InFlightPageDeltaBuffer(),
        val deferredReply: DeferredPageReply<Long, DurableSortKey.ScheduleIdAscKey>? = null,
        val deferredSchedules: Map<Long, ScheduleProjection> = emptyMap(),
        val deferredRootReads: Map<AgentId, AgentRead> = emptyMap(),
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val pendingRetention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageEntry {
        init {
            require(read.queryKey is PersonalQueryKey.Schedules) {
                "Schedules in-flight read requires PersonalQueryKey.Schedules."
            }
        }

        override val queryKey: PersonalQueryKey.Schedules
            get() = read.queryKey as PersonalQueryKey.Schedules

        override val bindingToken: Long get() = read.registration.bindingToken
        override val localMutationEpoch: LocalMutationEpoch get() = read.registration.localMutationEpoch
        override val minWatermark: AgentWatermark get() = read.registration.minWatermark
        override val startCursor: ObservationCursor get() = read.registration.startCursor
        override val hasDeferredReply: Boolean get() = deferredReply != null
    }
}

/**
 * Personal A52 (`AgentDetailFrame`) observation coverage for one personal Agent (§4.4, §6.1).
 *
 * Keeps observation demand alive for `foreground || pendingBarriers.isNotEmpty()`, never reuses
 * cached frames across observation rounds, and delegates ACP option freshness strictly to
 * [PersonalAcpOptionsState].
 */
internal data class WorkspaceDetailCoverageEntry(
    val agentId: AgentId,
    val foreground: Boolean = false,
    val activeRoundToken: Long? = null,
    val streamState: AgentDetailStreamState? = null,
    val acpOptions: PersonalAcpOptionsState = PersonalAcpOptionsState(),
    val acpOptionsRefreshRequired: Boolean = false,
    val pendingBarriers: Map<String, AgentDetailCommandBarrier> = emptyMap(),
    val lastBarrierDecisions: Map<String, AgentDetailBarrierDecision> = emptyMap(),
) {
    val shouldObserve: Boolean
        get() = foreground || pendingBarriers.isNotEmpty()
}

/**
 * Strictly isolated non-personal target projection state driven by A72 (`AgentStateFrame`) and
 * optional manager-scoped G106 direct-child read-only snapshots (§1.2, §4.5, §6.1).
 *
 * Never mixes into personal [WorkspaceProjectionState.agents], [WorkspaceProjectionState.activeSet],
 * personal `H_agent`, or personal `G121` batch loads.
 */
internal data class NonPersonalTargetEntry(
    val agentId: AgentId,
    val streamState: AgentStateStreamState,
    val childrenInvalidated: Boolean = false,
    val managerDirectChildren: SubagentsSnapshot? = null,
    val terminalStop: WorkspaceTerminalStop? = null,
) {
    init {
        require(streamState.binding.targetAgentId == agentId) {
            "NonPersonalTargetEntry.agentId ($agentId) must match streamState target (${streamState.binding.targetAgentId})."
        }
    }

    val projection: AgentProjection?
        get() = (streamState as? AgentStateStreamState.Ready)?.projection

    val isDeleted: Boolean
        get() = streamState is AgentStateStreamState.TargetDeleted
}

/** Authorization domain of a workspace tab (§1.2, §4.5, §6.3). */
internal enum class WorkspaceTabScope {
    Personal,
    NonPersonal,
}

/** Per-tab load disposition; [Missing] is strictly tab-local and never creates a global deletion barrier (§6.3). */
internal enum class WorkspaceTabLoadStatus {
    Loading,
    Ready,
    Missing,
    Failed,
}

/**
 * Lightweight normalized tab descriptor referencing an entity solely by [agentId] and [scope] (§6.1, §6.3).
 * Never duplicates writable Agent projection payloads.
 */
internal data class WorkspaceTabEntry(
    val tabId: String,
    val agentId: AgentId,
    val scope: WorkspaceTabScope,
    val status: WorkspaceTabLoadStatus = WorkspaceTabLoadStatus.Loading,
    val isActiveTab: Boolean = false,
    val lastErrorDetail: String? = null,
) {
    init {
        require(tabId.isNotBlank()) { "WorkspaceTabEntry.tabId must not be blank." }
    }
}

/**
 * Staged G168 baseline accumulator populated across `SnapshotBegin -> SnapshotChunk* -> SnapshotEnd`
 * and committed atomically ONLY when matching `Ready(baseCursor, resumed = false)` arrives (§4.3, §6.2).
 */
internal data class StagedWorkspaceSnapshot(
    val snapshotId: String,
    val baseCursor: ObservationCursor,
    val watermark: AgentWatermark,
    val liveBaselineMode: LiveBaselineMode,
    val recoveryMarkers: WorkspaceRecoveryMarkers,
    val activeEntries: Map<AgentId, WorkspaceActiveAgentEntry> = emptyMap(),
    val chunkCount: Int = 0,
    val sealed: Boolean = false,
) {
    init {
        require(chunkCount >= 0) { "StagedWorkspaceSnapshot.chunkCount must be non-negative." }
    }
}

/**
 * G168 personal-workspace transport & continuity state reusing [WorkspaceConnectionPhase] (§4.3, §6.1, §6.2).
 */
internal data class WorkspaceConnectionState(
    val phase: WorkspaceConnectionPhase = WorkspaceConnectionPhase.Closed,
    val handshake: WorkspaceFrameHandshakeState? = null,
    val stagedSnapshot: StagedWorkspaceSnapshot? = null,
    val confirmedCursor: ObservationCursor? = null,
    val confirmedWatermark: AgentWatermark = AgentWatermark.Zero,
    val liveBaselineMode: LiveBaselineMode? = null,
    val recoveryMarkers: WorkspaceRecoveryMarkers = WorkspaceRecoveryMarkers(),
    val liveDiscoveryConfirmed: Boolean = false,
    val replayContinuous: Boolean = false,
    val oldBindingsRevokedAndBaselineReplaced: Boolean = false,
    val baselineEpoch: Long = 0L,
    val bindingToken: Long = 0L,
    val lastResyncReason: ProjectionResyncReason? = null,
    val terminalStop: WorkspaceTerminalStop? = null,
) {
    init {
        require(baselineEpoch >= 0L) { "WorkspaceConnectionState.baselineEpoch must be non-negative." }
        require(bindingToken >= 0L) { "WorkspaceConnectionState.bindingToken must be non-negative." }
    }

    /** True iff cold-entity live discovery is confirmed globally and for [agentId] specifically (§3.3, §5.3 step 6). */
    fun isLiveDiscoveryConfirmedFor(agentId: AgentId): Boolean =
        liveDiscoveryConfirmed &&
            !recoveryMarkers.liveObservationPaused &&
            agentId !in recoveryMarkers.unconfirmedTurnAgentIds
}

/**
 * Single normalized immutable state for the frontend personal workspace projection store (§6.1).
 *
 * All UI views (Tasks, Sessions, Subagents, Schedules, Tabs, Detail, Non-Personal) project from
 * this single snapshot with zero duplicate writable Agent copies.
 */
internal data class WorkspaceProjectionState(
    val owner: ProjectionOwner? = null,
    val agents: Map<AgentId, WorkspaceAgentRecord> = emptyMap(),
    val activeSet: Set<AgentId> = emptySet(),
    val schedules: Map<Long, ScheduleProjection> = emptyMap(),
    val environments: WorkspaceEnvironmentState = WorkspaceEnvironmentState(),
    val acpResources: WorkspaceAcpResourceState = WorkspaceAcpResourceState(),
    val durableAggregates: WorkspaceDurableAggregatesState = WorkspaceDurableAggregatesState(),
    val queryCoverage: Map<PersonalQueryKey, WorkspaceQueryPartitionCoverage> = emptyMap(),
    val detailCoverage: Map<AgentId, WorkspaceDetailCoverageEntry> = emptyMap(),
    val nonPersonalTargets: Map<AgentId, NonPersonalTargetEntry> = emptyMap(),
    val tabs: Map<String, WorkspaceTabEntry> = emptyMap(),
    val deletionBarriers: Map<DeletionBarrierTarget, DeletionBarrier> = emptyMap(),
    val localMutationEpoch: LocalMutationEpoch = LocalMutationEpoch.Initial,
    val inFlightPageReads: Map<PersonalQueryKey, WorkspaceInFlightPageEntry> = emptyMap(),
    val connection: WorkspaceConnectionState = WorkspaceConnectionState(),
) {
    init {
        for (activeId in activeSet) {
            val record = agents[activeId]
            require(record != null && record.isActive) {
                "WorkspaceProjectionState.activeSet contains $activeId without an active record in agents."
            }
        }
    }

    /** Active personal [AgentProjection] entries aligned with [activeSet]. */
    fun activeProjections(): List<AgentProjection> =
        activeSet.mapNotNull { id -> agents[id]?.projection }

    /** All personal [AgentProjection] entries that currently have a confirmed live plane (`L`). */
    fun confirmedAgentProjectionsById(): Map<AgentId, AgentProjection> =
        buildMap(agents.size) {
            for ((id, record) in agents) {
                val projection = record.projection ?: continue
                put(id, projection)
            }
        }

    /**
     * Exact reachable personal Agent ID set per §6.1:
     * `Tabs ∪ loaded QueryCoverage ∪ Schedules.rootAgentId ∪ required parent/root ∪ ActiveSet`.
     */
    fun reachableAgentIds(): Set<AgentId> {
        val reachable = LinkedHashSet<AgentId>()
        for (tab in tabs.values) {
            if (tab.scope == WorkspaceTabScope.Personal) {
                reachable.add(tab.agentId)
            }
        }
        for (partition in queryCoverage.values) {
            when (partition) {
                is WorkspaceQueryPartitionCoverage.Tasks -> {
                    for (entry in partition.coverage.entries) reachable.add(entry.id)
                }
                is WorkspaceQueryPartitionCoverage.SessionGroupPage -> {
                    for (entry in partition.coverage.entries) reachable.add(entry.id)
                }
                is WorkspaceQueryPartitionCoverage.SubagentsHistory -> {
                    reachable.add(partition.queryKey.parentAgentId)
                    for (entry in partition.coverage.entries) reachable.add(entry.id)
                }
                is WorkspaceQueryPartitionCoverage.Schedules -> {
                    partition.queryKey.rootAgentId?.let { reachable.add(it) }
                    for (entry in partition.coverage.entries) {
                        schedules[entry.id]?.rootAgentId?.let { reachable.add(it) }
                    }
                }
                is WorkspaceQueryPartitionCoverage.SessionGroups -> Unit
            }
        }
        for (schedule in schedules.values) {
            reachable.add(schedule.rootAgentId)
        }
        reachable.addAll(activeSet)
        return expandRequiredParentAndRootClosure(reachable, agents)
    }

    /**
     * Protected personal Agent IDs excluded from the 2048 catalog page trim budget (§5.6):
     * `Personal Tabs ∪ ActiveSet ∪ Schedules.rootAgentId ∪ required parent/root`.
     */
    fun protectedCatalogAgentIds(): Set<AgentId> {
        val protectedSeeds = LinkedHashSet<AgentId>()
        for (tab in tabs.values) {
            if (tab.scope == WorkspaceTabScope.Personal) {
                protectedSeeds.add(tab.agentId)
            }
        }
        for (schedule in schedules.values) {
            protectedSeeds.add(schedule.rootAgentId)
        }
        protectedSeeds.addAll(activeSet)
        return expandRequiredParentAndRootClosure(protectedSeeds, agents)
    }

    /**
     * Releases unreachable cold entities from [agents] strictly according to [reachableAgentIds] (§6.1).
     * Never evicts entries in [activeSet] or any reachable parent/root/tab/schedule/coverage entity.
     */
    fun gcUnreachableColdAgents(): Pair<WorkspaceProjectionState, Set<AgentId>> {
        if (agents.isEmpty()) return this to emptySet()
        val reachable = reachableAgentIds()
        var evicted: MutableSet<AgentId>? = null
        val retained = LinkedHashMap<AgentId, WorkspaceAgentRecord>(agents.size)
        for ((id, record) in agents) {
            if (id in reachable) {
                retained[id] = record
            } else {
                if (evicted == null) evicted = LinkedHashSet()
                evicted.add(id)
            }
        }
        if (evicted == null) return this to emptySet()
        return copy(agents = retained) to evicted
    }

    /** Derives live-corrected Tasks four-bucket counts via [WorkspaceAggregateCorrector] (§5.1, §5.2). */
    fun displayTasksFourBuckets(
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        environmentId: String? = null,
    ): AlignedAggregateResult<DisplayFourBucketCounts> =
        WorkspaceAggregateCorrector.correctTasksFourBucketsAligned(
            durableByKey = durableAggregates.tasksByKey,
            activeAgents = activeProjections(),
            aligned = durableAggregates.aligned,
            filter = filter,
            environmentId = environmentId,
        )

    /** Derives live-corrected Sessions group display aggregate via [WorkspaceAggregateCorrector] (§5.2). */
    fun displaySessionGroupAggregate(
        cwd: AgentCwd,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): AlignedAggregateResult<DisplaySessionGroupAggregate> =
        WorkspaceAggregateCorrector.correctSessionGroupAggregateAligned(
            cwd = cwd,
            durableByKey = durableAggregates.sessionGroupsByKey,
            activeAgents = activeProjections(),
            filter = filter,
            aligned = durableAggregates.aligned,
        )

    /** Derives live-corrected Sessions environment parent aggregate via [WorkspaceAggregateCorrector] (§5.2). */
    fun displayEnvironmentSessionAggregate(
        environmentId: String,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): AlignedAggregateResult<DisplayEnvironmentSessionAggregate> =
        WorkspaceAggregateCorrector.correctEnvironmentSessionAggregateAligned(
            environmentId = environmentId,
            durableByKey = durableAggregates.environmentSessionsByKey,
            activeAgents = activeProjections(),
            filter = filter,
            aligned = durableAggregates.aligned,
        )

    /** Derives live-corrected Subagents direct-parent aggregate via [WorkspaceAggregateCorrector] (§5.2, §6.3). */
    fun displaySubagentParentAggregate(
        parentAgentId: AgentId,
    ): AlignedAggregateResult<DisplaySubagentParentAggregate> =
        WorkspaceAggregateCorrector.correctSubagentParentAggregateAligned(
            parentAgentId = parentAgentId,
            durableAggregate = durableAggregates.subagentParentsById[parentAgentId]
                ?: DurableSubagentParentAggregate.Zero,
            activeAgents = activeProjections(),
            aligned = durableAggregates.aligned,
        )

    /** Derives live-corrected Schedules environment parent aggregate via [WorkspaceAggregateCorrector] (§5.2). */
    fun displayScheduleEnvironmentAggregate(
        environmentId: String,
    ): AlignedAggregateResult<DisplayScheduleEnvironmentAggregate> =
        WorkspaceAggregateCorrector.correctScheduleEnvironmentAggregateAligned(
            environmentId = environmentId,
            durableAggregate = durableAggregates.scheduleEnvironmentsById[environmentId]
                ?: DurableScheduleEnvironmentAggregate.Zero,
            activeAgents = activeProjections(),
            aligned = durableAggregates.aligned,
        )

    /** Derives personal direct subagents (`required ∪ history`) via [WorkspaceAggregateCorrector] (§6.3). */
    fun directSubagentsFor(parentAgentId: AgentId): PersonalDirectSubagentsDerivation {
        val historyPartition = queryCoverage[PersonalQueryKey.SubagentsHistory(parentAgentId)]
            as? WorkspaceQueryPartitionCoverage.SubagentsHistory
        return WorkspaceAggregateCorrector.derivePersonalDirectSubagents(
            parentAgentId = parentAgentId,
            activeAgents = activeProjections(),
            historyEntries = historyPartition?.coverage?.entries.orEmpty(),
            agentsById = confirmedAgentProjectionsById(),
        )
    }

    /**
     * Derives `hiddenIdleCount` strictly from authoritative live-corrected Idle total minus loaded
     * distinct Idle IDs (§6.3); returns `null` when durable aggregates are not yet aligned.
     */
    fun hiddenIdleCount(
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        environmentId: String? = null,
    ): Long? {
        val displayCounts = when (val result = displayTasksFourBuckets(filter, environmentId)) {
            is AlignedAggregateResult.Exact -> result.value
            is AlignedAggregateResult.Unaligned -> return null
        }
        val partitionKey = PersonalQueryKey.TasksPartition(
            bucket = TaskSessionStatus.Idle,
            filter = filter,
            environmentId = environmentId,
        )
        val idlePartition = queryCoverage[partitionKey] as? WorkspaceQueryPartitionCoverage.Tasks
        val loadedDistinctIdleIds = LinkedHashSet<AgentId>()
        if (idlePartition != null) {
            for (entry in idlePartition.coverage.entries) {
                val record = agents[entry.id] ?: continue
                val projection = record.projection
                if (projection != null) {
                    if (projection.displayTaskBucket() == TaskSessionStatus.Idle) {
                        loadedDistinctIdleIds.add(entry.id)
                    }
                } else if (record.durable.identity.isRoot &&
                    !record.durable.hasPendingAsk &&
                    !record.durable.awaitingEvent &&
                    !record.durable.hasError
                ) {
                    loadedDistinctIdleIds.add(entry.id)
                }
            }
        }
        return WorkspaceAggregateCorrector.computeHiddenIdleCount(
            displayCounts = displayCounts,
            loadedDistinctIdleIds = loadedDistinctIdleIds,
        )
    }

    companion object {
        val Empty: WorkspaceProjectionState = WorkspaceProjectionState()

        fun forOwner(owner: ProjectionOwner): WorkspaceProjectionState =
            WorkspaceProjectionState(owner = owner)
    }
}

private fun expandRequiredParentAndRootClosure(
    seeds: Set<AgentId>,
    agents: Map<AgentId, WorkspaceAgentRecord>,
): Set<AgentId> {
    if (seeds.isEmpty()) return emptySet()
    val closed = LinkedHashSet<AgentId>(seeds.size)
    val queue = ArrayDeque<AgentId>(seeds.size)
    for (seed in seeds) {
        if (closed.add(seed)) queue.addLast(seed)
    }
    while (queue.isNotEmpty()) {
        val currentId = queue.removeFirst()
        val identity = agents[currentId]?.identity ?: continue
        if (closed.add(identity.rootAgentId)) {
            queue.addLast(identity.rootAgentId)
        }
        val parentId = identity.parentAgentId
        if (parentId != null && closed.add(parentId)) {
            queue.addLast(parentId)
        }
    }
    return closed
}
