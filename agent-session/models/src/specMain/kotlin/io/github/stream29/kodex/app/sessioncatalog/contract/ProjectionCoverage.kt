package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Frozen personal-workspace pagination and coverage scale budgets (§5.6). */
public object ProjectionCoverageBudgets {
    /** Default page size for personal keyset queries. */
    public const val DEFAULT_PAGE_SIZE: Int = 50

    /** Minimum allowed page size for personal keyset queries. */
    public const val MIN_PAGE_SIZE: Int = 1

    /** Maximum allowed page size for personal keyset queries. */
    public const val MAX_PAGE_SIZE: Int = 200

    /** Minimum distinct personal IDs per G121 tab lookup batch. */
    public const val MIN_TABS_BATCH_SIZE: Int = 1

    /** Maximum distinct personal IDs per G121 tab lookup batch. */
    public const val MAX_TABS_BATCH_SIZE: Int = 100

    /** Default independent concurrency limit for G121 tab lookup batches. */
    public const val DEFAULT_TABS_CONCURRENCY: Int = 4

    /** Maximum session groups expanded in one G120 request. */
    public const val MAX_SESSION_GROUPS_PER_EXPAND: Int = 16

    /** Maximum total agents returned in one normal G120 response. */
    public const val MAX_SESSION_AGENTS_PER_RESPONSE: Int = 200

    /** Maximum consecutive pages automatically loaded per Tasks durable attention section. */
    public const val MAX_TASKS_ATTENTION_AUTO_PAGES: Int = 4

    /** Maximum IDs retained in a single frontend durable query partition before advancing to a new segment. */
    public const val MAX_IDS_PER_PARTITION: Int = 800

    /** Maximum distinct catalog-page agents retained across a workspace (excluding Tabs, ActiveSet, and required parents/roots). */
    public const val MAX_WORKSPACE_CATALOG_AGENTS: Int = 2048
}

/**
 * Canonical identity of one personal durable query partition (§5.4, §6.3).
 *
 * Strictly personal-workspace scoped (manager cross-owner snapshots and CLI summary reads are outside
 * this keyspace). Reuses [TaskSessionStatus], [RootLifecycleFilter], [AgentCwd], and [AgentId].
 */
@Serializable
public sealed interface PersonalQueryKey {
    /** Personal Tasks durable bucket partition (`G86`), ordered by `updatedAt DESC NULLS LAST, agentId DESC`. */
    @Serializable
    @SerialName("tasks_partition")
    public data class TasksPartition(
        public val bucket: TaskSessionStatus,
        public val filter: RootLifecycleFilter = RootLifecycleFilter(),
        public val environmentId: String? = null,
    ) : PersonalQueryKey {
        init {
            require(environmentId == null || environmentId.isNotBlank()) {
                "TasksPartition.environmentId must be null or non-blank."
            }
        }
    }

    /** Personal Sessions group-head list (`G120`), ordered by `latestUpdatedAt DESC NULLS LAST, environmentId ASC, cwdPath ASC`. */
    @Serializable
    @SerialName("session_groups")
    public data class SessionGroups(
        public val filter: RootLifecycleFilter = RootLifecycleFilter(),
        public val environmentId: String? = null,
    ) : PersonalQueryKey {
        init {
            require(environmentId == null || environmentId.isNotBlank()) {
                "SessionGroups.environmentId must be null or non-blank."
            }
        }
    }

    /** Personal Sessions single `(environmentId, cwdPath)` group page (`G120`), ordered by `updatedAt DESC NULLS LAST, agentId DESC`. */
    @Serializable
    @SerialName("session_group_page")
    public data class SessionGroupPage(
        public val cwd: AgentCwd,
        public val filter: RootLifecycleFilter = RootLifecycleFilter(),
    ) : PersonalQueryKey

    /** Personal Subagents direct-child history partition (`G106`), ordered by `activityAt DESC NULLS LAST, agentId DESC`. */
    @Serializable
    @SerialName("subagents_history")
    public data class SubagentsHistory(
        public val parentAgentId: AgentId,
    ) : PersonalQueryKey

