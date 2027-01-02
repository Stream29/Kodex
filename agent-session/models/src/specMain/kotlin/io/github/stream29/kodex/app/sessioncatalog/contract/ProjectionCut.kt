package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** Bounded retention and payload limits for projection journal lanes (§2.6). */
public object ProjectionJournalLimits {
    /** Fixed number of root-affined personal lanes per `(tenantId, ownerUserId)`. */
    public const val PERSONAL_LANE_COUNT: Int = 8

    /** Maximum normal change batches retained per personal lane (and separately per tenant resource lane). */
    public const val MAX_RETAINED_BATCHES_PER_LANE: Int = 128

    /** Maximum normal change batches retained across all personal lanes of one owner (`8 * 128`). */
    public const val MAX_RETAINED_BATCHES_PER_OWNER: Int = PERSONAL_LANE_COUNT * MAX_RETAINED_BATCHES_PER_LANE

    /** Encoded byte limit for one `projection_change.change_set`; oversized transactions emit `ScopeResyncRequired`. */
    public const val MAX_CHANGE_SET_BYTES: Int = 16 * 1024
}

/**
 * Root-affined personal projection lane index (`0..7`), partitioned by `rootAgentId.value % 8` (§2.1, §2.6).
 * Every agent, subagent, and schedule belonging to the same tree maps strictly to one personal lane.
 * Distinct by type from the tenant-scoped resource lane ([ResourceWatermark]).
 */
@Serializable
@JvmInline
public value class AgentProjectionLane(public val index: Int) : Comparable<AgentProjectionLane> {
    init {
        require(index in 0 until ProjectionJournalLimits.PERSONAL_LANE_COUNT) {
            "AgentProjectionLane.index must be in 0 until ${ProjectionJournalLimits.PERSONAL_LANE_COUNT}, got $index."
        }
    }

    public override fun compareTo(other: AgentProjectionLane): Int = index.compareTo(other.index)

    public companion object {
        public const val COUNT: Int = ProjectionJournalLimits.PERSONAL_LANE_COUNT

        public val All: List<AgentProjectionLane> = List(COUNT) { AgentProjectionLane(it) }

        /** Maps a root agent ID (and any schedule attached to that root) to its personal lane (`rootAgentId % 8`). */
        public fun forRootAgent(rootAgentId: AgentId): AgentProjectionLane =
            AgentProjectionLane(rootAgentId.value % COUNT)

        /** Maps any agent identity (root or subagent) to its tree's personal lane (`identity.rootAgentId % 8`). */
        public fun forIdentity(identity: AgentIdentity): AgentProjectionLane =
            forRootAgent(identity.rootAgentId)
    }
}

/**
 * Committed personal-lane position `lastPosition = (lane, position)` for an entity upsert or deletion (§2.6, §5.3, §6.4).
 *
 * Committed positions start at `1L`; `0L` denotes an empty lane watermark only. Positions in different
 * lanes belong to concurrent trees and are intentionally not globally [Comparable].
 */
@Serializable
public data class AgentLanePosition(
    public val lane: AgentProjectionLane,
    public val position: Long,
) {
    init {
        require(position > 0L) {
            "Committed AgentLanePosition.position must be positive, got $position."
        }
    }

    /** Returns whether this position belongs to the personal lane of [rootAgentId]. */
    public fun matchesRootAgent(rootAgentId: AgentId): Boolean =
        lane == AgentProjectionLane.forRootAgent(rootAgentId)

    /** Returns whether this position belongs to the personal lane of [identity]. */
    public fun matchesIdentity(identity: AgentIdentity): Boolean =
        matchesRootAgent(identity.rootAgentId)

    /** Returns whether this committed position lies strictly after [cut] (`lastPosition > cut[lane]`, §5.3 step 4). */
    public fun isAfter(cut: AgentWatermark): Boolean = position > cut[lane]

    /** Returns whether [watermark] has reached or passed this position (`position <= watermark[lane]`, §6.4). */
    public fun isCoveredBy(watermark: AgentWatermark): Boolean = position <= watermark[lane]

    /** Returns whether this position falls strictly inside the half-open batch interval `(oldWatermark, newWatermark]`. */
    public fun isInBatchRange(range: AgentWatermarkRange): Boolean =
        position > range.oldWatermark[lane] && position <= range.newWatermark[lane]

    /** Compares two positions within the same personal lane; rejects cross-lane comparison. */
    public fun isNewerInSameLaneThan(other: AgentLanePosition): Boolean {
        require(lane == other.lane) {
            "Cannot order lane positions across different lanes: $lane vs ${other.lane}."
        }
        return position > other.position
    }
}

