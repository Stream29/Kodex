package io.github.stream29.kodex.frontend.rpc.projection

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailAcpOptionsTransition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailCommandBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentLanePosition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.InFlightPageRead
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.PageReadInvalidationReason
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceDurableAggregateReplacements
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot

/** Subscription handshake mode used when opening a new G168 attempt (§4.3). */
internal sealed interface WorkspaceSubscribeMode {
    /** Fresh subscribe (`cursor = null`) accepting optional leading `Resync` then `SnapshotBegin ...`. */
    data object Fresh : WorkspaceSubscribeMode

    /** Resume subscribe (`cursor = requestCursor`) accepting `Ready(requestCursor, true)` or `Resync`. */
    data class Resume(
        val requestCursor: ObservationCursor,
    ) : WorkspaceSubscribeMode

    /** Strict baseline subscribe expecting `SnapshotBegin` (optionally preceded by `Resync`). */
    data class InitialBaseline(
        val expectPrecedingResync: Boolean = false,
    ) : WorkspaceSubscribeMode
}

/** Strongly-typed registration payload for a personal pagination read `R` (§5.3, §5.5). */
internal sealed interface WorkspaceInFlightPageRegistration {
    val queryKey: PersonalQueryKey
    val maxEntries: Int
    val retention: CatalogPartitionRetention?