    /** Personal Schedules keyset partition (`G73`), ordered by `scheduleId ASC`. */
    @Serializable
    @SerialName("schedules")
    public data class Schedules(
        public val environmentId: String? = null,
        public val rootAgentId: AgentId? = null,
    ) : PersonalQueryKey {
        init {
            require(environmentId == null || environmentId.isNotBlank()) {
                "Schedules.environmentId must be null or non-blank."
            }
        }
    }
}

/**
 * Frozen total-order durable keyset sort key for personal query partitions and segment boundaries (§5.4).
 *
 * Each subtype freezes both its nullability flag and full tie-breaker and implements [Comparable] in
 * display/prefix order (`a < b` means `a` strictly precedes `b`, and `b > a` means `b` lies strictly after `a`).
 */
@Serializable
public sealed interface DurableSortKey {
    /** Frozen key for Tasks and Sessions group pages: `updatedAt DESC NULLS LAST, agentId DESC`. */
    @Serializable
    @SerialName("updated_at_desc_agent")
    public data class UpdatedAtDescAgentKey(
        public val updatedAt: Instant?,
        public val agentId: AgentId,
    ) : DurableSortKey, Comparable<UpdatedAtDescAgentKey> {
        public val isTimestampNull: Boolean
            get() = updatedAt == null

        public override fun compareTo(other: UpdatedAtDescAgentKey): Int {
            val timeCmp = compareNullableInstantDescNullsLast(updatedAt, other.updatedAt)
            return if (timeCmp != 0) timeCmp else other.agentId.compareTo(agentId)
        }

        public companion object {
            public fun fromDurable(durable: DurableAgentState): UpdatedAtDescAgentKey =
                UpdatedAtDescAgentKey(updatedAt = durable.updatedAt, agentId = durable.identity.agentId)
        }
    }

    /** Frozen key for Subagents direct-child history: `activityAt DESC NULLS LAST, agentId DESC`. */
    @Serializable
    @SerialName("activity_at_desc_agent")
    public data class ActivityAtDescAgentKey(
        public val activityAt: Instant?,
        public val agentId: AgentId,
    ) : DurableSortKey, Comparable<ActivityAtDescAgentKey> {
        public val isTimestampNull: Boolean
            get() = activityAt == null

        public override fun compareTo(other: ActivityAtDescAgentKey): Int {
            val timeCmp = compareNullableInstantDescNullsLast(activityAt, other.activityAt)
            return if (timeCmp != 0) timeCmp else other.agentId.compareTo(agentId)
        }

        public companion object {
            public fun fromDurable(durable: DurableAgentState): ActivityAtDescAgentKey =
                ActivityAtDescAgentKey(activityAt = durable.activityAt, agentId = durable.identity.agentId)
        }
    }

    /** Frozen key for Sessions group heads: `latestUpdatedAt DESC NULLS LAST, environmentId ASC, cwdPath ASC`. */
    @Serializable
    @SerialName("session_group_head")
    public data class SessionGroupHeadKey(
        public val latestUpdatedAt: Instant?,
        public val cwd: AgentCwd,
    ) : DurableSortKey, Comparable<SessionGroupHeadKey> {
        public val isTimestampNull: Boolean
            get() = latestUpdatedAt == null

        public override fun compareTo(other: SessionGroupHeadKey): Int {
            val timeCmp = compareNullableInstantDescNullsLast(latestUpdatedAt, other.latestUpdatedAt)
            if (timeCmp != 0) return timeCmp
            val envCmp = cwd.environmentId.compareTo(other.cwd.environmentId)
            return if (envCmp != 0) envCmp else cwd.path.compareTo(other.cwd.path)
        }
    }