/**
 * Independent 8-lane durable watermark for one owner's personal agents and schedules (`H_agent = (h_0..h_7)`, §2.6).
 *
 * Strictly orthogonal to tenant resource position ([ResourceWatermark]) and observation stream offsets
 * ([ObservationCursor]): personal queries and personal cut alignment depend solely on [AgentWatermark].
 */
@Serializable
public data class AgentWatermark(
    public val lane0: Long = 0L,
    public val lane1: Long = 0L,
    public val lane2: Long = 0L,
    public val lane3: Long = 0L,
    public val lane4: Long = 0L,
    public val lane5: Long = 0L,
    public val lane6: Long = 0L,
    public val lane7: Long = 0L,
) {
    init {
        require(lane0 >= 0L) { "AgentWatermark.lane0 must be non-negative, got $lane0." }
        require(lane1 >= 0L) { "AgentWatermark.lane1 must be non-negative, got $lane1." }
        require(lane2 >= 0L) { "AgentWatermark.lane2 must be non-negative, got $lane2." }
        require(lane3 >= 0L) { "AgentWatermark.lane3 must be non-negative, got $lane3." }
        require(lane4 >= 0L) { "AgentWatermark.lane4 must be non-negative, got $lane4." }
        require(lane5 >= 0L) { "AgentWatermark.lane5 must be non-negative, got $lane5." }
        require(lane6 >= 0L) { "AgentWatermark.lane6 must be non-negative, got $lane6." }
        require(lane7 >= 0L) { "AgentWatermark.lane7 must be non-negative, got $lane7." }
    }

    public operator fun get(lane: AgentProjectionLane): Long = when (lane.index) {
        0 -> lane0
        1 -> lane1
        2 -> lane2
        3 -> lane3
        4 -> lane4
        5 -> lane5
        6 -> lane6
        7 -> lane7
        else -> throw IllegalArgumentException("Unexpected lane index: ${lane.index}.")
    }

    public fun withLane(lane: AgentProjectionLane, position: Long): AgentWatermark {
        require(position >= 0L) { "AgentWatermark lane position must be non-negative, got $position." }
        return when (lane.index) {
            0 -> copy(lane0 = position)
            1 -> copy(lane1 = position)
            2 -> copy(lane2 = position)
            3 -> copy(lane3 = position)
            4 -> copy(lane4 = position)
            5 -> copy(lane5 = position)
            6 -> copy(lane6 = position)
            7 -> copy(lane7 = position)
            else -> throw IllegalArgumentException("Unexpected lane index: ${lane.index}.")
        }
    }

    public fun toList(): List<Long> = listOf(lane0, lane1, lane2, lane3, lane4, lane5, lane6, lane7)

    /** Componentwise dominance `this >= other` (`∀i ∈ 0..7, this[i] >= other[i]`, §5.3 step 4). */
    public infix fun covers(other: AgentWatermark): Boolean =
        lane0 >= other.lane0 &&
            lane1 >= other.lane1 &&
            lane2 >= other.lane2 &&
            lane3 >= other.lane3 &&
            lane4 >= other.lane4 &&
            lane5 >= other.lane5 &&
            lane6 >= other.lane6 &&
            lane7 >= other.lane7

    /** Returns whether this watermark covers [position] (`this[position.lane] >= position.position`). */
    public fun coversPosition(position: AgentLanePosition): Boolean =
        this[position.lane] >= position.position

    /** Componentwise least upper bound (`max`) of two watermarks for the same owner. */
    public fun join(other: AgentWatermark): AgentWatermark = AgentWatermark(
        lane0 = maxOf(lane0, other.lane0),
        lane1 = maxOf(lane1, other.lane1),
        lane2 = maxOf(lane2, other.lane2),
        lane3 = maxOf(lane3, other.lane3),
        lane4 = maxOf(lane4, other.lane4),
        lane5 = maxOf(lane5, other.lane5),
        lane6 = maxOf(lane6, other.lane6),
        lane7 = maxOf(lane7, other.lane7),
    )

    /** Returns all lanes where `this[lane] < required[lane]`; empty iff `this covers required`. */
    public fun uncoveredLanesFor(required: AgentWatermark): Set<AgentProjectionLane> =
        AgentProjectionLane.All.filterTo(LinkedHashSet()) { lane -> this[lane] < required[lane] }

    public companion object {
        public val Zero: AgentWatermark = AgentWatermark()

        public fun fromLanes(lanes: List<Long>): AgentWatermark {
            require(lanes.size == AgentProjectionLane.COUNT) {
                "AgentWatermark requires exactly ${AgentProjectionLane.COUNT} lanes, got ${lanes.size}."
            }
            return AgentWatermark(
                lane0 = lanes[0],
                lane1 = lanes[1],
                lane2 = lanes[2],
                lane3 = lanes[3],
                lane4 = lanes[4],
                lane5 = lanes[5],
                lane6 = lanes[6],
                lane7 = lanes[7],
            )
        }
    }
}