    data class Tasks(
        val read: InFlightPageRead<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val retention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageRegistration {
        override val queryKey: PersonalQueryKey.TasksPartition
            get() = read.queryKey as PersonalQueryKey.TasksPartition
    }

    data class SessionGroups(
        val read: InFlightPageRead<AgentCwd, DurableSortKey.SessionGroupHeadKey>,
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val retention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageRegistration {
        override val queryKey: PersonalQueryKey.SessionGroups
            get() = read.queryKey as PersonalQueryKey.SessionGroups
    }

    data class SessionGroupPage(
        val read: InFlightPageRead<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val retention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageRegistration {
        override val queryKey: PersonalQueryKey.SessionGroupPage
            get() = read.queryKey as PersonalQueryKey.SessionGroupPage
    }

    data class SubagentsHistory(
        val read: InFlightPageRead<AgentId, DurableSortKey.ActivityAtDescAgentKey>,
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val retention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageRegistration {
        override val queryKey: PersonalQueryKey.SubagentsHistory
            get() = read.queryKey as PersonalQueryKey.SubagentsHistory
    }

    data class Schedules(
        val read: InFlightPageRead<Long, DurableSortKey.ScheduleIdAscKey>,
        override val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
        override val retention: CatalogPartitionRetention? = null,
    ) : WorkspaceInFlightPageRegistration {
        override val queryKey: PersonalQueryKey.Schedules
            get() = read.queryKey as PersonalQueryKey.Schedules
    }
}

/** Strongly-typed personal pagination reply payload paired with its primary-RR personal cut `Hq` (§5.3, §5.4). */
internal sealed interface WorkspacePageReadReply {
    val queryKey: PersonalQueryKey
    val pageCut: AgentWatermark
    val bindingToken: Long

    data class Tasks(
        val read: InFlightPageRead<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        val entries: List<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>,
        val agentReads: Map<AgentId, AgentRead>,
        val nextPageInfo: QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>,
        override val pageCut: AgentWatermark,
    ) : WorkspacePageReadReply {
        override val queryKey: PersonalQueryKey.TasksPartition
            get() = read.queryKey as PersonalQueryKey.TasksPartition
        override val bindingToken: Long get() = read.registration.bindingToken
    }

    data class SessionGroups(
        val read: InFlightPageRead<AgentCwd, DurableSortKey.SessionGroupHeadKey>,
        val entries: List<QueryPrefixEntry<AgentCwd, DurableSortKey.SessionGroupHeadKey>>,
        val groupAggregates: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate> = emptyMap(),
        val nextPageInfo: QueryPageInfo<DurableSortKey.SessionGroupHeadKey>,
        override val pageCut: AgentWatermark,
    ) : WorkspacePageReadReply {
        override val queryKey: PersonalQueryKey.SessionGroups
            get() = read.queryKey as PersonalQueryKey.SessionGroups
        override val bindingToken: Long get() = read.registration.bindingToken
    }

    data class SessionGroupPage(
        val read: InFlightPageRead<AgentId, DurableSortKey.UpdatedAtDescAgentKey>,
        val entries: List<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>,
        val agentReads: Map<AgentId, AgentRead>,
        val nextPageInfo: QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>,
        override val pageCut: AgentWatermark,
    ) : WorkspacePageReadReply {
        override val queryKey: PersonalQueryKey.SessionGroupPage
            get() = read.queryKey as PersonalQueryKey.SessionGroupPage
        override val bindingToken: Long get() = read.registration.bindingToken
    }

    data class SubagentsHistory(
        val read: InFlightPageRead<AgentId, DurableSortKey.ActivityAtDescAgentKey>,
        val entries: List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>,
        val agentReads: Map<AgentId, AgentRead>,
        val nextPageInfo: QueryPageInfo<DurableSortKey.ActivityAtDescAgentKey>,
        override val pageCut: AgentWatermark,
    ) : WorkspacePageReadReply {
        override val queryKey: PersonalQueryKey.SubagentsHistory
            get() = read.queryKey as PersonalQueryKey.SubagentsHistory
        override val bindingToken: Long get() = read.registration.bindingToken
    }

    data class Schedules(
        val read: InFlightPageRead<Long, DurableSortKey.ScheduleIdAscKey>,
        val entries: List<QueryPrefixEntry<Long, DurableSortKey.ScheduleIdAscKey>>,
        val schedules: Map<Long, ScheduleProjection>,
        val rootReads: Map<AgentId, AgentRead> = emptyMap(),
        val nextPageInfo: QueryPageInfo<DurableSortKey.ScheduleIdAscKey>,
        override val pageCut: AgentWatermark,
    ) : WorkspacePageReadReply {
        override val queryKey: PersonalQueryKey.Schedules
            get() = read.queryKey as PersonalQueryKey.Schedules
        override val bindingToken: Long get() = read.registration.bindingToken
    }
}

/**
 * Closed set of pure deterministic state-transition actions accepted by [WorkspaceProjectionReducer] (§6.1–§6.4).
 */
internal sealed interface WorkspaceProjectionAction {
    // --- Workspace owner & G168 connection lifecycle ---

    /** Binds or rotates the authenticated personal workspace owner, clearing any prior owner's state. */
    data class BindOwner(
        val owner: ProjectionOwner,
    ) : WorkspaceProjectionAction

    /** Updates the G168 stream connection lifecycle phase. */
    data class ConnectionPhaseChanged(
        val phase: WorkspaceConnectionPhase,
    ) : WorkspaceProjectionAction

    /** Initializes a fresh G168 handshake state machine for a new subscription attempt. */
    data class StreamAttemptStarted(
        val mode: WorkspaceSubscribeMode,
        val maxActiveEntries: Int? = null,
    ) : WorkspaceProjectionAction

    /** Reduces one inbound G168 [WorkspaceFrame] through the §6.2 seven-step atomic pipeline. */
    data class IncomingWorkspaceFrame(
        val frame: WorkspaceFrame,
    ) : WorkspaceProjectionAction

    /** Handles G168 stream EOF or terminal stop, validating handshake completeness fail-closed. */
    data class WorkspaceStreamEnded(
        val terminalStop: WorkspaceTerminalStop? = null,
    ) : WorkspaceProjectionAction

    /** Explicit fail-closed resync request revoking stream continuity and in-flight page authority. */
    data class RequestResync(
        val reason: ProjectionResyncReason,
        val detail: String? = null,
    ) : WorkspaceProjectionAction

    // --- Local deletion barriers & §6.4 reclamation ---

    /** Confirms a local agent or tree deletion, advancing [LocalMutationEpoch] and installing a barrier. */
    data class ConfirmLocalDeletion(
        val target: DeletionBarrierTarget,
        val deletedAt: AgentLanePosition? = null,
    ) : WorkspaceProjectionAction

    /** Evaluates §6.4 three-condition deletion barrier reclamation (never by TTL). */
    data object ReclaimDeletionBarriers : WorkspaceProjectionAction

    // --- Personal durable query pagination & 2048 budget (§5.3–§5.6) ---

    /** Registers a personal in-flight page read `R` and initializes its bounded concurrent delta buffer. */
    data class RegisterInFlightPageRead(
        val registration: WorkspaceInFlightPageRegistration,
    ) : WorkspaceProjectionAction

    /** Evaluates and applies (or defers/revokes) an arriving personal pagination reply without advancing G168 cursor. */
    data class ApplyPageReadReply(
        val reply: WorkspacePageReadReply,
    ) : WorkspaceProjectionAction

    /** Cancels or clears a failed in-flight personal page read. */
    data class CancelInFlightPageRead(
        val queryKey: PersonalQueryKey,
        val reason: PageReadInvalidationReason = PageReadInvalidationReason.BindingOrKeyChanged,
    ) : WorkspaceProjectionAction

    /** Explicitly advances a full-capacity personal query partition to its next frozen segment. */
    data class AdvanceQuerySegment(
        val queryKey: PersonalQueryKey,
    ) : WorkspaceProjectionAction

    /** Updates partition visibility/foreground/LRU retention hints and enforces the 2048 catalog budget. */
    data class UpdatePartitionRetention(
        val queryKey: PersonalQueryKey,
        val retention: CatalogPartitionRetention,
    ) : WorkspaceProjectionAction

    /** Releases a closed personal query partition and GCs unreachable cold agents. */
    data class ReleaseQueryPartition(
        val queryKey: PersonalQueryKey,
    ) : WorkspaceProjectionAction

    /** Explicitly enforces the workspace-wide distinct cold catalog agent budget and GCs unreachable entities. */
    data class EnforceCatalogBudget(
        val maxCatalogAgents: Int = ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS,
    ) : WorkspaceProjectionAction

    /** Hydrates authoritative durable aggregates from an RR cut covered by `confirmedWatermark`. */
    data class HydrateDurableAggregates(
        val replacements: WorkspaceDurableAggregateReplacements,
        val cut: AgentWatermark,
        val completeSessionGroups: Set<SessionGroupAggregateKey> = emptySet(),
        val completeEnvironmentSessions: Set<WorkspaceEnvironmentSessionKey> = emptySet(),
    ) : WorkspaceProjectionAction

    // --- Personal tabs & G121 independent batch loading (§6.3) ---

    /** Opens or updates a workspace tab referencing [agentId] in [scope]. */
    data class OpenTab(
        val tabId: String,
        val agentId: AgentId,
        val scope: WorkspaceTabScope,
        val makeActive: Boolean = true,
        val expectedIdentity: AgentIdentity? = null,
    ) : WorkspaceProjectionAction

    /** Selects the active foreground tab (`null` clears foreground) while retaining pending detail barriers. */
    data class SelectActiveTab(
        val tabId: String?,
    ) : WorkspaceProjectionAction

    /** Closes a tab, updates detail demand / non-personal references, and GCs unreachable cold agents. */
    data class CloseTab(
        val tabId: String,
    ) : WorkspaceProjectionAction

    /**
     * Applies one independent G121 tab lookup batch outcome (§6.3).
     * `Missing` marks only matching personal tabs and NEVER installs a global deletion barrier.
     */
    data class ApplyTabBatchOutcome(
        val outcome: TabBatchOutcome<AgentRead>,
    ) : WorkspaceProjectionAction

    // --- Personal A52 detail stream (§4.4) ---

    /** Starts a fresh personal A52 observation round at `AwaitingFirstFrame` without cached frame reuse. */
    data class BeginDetailObservationRound(
        val agentId: AgentId,
        val observationRoundToken: Long,
    ) : WorkspaceProjectionAction

    /** Reduces one personal A52 wire event via `reduceAgentDetailWireInput` and updates barrier decisions. */
    data class IncomingDetailWireInput(
        val agentId: AgentId,
        val observationRoundToken: Long,
        val input: AgentDetailWireInput,
    ) : WorkspaceProjectionAction

    /** Registers a post-admission causal command barrier on a personal Agent's active A52 round. */
    data class RegisterDetailCommandBarrier(
        val agentId: AgentId,
        val barrier: AgentDetailCommandBarrier,
    ) : WorkspaceProjectionAction

    /** Removes a settled or Unknown-resolved personal command barrier. */
    data class ResolveDetailCommandBarrier(
        val agentId: AgentId,
        val commandId: String,
    ) : WorkspaceProjectionAction

    /** Clears the ACP options refresh flag once personal ACP options have been refetched. */
    data class MarkDetailAcpOptionsRefreshed(
        val agentId: AgentId,
    ) : WorkspaceProjectionAction

    // --- Non-personal A72 & manager G106 isolated target channel (§4.5) ---

    /** Binds or resets an isolated non-personal target at `AwaitingSnapshot`. */
    data class BindNonPersonalTarget(
        val binding: AgentStateTargetBinding,
    ) : WorkspaceProjectionAction

    /** Reduces one A72 wire event strictly within `nonPersonalTargets`, isolated from personal state. */
    data class IncomingNonPersonalWireInput(
        val agentId: AgentId,
        val input: AgentStateWireInput,
    ) : WorkspaceProjectionAction

    /** Records a terminal stop on an isolated non-personal A72 target stream. */
    data class NonPersonalStreamStopped(
        val agentId: AgentId,
        val stop: WorkspaceTerminalStop,
    ) : WorkspaceProjectionAction

    /** Stores a manager-scoped G106 read-only direct-child snapshot inside `nonPersonalTargets`. */
    data class ApplyManagerSubagentsSnapshot(
        val parentAgentId: AgentId,
        val snapshot: SubagentsSnapshot,
    ) : WorkspaceProjectionAction

    /** Releases an isolated non-personal target no longer observed by any tab or view. */
    data class ReleaseNonPersonalTarget(
        val agentId: AgentId,
    ) : WorkspaceProjectionAction

    // --- Orthogonal external domains (§1.6) ---

    /** Applies an authoritative G36 environment reachability baseline independently of `DurableAgentState`. */
    data class ApplyEnvironmentsBaseline(
        val descriptors: List<EnvironmentDescriptor>,
    ) : WorkspaceProjectionAction

    /** Resets G36 environment reachability to `Unknown` when the environment stream disconnects. */
    data object ClearEnvironmentsBaseline : WorkspaceProjectionAction

    /** Applies a tenant-scoped ACP resource catalog snapshot independently of personal `H_agent`. */
    data class ApplyAcpResourcesSnapshot(
        val clients: List<AcpClientConfig>,
        val watermark: ResourceWatermark? = null,
    ) : WorkspaceProjectionAction

    /** Marks tenant-scoped ACP resources stale without touching personal query coverage. */
    data class MarkAcpResourcesRefreshRequired(
        val watermark: ResourceWatermark? = null,
    ) : WorkspaceProjectionAction
}

/**
 * Pure deterministic output of [WorkspaceProjectionReducer.reduce] (§6.2).
 *
 * When [requiresResync] is `true` for a violated frame/action, [state] preserves pre-violation
 * business entities with zero partial commit and [frameVerdict] reports [FrameApplyVerdict.RequiresResync].
 */
internal data class WorkspaceReduceOutcome(
    val state: WorkspaceProjectionState,
    val frameVerdict: FrameApplyVerdict? = null,
    val requiresResync: Boolean = false,
    val resyncReason: ProjectionResyncReason? = null,
    val resyncDetail: String? = null,
    val confirmedCursorAdvanced: Boolean = false,
    val reclaimedBarriers: Set<DeletionBarrierTarget> = emptySet(),
    val evictedAgentIds: Set<AgentId> = emptySet(),
    val revokedInFlightReads: Map<PersonalQueryKey, PageReadInvalidationReason> = emptyMap(),
    val appliedDeferredReplies: Set<PersonalQueryKey> = emptySet(),
    val invalidatedSessionGroupKeys: Set<SessionGroupAggregateKey> = emptySet(),
    val invalidatedEnvironmentSessionKeys: Set<WorkspaceEnvironmentSessionKey> = emptySet(),
    val acpResourceRefreshRequired: Boolean = false,
    val detailAcpTransition: AgentDetailAcpOptionsTransition? = null,
    val detailBarrierDecisions: Map<String, AgentDetailBarrierDecision> = emptyMap(),
    val nonPersonalStep: AgentStateStreamStep? = null,
)