    /** Frozen key for personal workspace Schedules (`G73`): `scheduleId ASC`. */
    @Serializable
    @SerialName("schedule_id_asc")
    public data class ScheduleIdAscKey(
        public val scheduleId: Long,
    ) : DurableSortKey, Comparable<ScheduleIdAscKey> {
        init {
            require(scheduleId >= 0L) {
                "ScheduleIdAscKey.scheduleId must be non-negative, got $scheduleId."
            }
        }

        public override fun compareTo(other: ScheduleIdAscKey): Int = scheduleId.compareTo(other.scheduleId)
    }

    public companion object {
        internal fun compareNullableInstantDescNullsLast(a: Instant?, b: Instant?): Int = when {
            a == b -> 0
            a == null -> 1
            b == null -> -1
            else -> b.compareTo(a)
        }
    }
}

/**
 * Frozen segment boundary of one personal durable query partition (§5.4, §5.6).
 *
 * - Segment 0 (`segmentIndex == 0`) begins at the start of the partition's total order
 *   (`segmentStartExclusive == null`) and is the only segment that overlays live `ActiveSet` entries.
 * - Segment `j >= 1` freezes the previous segment's final durable sort key (`segmentStartExclusive != null`),
 *   queries strictly `key > segmentStartExclusive`, and never merges the full `ActiveSet`.
 */
@Serializable
public data class QuerySegmentBounds<K : DurableSortKey>(
    public val segmentIndex: Int = 0,
    public val segmentStartExclusive: K? = null,
) {
    init {
        require(segmentIndex >= 0) {
            "QuerySegmentBounds.segmentIndex must be non-negative, got $segmentIndex."
        }
        if (segmentIndex == 0) {
            require(segmentStartExclusive == null) {
                "Segment 0 must have segmentStartExclusive == null."
            }
        } else {
            require(segmentStartExclusive != null) {
                "Segment $segmentIndex (>= 1) requires a frozen non-null segmentStartExclusive key."
            }
        }
    }

    /** True iff this is Segment 0, the only segment that merges live `ActiveSet` overlays (§5.4). */
    public val mergesActiveSet: Boolean
        get() = segmentIndex == 0

    public companion object {
        public fun <K : DurableSortKey> initial(): QuerySegmentBounds<K> = QuerySegmentBounds()
    }
}

/**
 * Keyset pagination descriptor carried on personal [QueryReply.pageInfo] and [PersonalQueryCoverage] (§5.3, §5.4).
 * [tailKeyInclusive] always tracks the last loaded durable sort key (`null` iff prefix is empty),
 * never an `ActiveSet` overlay.
 */
@Serializable
public data class QueryPageInfo<K : DurableSortKey>(
    public val hasMore: Boolean,
    public val tailKeyInclusive: K? = null,
    public val requestedLimit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        require(requestedLimit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
            "QueryPageInfo.requestedLimit must be in ${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $requestedLimit."
        }
    }
}

/** One entry in a partition's strictly ordered contiguous durable prefix (§5.4). */
@Serializable
public data class QueryPrefixEntry<ID, K : DurableSortKey>(
    public val id: ID,
    public val sortKey: K,
)

/**
 * Frozen delivery-authority envelope for an in-flight personal pagination read `R` (§5.5).
 *
 * Reuses [QueryCutRegistration] for `(minWatermark = H_start, startCursor, bindingToken, localMutationEpoch)`
 * and freezes `(queryKey, segment, anchorId, anchorSortKey)`. For an initial segment fetch, [anchorId]
 * and [anchorSortKey] are both `null`; for a continuation page, both are non-null and bind the exact
 * durable tail row from which `R` continues.
 */
public data class InFlightPageRead<ID, K : DurableSortKey>(
    public val queryKey: PersonalQueryKey,
    public val segment: QuerySegmentBounds<K>,
    public val anchorId: ID?,
    public val anchorSortKey: K?,
    public val registration: QueryCutRegistration,
) {
    init {
        require((anchorId == null) == (anchorSortKey == null)) {
            "InFlightPageRead.anchorId and anchorSortKey must either both be null or both be non-null."
        }
    }

    public val isAnchorContinuation: Boolean
        get() = anchorId != null
}