/**
 * Snapshot of one personal lane's retention window `(retainedFrom, tail]` read inside an RR transaction (§2.6).
 * [retainedFrom] is the exclusive trimmed lower bound (`0L` before any pruning); entries with
 * `position in (retainedFrom, tail]` remain intact in `projection_change`.
 */
@Serializable
public data class ProjectionLaneBounds(
    public val retainedFrom: Long,
    public val tail: Long,
) {
    init {
        require(retainedFrom >= 0L) {
            "ProjectionLaneBounds.retainedFrom must be non-negative, got $retainedFrom."
        }
        require(tail >= retainedFrom) {
            "ProjectionLaneBounds.tail ($tail) must be >= retainedFrom ($retainedFrom)."
        }
    }

    /** Returns whether reading `(previousPosition, tail]` is continuous without pruned gap or future cursor. */
    public fun isContinuousFrom(previousPosition: Long): Boolean =
        previousPosition in retainedFrom..tail

    public companion object {
        public val Zero: ProjectionLaneBounds = ProjectionLaneBounds(retainedFrom = 0L, tail = 0L)
    }
}

/** Snapshot of all eight personal lanes' `(retainedFrom, tail]` retention windows (§2.6 step 1). */
@Serializable
public data class AgentWatermarkBounds(
    public val lane0: ProjectionLaneBounds,
    public val lane1: ProjectionLaneBounds,
    public val lane2: ProjectionLaneBounds,
    public val lane3: ProjectionLaneBounds,
    public val lane4: ProjectionLaneBounds,
    public val lane5: ProjectionLaneBounds,
    public val lane6: ProjectionLaneBounds,
    public val lane7: ProjectionLaneBounds,
) {
    public operator fun get(lane: AgentProjectionLane): ProjectionLaneBounds = when (lane.index) {
        0 -> lane0
        1 -> lane1
        2 -> lane2
        3 -> lane3
        4 -> lane4
        5 -> lane5
        6 -> lane6
        7 -> lane7
        else -> throw IllegalArgumentException("Unexpected lane index: ${lane.index}.")
    }

    public val retainedFromWatermark: AgentWatermark
        get() = AgentWatermark(
            lane0 = lane0.retainedFrom,
            lane1 = lane1.retainedFrom,
            lane2 = lane2.retainedFrom,
            lane3 = lane3.retainedFrom,
            lane4 = lane4.retainedFrom,
            lane5 = lane5.retainedFrom,
            lane6 = lane6.retainedFrom,
            lane7 = lane7.retainedFrom,
        )

    public val tailWatermark: AgentWatermark
        get() = AgentWatermark(
            lane0 = lane0.tail,
            lane1 = lane1.tail,
            lane2 = lane2.tail,
            lane3 = lane3.tail,
            lane4 = lane4.tail,
            lane5 = lane5.tail,
            lane6 = lane6.tail,
            lane7 = lane7.tail,
        )

    public companion object {
        public val Zero: AgentWatermarkBounds = AgentWatermarkBounds(
            lane0 = ProjectionLaneBounds.Zero,
            lane1 = ProjectionLaneBounds.Zero,
            lane2 = ProjectionLaneBounds.Zero,
            lane3 = ProjectionLaneBounds.Zero,
            lane4 = ProjectionLaneBounds.Zero,
            lane5 = ProjectionLaneBounds.Zero,
            lane6 = ProjectionLaneBounds.Zero,
            lane7 = ProjectionLaneBounds.Zero,
        )

        public fun fromLanes(lanes: List<ProjectionLaneBounds>): AgentWatermarkBounds {
            require(lanes.size == AgentProjectionLane.COUNT) {
                "AgentWatermarkBounds requires exactly ${AgentProjectionLane.COUNT} lanes, got ${lanes.size}."
            }
            return AgentWatermarkBounds(
                lane0 = lanes[0],
                lane1 = lanes[1],
                lane2 = lanes[2],
                lane3 = lanes[3],
                lane4 = lanes[4],
                lane5 = lanes[5],
                lane6 = lanes[6],
                lane7 = lanes[7],
            )
        }
    }
}