/** Deterministic reason why an in-flight personal page read `R` lost delivery authority (§5.3, §5.5, §5.6, §6.4). */
public enum class PageReadInvalidationReason {
    /** Partition query key or binding token changed, or the partition was closed. */
    BindingOrKeyChanged,

    /** Partition switched to a different segment (§5.4, §5.5 step 2). */
    SegmentSwitched,

    /** Anchor was deleted, left the partition, changed sort key, was evicted, or ceased to be the prefix tail (§5.5 step 2). */
    AnchorInvalidated,

    /** Partition was released under workspace budget pressure (§5.6). */
    BudgetEvicted,

    /** Observation stream rotated/resynced or cursor regressed (§5.3, §6.4). */
    ObservationContinuityLost,

    /** Confirmed local deletion advanced [LocalMutationEpoch] (§5.5, §6.4). */
    LocalMutationEpochAdvanced,

    /** In-flight delta buffer overflowed, lost continuity, or lacked complete intermediate scope proof (§5.3, §5.5 step 4). */
    BufferIncomplete,

    /** Reply returned `Hq` behind the registered minimum watermark `H_start` on at least one lane (§5.3 step 2). */
    CutBehindMinimumWatermark,
}

/** Outcome of evaluating an in-flight page read's delivery authority against current partition and workspace state (§5.3, §5.5). */
public sealed interface PageReadAuthorityDecision {
    /** Delivery authority intact and `H >= Hq`: replay buffered partition changes after `Hq` and commit. */
    public data class ReadyToApply(
        public val alignment: QueryCutAlignment.ReadyToReplay,
    ) : PageReadAuthorityDecision

    /** Delivery authority intact but `H` has not yet covered `Hq`: stage reply without applying future `D`. */
    public data class DeferUntilCovered(
        public val alignment: QueryCutAlignment.DeferUntilCovered,
    ) : PageReadAuthorityDecision

    /** Delivery authority permanently revoked: discard reply and re-request from current boundary if still active. */
    public data class Revoked(
        public val reason: PageReadInvalidationReason,
    ) : PageReadAuthorityDecision
}

/**
 * Pure coverage state for one personal durable query partition (§5.4, §5.5, §5.6).
 *
 * Maintains only the canonical [queryKey], frozen [segment], strictly ordered contiguous durable
 * prefix [entries], matching [pageInfo], personal 8-lane durable [cut] (`AgentWatermark`, never
 * `ResourceWatermark`), [bindingToken], budget cap [maxEntries], and optional [inFlightRead].
 */
public data class PersonalQueryCoverage<ID, K>(
    public val queryKey: PersonalQueryKey,
    public val segment: QuerySegmentBounds<K>,
    public val entries: List<QueryPrefixEntry<ID, K>>,
    public val pageInfo: QueryPageInfo<K>,
    public val cut: AgentWatermark,
    public val bindingToken: Long,
    public val maxEntries: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION,
    public val inFlightRead: InFlightPageRead<ID, K>? = null,
) where K : DurableSortKey, K : Comparable<K> {
    init {
        require(bindingToken >= 0L) {
            "PersonalQueryCoverage.bindingToken must be non-negative, got $bindingToken."
        }
        require(maxEntries in 1..ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION) {
            "PersonalQueryCoverage.maxEntries must be in 1..${ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION}, got $maxEntries."
        }
        require(entries.size <= maxEntries) {
            "PersonalQueryCoverage.entries size (${entries.size}) exceeds maxEntries ($maxEntries)."
        }
        val seenIds = HashSet<ID>(entries.size)
        val startExclusive = segment.segmentStartExclusive
        for (index in entries.indices) {
            val entry = entries[index]
            require(seenIds.add(entry.id)) {
                "PersonalQueryCoverage.entries contains duplicate id=${entry.id}."
            }
            if (startExclusive != null) {
                require(entry.sortKey > startExclusive) {
                    "Prefix entry ${entry.sortKey} must be strictly after segmentStartExclusive $startExclusive."
                }
            }
            if (index > 0) {
                require(entries[index - 1].sortKey < entry.sortKey) {
                    "PersonalQueryCoverage.entries must be strictly ordered: ${entries[index - 1].sortKey} vs ${entry.sortKey}."
                }
            }
        }
        require(entries.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "PersonalQueryCoverage.pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must equal last entry sortKey (${entries.lastOrNull()?.sortKey})."
        }
        val inFlight = inFlightRead
        if (inFlight != null) {
            require(inFlight.queryKey == queryKey) {
                "inFlightRead.queryKey (${inFlight.queryKey}) must match coverage queryKey ($queryKey)."
            }
            require(inFlight.segment == segment) {
                "inFlightRead.segment (${inFlight.segment}) must match coverage segment ($segment)."
            }
            require(inFlight.registration.bindingToken == bindingToken) {
                "inFlightRead.bindingToken (${inFlight.registration.bindingToken}) must match coverage bindingToken ($bindingToken)."
            }
        }
    }

    public val ids: List<ID>
        get() = entries.map { it.id }

    public val tailEntry: QueryPrefixEntry<ID, K>?
        get() = entries.lastOrNull()

    public val isAtSegmentCapacity: Boolean
        get() = entries.size >= maxEntries

    public val mergesActiveSet: Boolean
        get() = segment.mergesActiveSet

    /** Freezes the next segment's exclusive starting key from the current durable tail when more records exist (§5.4, §5.6). */
    public fun nextSegmentBoundsOrNull(): QuerySegmentBounds<K>? {
        val tail = tailEntry ?: return null
        if (!pageInfo.hasMore || segment.segmentIndex == Int.MAX_VALUE) return null
        return QuerySegmentBounds(
            segmentIndex = segment.segmentIndex + 1,
            segmentStartExclusive = tail.sortKey,
        )
    }
}

/** Result of applying one durable membership/sort update to a [PersonalQueryCoverage] prefix (§5.4, §5.5). */
public data class PrefixUpdateOutcome<ID, K>(
    public val coverage: PersonalQueryCoverage<ID, K>,
    public val evictedEntry: QueryPrefixEntry<ID, K>? = null,
    public val inFlightReadInvalidated: PageReadInvalidationReason? = null,
) where K : DurableSortKey, K : Comparable<K>

/**
 * Target covered by a local deletion barrier: either one specific agent entity or an entire tree (§6.4).
 * Uses only existing [AgentId] and [AgentProjectionLane] (`rootAgentId % 8`).
 */
@Serializable
public sealed interface DeletionBarrierTarget {
    public val rootAgentId: AgentId

    public val lane: AgentProjectionLane
        get() = AgentProjectionLane.forRootAgent(rootAgentId)

    /** Matches a single deleted agent (root or subagent) by [agentId]. */
    @Serializable
    @SerialName("agent")
    public data class Agent(
        public val agentId: AgentId,
        override val rootAgentId: AgentId,
    ) : DeletionBarrierTarget

    /** Matches a deleted root and every descendant sharing [rootAgentId]. */
    @Serializable
    @SerialName("tree")
    public data class Tree(
        override val rootAgentId: AgentId,
    ) : DeletionBarrierTarget
}

/**
 * Pure deletion barrier preventing late reads, buffered deltas, or stale subscriptions from
 * resurrecting a deleted agent or tree (§6.4).
 *
 * Governed exclusively by [localMutationEpoch], pre-deletion in-flight reads, and personal lane
 * position [deletedAt] (`AgentLanePosition`, never `ResourceWatermark` and never TTL).
 * [deletedAt] may be `null` before the journal's committed deletion position arrives; while `null`,
 * continuous replay alone cannot reclaim the barrier.
 */