/** Half-open durable watermark interval `(oldWatermark, newWatermark]` carried by one workspace delta (§2.6, §3.3). */
@Serializable
public data class AgentWatermarkRange(
    public val oldWatermark: AgentWatermark,
    public val newWatermark: AgentWatermark,
) {
    init {
        require(newWatermark covers oldWatermark) {
            "AgentWatermarkRange.newWatermark must cover oldWatermark: old=$oldWatermark, new=$newWatermark."
        }
    }

    /** False for pure-Live fast-path deltas where `oldH == newH` (§3.3). */
    public val hasDurableChanges: Boolean
        get() = oldWatermark != newWatermark

    /** Returns whether [position] lies strictly inside `(oldWatermark[lane], newWatermark[lane]]`. */
    public fun containsPosition(position: AgentLanePosition): Boolean =
        position.isInBatchRange(this)
}

/** Outcome of verifying eight-lane continuity from a previous personal watermark against [AgentWatermarkBounds] (§2.6). */
public sealed interface AgentWatermarkContinuityResult {
    public data class Continuous(
        public val previous: AgentWatermark,
        public val current: AgentWatermark,
    ) : AgentWatermarkContinuityResult {
        public val hasChanges: Boolean
            get() = previous != current

        public val range: AgentWatermarkRange
            get() = AgentWatermarkRange(previous, current)
    }

    public data class ResyncRequired(
        public val trimmedGapLanes: Set<AgentProjectionLane>,
        public val aheadOfTailLanes: Set<AgentProjectionLane>,
    ) : AgentWatermarkContinuityResult {
        init {
            require(trimmedGapLanes.isNotEmpty() || aheadOfTailLanes.isNotEmpty()) {
                "ResyncRequired must name at least one discontinuous lane."
            }
        }
    }
}

/**
 * Independent tenant-scoped resource lane position (`h_resource`), strictly orthogonal to [AgentWatermark] (§2.6).
 * Personal queries and personal cut alignment never depend on or wait for [ResourceWatermark]; resource
 * discontinuities rebuild only resource coverage.
 */
@Serializable
@JvmInline
public value class ResourceWatermark(public val position: Long) : Comparable<ResourceWatermark> {
    init {
        require(position >= 0L) {
            "ResourceWatermark.position must be non-negative, got $position."
        }
    }

    public override fun compareTo(other: ResourceWatermark): Int = position.compareTo(other.position)

    public companion object {
        public val Zero: ResourceWatermark = ResourceWatermark(0L)
    }
}

/** Retention window `(retainedFrom, tail]` for one tenant's single resource lane (§2.6). */
@Serializable
public data class ResourceLaneBounds(
    public val retainedFrom: ResourceWatermark,
    public val tail: ResourceWatermark,
) {
    init {
        require(tail >= retainedFrom) {
            "ResourceLaneBounds.tail (${tail.position}) must be >= retainedFrom (${retainedFrom.position})."
        }
    }

    public fun isContinuousFrom(previous: ResourceWatermark): Boolean =
        previous >= retainedFrom && previous <= tail

    public companion object {
        public val Zero: ResourceLaneBounds = ResourceLaneBounds(ResourceWatermark.Zero, ResourceWatermark.Zero)
    }
}

/** Failure cause for a tenant resource lane continuity check (§2.6). */
public enum class ResourceContinuityFailure {
    /** Previous resource position fell behind `retainedFrom`; rebuild resource coverage only. */
    TrimmedGap,

    /** Previous resource position is ahead of current `tail`; rebuild resource coverage only. */
    CursorAheadOfTail,
}

/** Outcome of verifying tenant resource lane continuity independently of personal [AgentWatermark] (§2.6). */
public sealed interface ResourceContinuityResult {
    public data class Continuous(
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
    ) : ResourceContinuityResult {
        public val hasChanges: Boolean
            get() = previous != current
    }