@Serializable
public data class DeletionBarrier(
    public val target: DeletionBarrierTarget,
    public val localMutationEpoch: LocalMutationEpoch,
    public val deletedAt: AgentLanePosition? = null,
) {
    init {
        val pos = deletedAt
        if (pos != null) {
            require(pos.lane == target.lane) {
                "DeletionBarrier.deletedAt lane (${pos.lane}) must match target lane (${target.lane})."
            }
        }
    }

    /** Binds or monotonically advances the committed deletion lane position for this barrier. */
    public fun withCommittedPosition(position: AgentLanePosition): DeletionBarrier {
        require(position.lane == target.lane) {
            "Committed deletion position lane (${position.lane}) must match target lane (${target.lane})."
        }
        val current = deletedAt
        val merged = if (current == null || position.isNewerInSameLaneThan(current)) position else current
        return copy(deletedAt = merged)
    }

    /** Merges two barriers targeting the same entity/tree without weakening epoch or committed position. */
    public fun mergeSameTarget(other: DeletionBarrier): DeletionBarrier {
        require(target == other.target) {
            "Cannot merge DeletionBarriers with different targets: $target vs ${other.target}."
        }
        val maxEpoch = if (localMutationEpoch >= other.localMutationEpoch) localMutationEpoch else other.localMutationEpoch
        val selfPos = deletedAt
        val otherPos = other.deletedAt
        val maxPos = when {
            selfPos == null -> otherPos
            otherPos == null -> selfPos
            otherPos.isNewerInSameLaneThan(selfPos) -> otherPos
            else -> selfPos
        }
        return DeletionBarrier(
            target = target,
            localMutationEpoch = maxEpoch,
            deletedAt = maxPos,
        )
    }
}

/**
 * Pure personal-workspace context used to evaluate whether a [DeletionBarrier] can be reclaimed (§6.4).
 * Uses strictly personal [AgentWatermark] (`H_agent`) and explicit read/reference facts — never
 * [ResourceWatermark] and never a TTL.
 */
public data class DeletionBarrierReclaimContext(
    public val workspaceWatermark: AgentWatermark,
    public val replayContinuous: Boolean,
    public val oldBindingsRevokedAndBaselineReplaced: Boolean,
    public val activeInFlightReadEpochs: Collection<LocalMutationEpoch>,
    public val hasRemainingOldReferences: Boolean,
)

/** Result of evaluating deletion barriers for reclamation (§6.4). */
public data class DeletionBarrierReclaimResult(
    public val retained: List<DeletionBarrier>,
    public val reclaimed: List<DeletionBarrier>,
)

/**
 * Evaluates whether an in-flight read `R` still retains delivery authority BEFORE its reply cut
 * arrives (§5.5 step 2, §5.6, §6.4). Returns `null` iff `R` remains valid; otherwise returns the
 * deterministic [PageReadInvalidationReason].
 */
public expect fun <ID, K> invalidateInFlightPageReadOrNull(
    read: InFlightPageRead<ID, K>,
    currentQueryKey: PersonalQueryKey,
    currentSegment: QuerySegmentBounds<K>,
    currentTailEntry: QueryPrefixEntry<ID, K>?,
    workspace: QueryWorkspaceCutState,
    partitionEvicted: Boolean = false,
): PageReadInvalidationReason? where K : DurableSortKey, K : Comparable<K>

/**
 * Evaluates an arriving reply's personal cut [replyCut] (`Hq`) for an in-flight page read [read],
 * combining §5.5 anchor/segment/budget checks with §5.3 [evaluateQueryCut].
 * Never advances [ObservationCursor] and never depends on [ResourceWatermark].
 */
public expect fun <ID, K> evaluateInFlightPageRead(
    read: InFlightPageRead<ID, K>,
    replyCut: AgentWatermark,
    currentQueryKey: PersonalQueryKey,
    currentSegment: QuerySegmentBounds<K>,
    currentTailEntry: QueryPrefixEntry<ID, K>?,
    workspace: QueryWorkspaceCutState,
    partitionEvicted: Boolean = false,
): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K>

/**
 * Applies one durable membership or sort-key update (`newSortKey == null` removes the item) to a
 * contiguous prefix [PersonalQueryCoverage] (§5.4, §5.5 step 2):
 * - Leaving items are removed while preserving a contiguous prefix.
 * - Entering items inside the known range are inserted in frozen total order, evicting the tail
 *   past [PersonalQueryCoverage.maxEntries] and setting `hasMore = true`.
 * - Loaded items moving into the unknown tail (`hasMore && newSortKey > tail`) or before
 *   `segmentStartExclusive` are removed without guessing unknown rank.
 * - Any change that breaks an active continuation anchor immediately revokes `inFlightRead`.
 */
public expect fun <ID, K> PersonalQueryCoverage<ID, K>.applyDurableMembershipUpdate(
    id: ID,
    newSortKey: K?,
): PrefixUpdateOutcome<ID, K> where K : DurableSortKey, K : Comparable<K>

/**
 * Produces the displayed ID order for a covered segment (§5.4):
 * - Segment 0 merges [activeOverlayEntries] deduplicated by ID in frozen sort order without
 *   mutating the durable prefix or keyset cursor.
 * - Segment `>= 1` never merges [activeOverlayEntries] and filters out [excludedIds] that no longer
 *   belong to the current display bucket.
 */
public expect fun <ID, K> mergeSegmentDisplayOrder(
    coverage: PersonalQueryCoverage<ID, K>,
    activeOverlayEntries: Collection<QueryPrefixEntry<ID, K>>,
    excludedIds: Set<ID> = emptySet(),
): List<ID> where K : DurableSortKey, K : Comparable<K>

/** Returns whether [target] matches an agent identified by ([agentId], [rootAgentId]). */
public expect fun DeletionBarrierTarget.matchesAgent(
    agentId: AgentId,
    rootAgentId: AgentId,
): Boolean

/** Returns whether [target] matches [identity] (single entity or any member of a deleted tree). */
public expect fun DeletionBarrierTarget.matchesIdentity(
    identity: AgentIdentity,
): Boolean

/** Returns whether [target] matches a root-scoped resource such as a Schedule attached to [rootAgentId]. */
public expect fun DeletionBarrierTarget.matchesRootTree(
    rootAgentId: AgentId,
): Boolean

/** Returns whether any active barrier in [barriers] blocks [identity] from resurrecting (§6.4). */
public expect fun isBlockedByDeletionBarriers(
    barriers: Collection<DeletionBarrier>,
    identity: AgentIdentity,
): Boolean

/** Returns whether any active barrier in [barriers] blocks an entity identified by ([agentId], [rootAgentId]). */
public expect fun isBlockedByDeletionBarriers(
    barriers: Collection<DeletionBarrier>,
    agentId: AgentId,
    rootAgentId: AgentId,
): Boolean

/**
 * Evaluates whether [barrier] satisfies all §6.4 reclamation preconditions via [canReclaimDeletionBarrier].
 * Pre-deletion in-flight reads are any epochs `< barrier.localMutationEpoch`; when [DeletionBarrier.deletedAt]
 * is still `null`, only full revocation + replacement baseline (with zero pre-deletion reads and zero
 * old references) may reclaim it. Never reclaims by TTL.
 */
public expect fun canReclaimBarrier(
    barrier: DeletionBarrier,
    context: DeletionBarrierReclaimContext,
): Boolean

/**
 * Evaluates all [barriers] against [context], partitioning into still-required [DeletionBarrierReclaimResult.retained]
 * barriers and eligible [DeletionBarrierReclaimResult.reclaimed] barriers (§6.4).
 * Callers tracking remaining old references per target may supply [hasRemainingOldReferencesFor].
 */
public expect fun reclaimDeletionBarriers(
    barriers: Collection<DeletionBarrier>,
    context: DeletionBarrierReclaimContext,
    hasRemainingOldReferencesFor: (DeletionBarrierTarget) -> Boolean = { context.hasRemainingOldReferences },
): DeletionBarrierReclaimResult