    /** Resource gap only invalidates resource coverage and never blocks or resyncs personal Agent queries. */
    public data class RebuildResourceCoverageRequired(
        public val reason: ResourceContinuityFailure,
    ) : ResourceContinuityResult
}

/**
 * Transport-only workspace observation continuity marker `(streamId, offset)` (§1.1, §4.2, §5.3).
 * Never substitutes for durable or live business versions (`durableVersion`, `(turnClock, phaseSeq)`),
 * and personal queries never advance the global G168 offset.
 */
@Serializable
public data class ObservationCursor(
    public val streamId: String,
    public val offset: Long,
) {
    init {
        require(streamId.isNotBlank()) { "ObservationCursor.streamId must not be blank." }
        require(offset >= 0L) { "ObservationCursor.offset must be non-negative, got $offset." }
    }

    public fun isSameStreamAndAtOrAfter(other: ObservationCursor): Boolean =
        streamId == other.streamId && offset >= other.offset

    public fun isImmediateSuccessorOf(previous: ObservationCursor): Boolean =
        streamId == previous.streamId &&
            previous.offset < Long.MAX_VALUE &&
            offset == previous.offset + 1L
}

/**
 * Client-local request and deletion lifecycle generation (`localMutationEpoch`, §6.4).
 * Strictly a client-local delivery fence, never an Agent business epoch.
 */
@Serializable
@JvmInline
public value class LocalMutationEpoch(public val value: Long) : Comparable<LocalMutationEpoch> {
    init {
        require(value >= 0L) {
            "LocalMutationEpoch.value must be non-negative, got $value."
        }
    }

    public fun nextOrNull(): LocalMutationEpoch? =
        if (value == Long.MAX_VALUE) null else LocalMutationEpoch(value + 1L)

    public override fun compareTo(other: LocalMutationEpoch): Int = value.compareTo(other.value)

    public companion object {
        public val Initial: LocalMutationEpoch = LocalMutationEpoch(0L)
    }
}

/**
 * Personal-workspace read reply pairing a primary-RR [snapshot] with its personal 8-lane durable
 * [cut] (`H_agent`) and pagination metadata [pageInfo] (§5.3).
 *
 * [cut] is strictly personal (`AgentWatermark`); personal queries never carry or wait on [ResourceWatermark].
 */
@Serializable
public data class QueryReply<S, P>(
    public val snapshot: S,
    public val cut: AgentWatermark,
    public val pageInfo: P,
)

/**
 * Client-side request registration captured before dispatching a personal query (§5.3 step 2, §5.5, §6.4).
 * Replies earlier than [minWatermark] or arriving after binding, stream, or local-deletion revocation
 * lose delivery authority.
 */
public data class QueryCutRegistration(
    public val minWatermark: AgentWatermark,
    public val startCursor: ObservationCursor,
    public val bindingToken: Long,
    public val localMutationEpoch: LocalMutationEpoch,
) {
    init {
        require(bindingToken >= 0L) {
            "QueryCutRegistration.bindingToken must be non-negative, got $bindingToken."
        }
    }
}

/**
 * Current personal-workspace observation cut state used to evaluate a [QueryReply.cut] (§5.3, §6.4).
 * Intentionally omits [ResourceWatermark] so personal query alignment can never block on resource changes.
 */
public data class QueryWorkspaceCutState(
    public val workspaceWatermark: AgentWatermark,
    public val currentCursor: ObservationCursor,
    public val currentBindingToken: Long,
    public val currentMutationEpoch: LocalMutationEpoch,
    public val bufferContinuous: Boolean = true,
) {
    init {
        require(currentBindingToken >= 0L) {
            "QueryWorkspaceCutState.currentBindingToken must be non-negative, got $currentBindingToken."
        }
    }
}

/** Deterministic reason why a personal query reply cannot be applied and its coverage must rebuild (§5.3, §6.4). */
public enum class QueryCutRebuildReason {
    /** Query binding changed or closed; old in-flight read permanently lost delivery authority. */
    BindingChanged,

    /** G168 stream rotated/resynced or observation cursor regressed; revoke old delivery authority and rebuild. */
    ObservationContinuityLost,

    /** Confirmed local deletion advanced [LocalMutationEpoch]; pre-deletion read cannot deliver (§6.4). */
    LocalMutationEpochAdvanced,

    /** In-flight delta buffer overflowed, lost continuity, or lacked complete intermediate scope proof (§5.3, §5.5). */
    BufferIncomplete,

    /** Reply returned `Hq` behind the registered minimum watermark `H_start` on at least one lane (§5.3 step 2). */
    CutBehindMinimumWatermark,
}

/** Disposition of a personal query reply's cut `Hq` against the current workspace cut state (§5.3). */
public sealed interface QueryCutAlignment {
    /**
     * Workspace `H` covers `Hq` (`H >= Hq`) with intact delivery authority (§5.3 step 4):
     * replay buffered lane changes with `lastPosition > Hq[lane]` and submit without advancing G168 offset.
     */
    public data class ReadyToReplay(
        public val queryCut: AgentWatermark,
        public val targetWatermark: AgentWatermark,
    ) : QueryCutAlignment {
        init {
            require(targetWatermark covers queryCut) {
                "ReadyToReplay requires targetWatermark to cover queryCut."
            }
        }
    }

    /**
     * Workspace `H` has not yet reached `Hq` on [uncoveredLanes] (§5.3 step 3):
     * stage the reply and trigger personal watermark catch-up without applying future `D` early.
     */
    public data class DeferUntilCovered(
        public val queryCut: AgentWatermark,
        public val uncoveredLanes: Set<AgentProjectionLane>,
    ) : QueryCutAlignment {
        init {
            require(uncoveredLanes.isNotEmpty()) {
                "DeferUntilCovered requires at least one uncovered lane."
            }
        }
    }

    /** Delivery authority revoked or baseline invalid; discard reply and rebuild query coverage. */
    public data class RebuildRequired(
        public val reason: QueryCutRebuildReason,
    ) : QueryCutAlignment
}

/** Classification of one buffered delta's durable watermark span against a personal query cut `Hq` (§5.3 steps 4–5). */
public sealed interface QueryBatchReplayAction {
    /** Batch has no durable changes (`oldH == newH`) or every advancing lane is already covered by `Hq`. */
    public data object SkipDurable : QueryBatchReplayAction

    /** Every advancing lane in the batch starts at or after `Hq`; all entity positions satisfy `lastPosition > Hq[lane]`. */
    public data object ReplayAllDurable : QueryBatchReplayAction

    /**
     * Batch straddles `Hq` across lanes or within [splitLanes] (`oldH[l] < Hq[l] < newH[l]`) while
     * complete intermediate scope proof holds: apply only entities with `lastPosition.isAfter(Hq)`
     * using all intermediate scopes and preserved deletion facts (§2.6, §5.3 steps 4–5).
     */
    public data class ReplayAfterCutPositions(
        public val splitLanes: Set<AgentProjectionLane>,
        public val afterLanes: Set<AgentProjectionLane>,
    ) : QueryBatchReplayAction {
        init {
            require(splitLanes.isNotEmpty() || afterLanes.isNotEmpty()) {
                "ReplayAfterCutPositions requires at least one split or after lane."
            }
        }
    }

    /**
     * `Hq` fell strictly inside a folded batch on [splitLanes] and intermediate scope completeness
     * cannot be proven: revoke query coverage and rebuild (§5.3 step 5).
     */
    public data class RebuildQueryRequired(
        public val splitLanes: Set<AgentProjectionLane>,
    ) : QueryBatchReplayAction {
        init {
            require(splitLanes.isNotEmpty()) {
                "RebuildQueryRequired requires at least one split lane."
            }
        }
    }
}

/**
 * Authoritative durable entity read returned from a single primary-RR snapshot (§5.3).
 *
 * Pairs durable state [durable] (`D`) with the independently committed `agents.turn_clock` proof
 * ([committedTurnClock]) captured in the same RR transaction. [committedTurnClock] is never part
 * of `D.durableVersion`; never-issued agents carry `TurnClock(0L)`.
 */
@Serializable
public data class AgentRead(
    public val durable: DurableAgentState,
    public val committedTurnClock: TurnClock,
) {
    public val identity: AgentIdentity
        get() = durable.identity

    public val lane: AgentProjectionLane
        get() = AgentProjectionLane.forIdentity(durable.identity)
}

/** Outcome of deriving a cold or active entity's verified live component from [AgentRead] (§5.3 step 6). */
public sealed interface ColdAgentLiveResolution {
    /** Confirmed live component (`Active` from `ActiveSet`, or proven cold `Idle(committedTurnClock, FINAL_SEQ)`). */
    public data class Resolved(
        public val live: IdentifiedLiveTurnState,
    ) : ColdAgentLiveResolution

    /**
     * Current-turn discovery or termination proof for [committedTurnClock] is incomplete
     * (or `ActiveSet` only holds an older clock): never fabricate `Idle` (§3.3, §5.3 step 6).
     */
    public data class PendingDiscovery(
        public val identity: AgentIdentity,
        public val committedTurnClock: TurnClock,
    ) : ColdAgentLiveResolution

    /** Supplied `ActiveSet` entry belongs to a different [AgentIdentity]. */
    public data class IdentityMismatch(
        public val expected: AgentIdentity,
        public val actual: AgentIdentity,
    ) : ColdAgentLiveResolution
}

/**
 * Verifies eight-lane continuity from [previous] against [bounds] read inside one primary RR transaction (§2.6 step 1).
 * Any lane with `previous[lane] < retainedFrom` or `previous[lane] > tail` requires explicit Resync.
 */
public expect fun verifyAgentWatermarkContinuity(
    previous: AgentWatermark,
    bounds: AgentWatermarkBounds,
): AgentWatermarkContinuityResult

/**
 * Verifies independent tenant resource lane continuity from [previous] against [bounds] (§2.6).
 * Discontinuity invalidates only resource coverage and never blocks personal Agent queries.
 */
public expect fun verifyResourceWatermarkContinuity(
    previous: ResourceWatermark,
    bounds: ResourceLaneBounds,
): ResourceContinuityResult

/**
 * Evaluates a personal query reply cut [replyCut] (`Hq`) against [registration] and [workspace] (§5.3, §6.4).
 * Never advances observation offsets and never depends on [ResourceWatermark].
 */
public expect fun evaluateQueryCut(
    registration: QueryCutRegistration,
    replyCut: AgentWatermark,
    workspace: QueryWorkspaceCutState,
): QueryCutAlignment

/**
 * Classifies one buffered delta's durable watermark span [batchRange] (`(oldH, newH]`) against
 * [queryCut] (`Hq`), enforcing intermediate scope completeness whenever `Hq` falls strictly inside
 * a folded lane interval `(oldH[l], newH[l]]` (§2.6, §5.3 steps 4–5).
 */
public expect fun classifyBatchAgainstQueryCut(
    batchRange: AgentWatermarkRange,
    queryCut: AgentWatermark,
    hasCompleteIntermediateScopes: Boolean = true,
): QueryBatchReplayAction

/**
 * Pure deletion-barrier watermark and delivery-fence reclaim precondition (§6.4).
 * Never accepts TTL-only reclamation: requires all pre-deletion reads settled/revoked, zero
 * remaining old references, and either continuous replay past [deletedAt] or full revocation
 * with a successful replacement baseline.
 */
public expect fun canReclaimDeletionBarrier(
    deletedAt: AgentLanePosition,
    workspaceWatermark: AgentWatermark,
    replayContinuous: Boolean,
    oldBindingsRevokedAndBaselineReplaced: Boolean,
    allPreDeletionReadsSettledOrRevoked: Boolean,
    noRemainingOldReferences: Boolean,
): Boolean

/**
 * Monotonically merges two independent PG `committedTurnClock` proofs (from [AgentRead],
 * `AgentUpsert`, or `TurnBindingChanged`) without affecting `D.durableVersion` (§5.3 step 6).
 */
public expect fun mergeCommittedTurnClock(
    first: TurnClock,
    second: TurnClock,
): TurnClock

/**
 * Derives a verified [IdentifiedLiveTurnState] for [read] by combining its independent
 * `committedTurnClock` proof (optionally merged with [latestCommittedTurnClock]) with the current
 * `ActiveSet` entry ([activeEntry]) and §3.3 discovery confirmation ([liveDiscoveryConfirmed]) (§5.3 step 6).
 *
 * Confirmed `ActiveSet` entries covering the effective turn clock win; cold entities absent from
 * `ActiveSet` receive `Idle(effectiveTurnClock, FINAL_SEQ)` ONLY when [liveDiscoveryConfirmed] is
 * true, never fabricating `Idle` for unconfirmed turns and never querying Redis per cold entity.
 */
public expect fun resolveColdAgentLiveTurn(
    read: AgentRead,
    activeEntry: IdentifiedLiveTurnState? = null,
    liveDiscoveryConfirmed: Boolean = false,
    latestCommittedTurnClock: TurnClock? = null,
): ColdAgentLiveResolution
