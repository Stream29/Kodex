package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Visibility filter over root [SessionLifecycleKind] partitions shared by Tasks and Sessions
 * durable aggregates and live `ActiveSet` corrections (§5.1, §5.2, §6.3).
 */
@Serializable
public data class RootLifecycleFilter(
    public val includeArchived: Boolean = false,
    public val includeScheduled: Boolean = false,
) {
    public fun matches(kind: SessionLifecycleKind): Boolean = when (kind) {
        SessionLifecycleKind.Active -> true
        SessionLifecycleKind.Scheduled -> includeScheduled
        SessionLifecycleKind.Archived -> includeArchived
    }
}

/**
 * Atomic durable count tuple for one Tasks `(statusBucket, environmentId, lifecycle)` partition
 * or any sum of disjoint partitions (§5.2).
 *
 * Independent wait and error indicators are never erased by higher-priority buckets (for example,
 * `AwaitingReply` retains its `durableAwaitCount` and `durableErrorCount`).
 */
@Serializable
public data class DurableBucketCounts(
    public val total: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
) {
    init {
        require(total >= 0L) { "total must be non-negative (got $total)." }
        require(durableAwaitCount >= 0L) { "durableAwaitCount must be non-negative (got $durableAwaitCount)." }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        require(durableAwaitCount <= total - durableErrorCount) {
            "durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) cannot exceed total ($total)."
        }
    }

    public companion object {
        public val Zero: DurableBucketCounts = DurableBucketCounts()
    }
}

/**
 * Live-corrected display count tuple for one Tasks bucket after applying aligned `ActiveSet`
 * deltas (`e_{b(i)} - e_{b_D(i)}`) without losing independent wait or error indicators (§5.1, §5.2).
 */
@Serializable
public data class DisplayBucketCounts(
    public val total: Long = 0L,
    public val runningCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
) {
    init {
        require(total >= 0L) { "total must be non-negative (got $total)." }
        require(runningCount in 0L..total) {
            "runningCount ($runningCount) must be in 0..total ($total)."
        }
        require(durableAwaitCount in 0L..runningCount) {
            "durableAwaitCount ($durableAwaitCount) must be in 0..runningCount ($runningCount)."
        }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        require(durableAwaitCount <= total - durableErrorCount) {
            "durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) cannot exceed total ($total)."
        }
    }

    public val hasRunning: Boolean get() = runningCount > 0L
    public val hasAwaitingEvent: Boolean get() = durableAwaitCount > 0L
    public val hasError: Boolean get() = durableErrorCount > 0L

    public companion object {
        public val Zero: DisplayBucketCounts = DisplayBucketCounts()
    }
}

/**
 * Complete durable four-bucket Tasks counts (`Count_D(q, H)`) partitioned by `b_D(i)` without any
 * Redis live input (§5.1, §5.2).
 */
@Serializable
public data class DurableFourBucketCounts(
    public val awaitingReply: DurableBucketCounts = DurableBucketCounts.Zero,
    public val running: DurableBucketCounts = DurableBucketCounts.Zero,
    public val error: DurableBucketCounts = DurableBucketCounts.Zero,
    public val idle: DurableBucketCounts = DurableBucketCounts.Zero,
) {
    init {
        require(running.durableAwaitCount == running.total && running.durableErrorCount == 0L) {
            "Durable Running bucket contains only non-Ask AwaitPending roots (got $running)."
        }
        require(error.durableAwaitCount == 0L && error.durableErrorCount == error.total) {
            "Durable Error bucket contains only non-Ask Error roots (got $error)."
        }
        require(idle.durableAwaitCount == 0L && idle.durableErrorCount == 0L) {
            "Durable Idle bucket cannot contain AwaitPending or Error roots (got $idle)."
        }
    }

    public operator fun get(bucket: TaskSessionStatus): DurableBucketCounts = when (bucket) {
        TaskSessionStatus.AwaitingReply -> awaitingReply
        TaskSessionStatus.Running -> running
        TaskSessionStatus.Error -> error
        TaskSessionStatus.Idle -> idle
    }

    public companion object {
        public val Zero: DurableFourBucketCounts = DurableFourBucketCounts()
    }
}

/**
 * Live-corrected four-bucket Tasks counts (`Count(q) = Count_D(q, H) + Δ_L(ActiveSet ∩ q)`) (§5.1, §5.2).
 *
 * Moving an Active root from `Error` to `Running` preserves its `durableErrorCount` contribution
 * in `Running` instead of erasing error facts.
 */
@Serializable
public data class DisplayFourBucketCounts(
    public val awaitingReply: DisplayBucketCounts = DisplayBucketCounts.Zero,
    public val running: DisplayBucketCounts = DisplayBucketCounts.Zero,
    public val error: DisplayBucketCounts = DisplayBucketCounts.Zero,
    public val idle: DisplayBucketCounts = DisplayBucketCounts.Zero,
) {
    init {
        require(running.runningCount == running.total) {
            "Display Running bucket requires runningCount == total (got $running)."
        }
        require(error.runningCount == 0L && error.durableAwaitCount == 0L && error.durableErrorCount == error.total) {
            "Display Error bucket contains only non-running non-Ask Error roots (got $error)."
        }
        require(idle.runningCount == 0L && idle.durableAwaitCount == 0L && idle.durableErrorCount == 0L) {
            "Display Idle bucket cannot contain running, AwaitPending, or Error roots (got $idle)."
        }
    }

    public operator fun get(bucket: TaskSessionStatus): DisplayBucketCounts = when (bucket) {
        TaskSessionStatus.AwaitingReply -> awaitingReply
        TaskSessionStatus.Running -> running
        TaskSessionStatus.Error -> error
        TaskSessionStatus.Idle -> idle
    }

    public companion object {
        public val Zero: DisplayFourBucketCounts = DisplayFourBucketCounts()
    }
}

/** Durable aggregate for one Sessions `(environmentId, cwdPath, lifecycle)` partition (§5.2). */
@Serializable
public data class DurableSessionGroupAggregate(
    public val total: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
    public val latestUpdatedAt: Instant? = null,
) {
    init {
        require(total >= 0L) { "total must be non-negative (got $total)." }
        require(durableAwaitCount >= 0L) { "durableAwaitCount must be non-negative (got $durableAwaitCount)." }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        require(durableAwaitCount <= total - durableErrorCount) {
            "durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) cannot exceed total ($total)."
        }
        if (total == 0L) {
            require(latestUpdatedAt == null) {
                "Empty session group aggregate must have latestUpdatedAt == null."
            }
        }
    }

    public companion object {
        public val Zero: DurableSessionGroupAggregate = DurableSessionGroupAggregate()
    }
}

/** Live-corrected display aggregate for one Sessions `(environmentId, cwdPath, lifecycle)` partition (§5.2). */
@Serializable
public data class DisplaySessionGroupAggregate(
    public val total: Long = 0L,
    public val runningCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
    public val latestUpdatedAt: Instant? = null,
) {
    init {
        require(total >= 0L) { "total must be non-negative (got $total)." }
        require(runningCount in 0L..total) {
            "runningCount ($runningCount) must be in 0..total ($total)."
        }
        require(durableAwaitCount in 0L..runningCount) {
            "durableAwaitCount ($durableAwaitCount) must be in 0..runningCount ($runningCount)."
        }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        require(durableAwaitCount <= total - durableErrorCount) {
            "durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) cannot exceed total ($total)."
        }
        if (total == 0L) {
            require(latestUpdatedAt == null) {
                "Empty session group aggregate must have latestUpdatedAt == null."
            }
        }
    }

    public val hasRunning: Boolean get() = runningCount > 0L
    public val hasAwaitingEvent: Boolean get() = durableAwaitCount > 0L
    public val hasError: Boolean get() = durableErrorCount > 0L
}

/**
 * Durable aggregate for a Sessions environment parent under one lifecycle filter (§5.2).
 * [distinctCwdCount] is computed with true deduplication after filtering, never by summing across lifecycles.
 */
@Serializable
public data class DurableEnvironmentSessionAggregate(
    public val distinctCwdCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
    public val latestUpdatedAt: Instant? = null,
) {
    init {
        require(distinctCwdCount >= 0L) { "distinctCwdCount must be non-negative (got $distinctCwdCount)." }
        require(durableAwaitCount >= 0L) { "durableAwaitCount must be non-negative (got $durableAwaitCount)." }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        if (distinctCwdCount == 0L) {
            require(durableAwaitCount == 0L && durableErrorCount == 0L && latestUpdatedAt == null) {
                "Empty environment session aggregate cannot have wait/error counts or latestUpdatedAt."
            }
        }
    }

    public companion object {
        public val Zero: DurableEnvironmentSessionAggregate = DurableEnvironmentSessionAggregate()
    }
}

/** Live-corrected display aggregate for a Sessions environment parent (§5.2). */
@Serializable
public data class DisplayEnvironmentSessionAggregate(
    public val distinctCwdCount: Long = 0L,
    public val runningCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
    public val latestUpdatedAt: Instant? = null,
) {
    init {
        require(distinctCwdCount >= 0L) { "distinctCwdCount must be non-negative (got $distinctCwdCount)." }
        require(durableAwaitCount >= 0L) { "durableAwaitCount must be non-negative (got $durableAwaitCount)." }
        require(runningCount >= durableAwaitCount) {
            "runningCount ($runningCount) must be >= durableAwaitCount ($durableAwaitCount)."
        }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        if (distinctCwdCount == 0L) {
            require(runningCount == 0L && durableAwaitCount == 0L && durableErrorCount == 0L && latestUpdatedAt == null) {
                "Empty environment session aggregate cannot have running/wait/error counts or latestUpdatedAt."
            }
        }
    }

    public val hasRunning: Boolean get() = runningCount > 0L
    public val hasAwaitingEvent: Boolean get() = durableAwaitCount > 0L
    public val hasError: Boolean get() = durableErrorCount > 0L
}

/** Durable direct-child aggregate for one Subagents parent (§5.2). */
@Serializable
public data class DurableSubagentParentAggregate(
    public val childCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
) {
    init {
        require(childCount >= 0L) { "childCount must be non-negative (got $childCount)." }
        require(durableAwaitCount in 0L..childCount) {
            "durableAwaitCount ($durableAwaitCount) must be in 0..childCount ($childCount)."
        }
    }

    public companion object {
        public val Zero: DurableSubagentParentAggregate = DurableSubagentParentAggregate()
    }
}

/** Live-corrected direct-child display aggregate for one Subagents parent (§5.2, §6.3). */
@Serializable
public data class DisplaySubagentParentAggregate(
    public val childCount: Long = 0L,
    public val runningCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
) {
    init {
        require(childCount >= 0L) { "childCount must be non-negative (got $childCount)." }
        require(runningCount in 0L..childCount) {
            "runningCount ($runningCount) must be in 0..childCount ($childCount)."
        }
        require(durableAwaitCount in 0L..runningCount) {
            "durableAwaitCount ($durableAwaitCount) must be in 0..runningCount ($runningCount)."
        }
    }

    public val hasRunning: Boolean get() = runningCount > 0L
    public val hasAwaitingEvent: Boolean get() = durableAwaitCount > 0L
}

/**
 * Durable root-level schedule count joined with the root's [DurableAgentState] / [AgentProjection]
 * by [rootAgentId], without copying root name, running, error, or ask facts (§1.6, §5.2).
 */
@Serializable
public data class DurableScheduleRootAggregate(
    public val rootAgentId: AgentId,
    public val scheduleCount: Long,
) {
    init {
        require(scheduleCount >= 0L) { "scheduleCount must be non-negative (got $scheduleCount)." }
    }
}

/**
 * Durable aggregate for a Schedules environment parent (§5.2).
 * [distinctRootCount], [durableAwaitCount], and [durableErrorCount] deduplicate by scheduled root.
 */
@Serializable
public data class DurableScheduleEnvironmentAggregate(
    public val distinctRootCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
) {
    init {
        require(distinctRootCount >= 0L) { "distinctRootCount must be non-negative (got $distinctRootCount)." }
        require(durableAwaitCount >= 0L) { "durableAwaitCount must be non-negative (got $durableAwaitCount)." }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        require(durableAwaitCount <= distinctRootCount - durableErrorCount) {
            "durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) cannot exceed distinctRootCount ($distinctRootCount)."
        }
    }

    public companion object {
        public val Zero: DurableScheduleEnvironmentAggregate = DurableScheduleEnvironmentAggregate()
    }
}

/**
 * Live-corrected display aggregate for a Schedules environment parent deduplicated by root (§5.2).
 * Multiple schedules on one root contribute at most once to [runningCount].
 */
@Serializable
public data class DisplayScheduleEnvironmentAggregate(
    public val distinctRootCount: Long = 0L,
    public val runningCount: Long = 0L,
    public val durableAwaitCount: Long = 0L,
    public val durableErrorCount: Long = 0L,
) {
    init {
        require(distinctRootCount >= 0L) { "distinctRootCount must be non-negative (got $distinctRootCount)." }
        require(runningCount in 0L..distinctRootCount) {
            "runningCount ($runningCount) must be in 0..distinctRootCount ($distinctRootCount)."
        }
        require(durableAwaitCount in 0L..runningCount) {
            "durableAwaitCount ($durableAwaitCount) must be in 0..runningCount ($runningCount)."
        }
        require(durableErrorCount >= 0L) { "durableErrorCount must be non-negative (got $durableErrorCount)." }
        require(durableAwaitCount <= distinctRootCount - durableErrorCount) {
            "durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) cannot exceed distinctRootCount ($distinctRootCount)."
        }
    }

    public val hasRunning: Boolean get() = runningCount > 0L
    public val hasAwaitingEvent: Boolean get() = durableAwaitCount > 0L
    public val hasError: Boolean get() = durableErrorCount > 0L
}

/** Atomic key for a durable Tasks aggregate partition `(statusBucket, environmentId, lifecycle)` (§5.2). */
@Serializable
public data class TasksAggregateKey(
    public val bucket: TaskSessionStatus,
    public val environmentId: String,
    public val lifecycleKind: SessionLifecycleKind,
) {
    init {
        require(environmentId.isNotBlank()) { "environmentId must not be blank." }
    }
}

/** Atomic key for a durable Sessions group partition `(environmentId, cwdPath, lifecycle)` (§5.2). */
@Serializable
public data class SessionGroupAggregateKey(
    public val cwd: AgentCwd,
    public val lifecycleKind: SessionLifecycleKind,
)

/**
 * Minimal grouping, filtering, sorting, and independent count contribution of a durable Agent,
 * derived directly from [DurableAgentState] without duplicating full Agent mirrors (§2.2, §5.2).
 */
@Serializable
public sealed interface AgentIndexFacts

/** Minimal durable index and aggregate contribution for a root Agent (§2.2, §5.1, §5.2). */
@Serializable
@SerialName("root")
public data class RootIndexFacts(
    public val cwd: AgentCwd,
    public val lifecycleKind: SessionLifecycleKind,
    public val hasPendingAsk: Boolean,
    public val awaitingEvent: Boolean,
    public val hasError: Boolean,
    public val updatedAt: Instant?,
) : AgentIndexFacts {
    init {
        require(!(awaitingEvent && hasError)) {
            "A root cannot be both AwaitPending and Error simultaneously."
        }
    }

    /** Durable Tasks bucket `b_D(i)` derived strictly from durable facts. */
    public val durableBucket: TaskSessionStatus
        get() = TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = false,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )

    /** Atomic Tasks partition key `(b_D(i), environmentId, lifecycleKind)`. */
    public val tasksKey: TasksAggregateKey
        get() = TasksAggregateKey(
            bucket = durableBucket,
            environmentId = cwd.environmentId,
            lifecycleKind = lifecycleKind,
        )

    /** Atomic Sessions group key `(cwd, lifecycleKind)`. */
    public val sessionGroupKey: SessionGroupAggregateKey
        get() = SessionGroupAggregateKey(
            cwd = cwd,
            lifecycleKind = lifecycleKind,
        )

    /** Single-root durable count contribution `(1, awaitingEvent, hasError)`. */
    public val durableContribution: DurableBucketCounts
        get() = DurableBucketCounts(
            total = 1L,
            durableAwaitCount = if (awaitingEvent) 1L else 0L,
            durableErrorCount = if (hasError) 1L else 0L,
        )
}

/** Minimal durable index and aggregate contribution for a direct subagent (§2.2, §5.2, §5.4). */
@Serializable
@SerialName("subagent")
public data class SubagentIndexFacts(
    public val parentAgentId: AgentId,
    public val awaitingEvent: Boolean,
    public val activityAt: Instant?,
) : AgentIndexFacts

/**
 * One intermediate durable change step for a root Agent before batch folding (§2.6, §5.2).
 * [before] is null on creation; [after] is null on deletion.
 */
@Serializable
public data class RootIndexTransition(
    public val before: RootIndexFacts?,
    public val after: RootIndexFacts?,
) {
    init {
        require(before != null || after != null) {
            "RootIndexTransition requires at least one non-null endpoint."
        }
    }
}

/** Reason why live-corrected totals cannot be declared exact (§5.1, §5.2). */
@Serializable
public enum class AggregateMisalignmentReason {
    /** Caller has not established alignment between durable aggregates and `ActiveSet` at one confirmed `H`. */
    @SerialName("not_aligned")
    NotAligned,

    /** Supplied `ActiveSet` contained conflicting [AgentProjection] entries for the same [AgentId]. */
    @SerialName("duplicate_conflicting_active_agent")
    DuplicateConflictingActiveAgent,

    /** Subtracting an `ActiveSet` contribution underflowed durable counts, contradicting alignment. */
    @SerialName("durable_count_underflow")
    DurableCountUnderflow,

    /** Active contributions exceeded durable entity or independent-indicator bounds, contradicting alignment. */
    @SerialName("durable_bound_exceeded")
    DurableBoundExceeded,

    /** Counter arithmetic would overflow [Long.MAX_VALUE]. */
    @SerialName("count_overflow")
    CountOverflow,
}

/**
 * Result of applying live `ActiveSet` correction to durable aggregates (§5.1, §5.2).
 * Unaligned or inconsistent inputs never return [Exact].
 */
public sealed interface AlignedAggregateResult<out T> {
    public data class Exact<out T>(public val value: T) : AlignedAggregateResult<T>

    public data class Unaligned(public val reason: AggregateMisalignmentReason) : AlignedAggregateResult<Nothing>
}

/** Server-side pre-fold eligibility for the monotonic `max(updatedAt)` hot path (§5.2). */
@Serializable
public enum class HotPathEligibility {
    /** Every intermediate transition preserved bucket, group, lifecycle, and independent counts with non-decreasing `updatedAt`. */
    @SerialName("monotonic_updated_at_only")
    MonotonicUpdatedAtOnly,

    /** At least one intermediate transition invalidated the hot path; emit authoritative replacement at `H_new`. */
    @SerialName("requires_authoritative_replacement")
    RequiresAuthoritativeReplacement,
}

/** Outcome of the client-side monotonic `max(updatedAt)` hot-path guard (§5.2 condition 2). */
public sealed interface MonotonicLatestUpdatedAtResult<out T> {
    /** Complete, continuous, aligned aggregate updated strictly via monotonic `max(latestUpdatedAt)` without modifying counts. */
    public data class Applied<out T>(public val aggregate: T) : MonotonicLatestUpdatedAtResult<T>

    /** Aggregate is absent, empty, incomplete, non-continuous, or unaligned; do not fabricate counts. */
    public data object RequiresAuthoritativeAggregate : MonotonicLatestUpdatedAtResult<Nothing>
}

/**
 * Durable Tasks four-bucket classification `b_D(i)` derived from [DurableAgentState] without live
 * state (§5.1). Returns `null` for subagents, whose pending asks belong to their parent (§6.3).
 */
public fun DurableAgentState.durableTaskBucket(): TaskSessionStatus? =
    if (!identity.isRoot) {
        null
    } else {
        TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = false,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )
    }

/**
 * Final Tasks four-bucket classification `b(i)` derived from [AgentProjection] (§5.1).
 * Returns `null` for subagents (§6.3).
 */
public fun AgentProjection.displayTaskBucket(): TaskSessionStatus? =
    if (!identity.isRoot) {
        null
    } else {
        TaskSessionStatus.fromFacts(
            hasPendingAsk = durable.hasPendingAsk,
            running = live is LiveTurnState.Active,
            awaitingEvent = durable.awaitingEvent,
            hasError = durable.hasError,
        )
    }

/**
 * True iff [this] projection moves 1 root from its durable `Error` or `Idle` bucket into `Running`:
 * `identity.isRoot && live is LiveTurnState.Active && !durable.hasPendingAsk && durable.durablePhase != DurablePhase.AwaitPending` (§5.1).
 */
public fun AgentProjection.shiftsTaskBucketFromDurable(): Boolean =
    identity.isRoot &&
        live is LiveTurnState.Active &&
        !durable.hasPendingAsk &&
        durable.durablePhase != DurablePhase.AwaitPending

/** Projects minimal index and aggregate contribution facts directly from [DurableAgentState]. */
public fun DurableAgentState.toIndexFacts(): AgentIndexFacts =
    if (identity.isRoot) {
        RootIndexFacts(
            cwd = cwd,
            lifecycleKind = checkNotNull(lifecycle).kind,
            hasPendingAsk = hasPendingAsk,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
            updatedAt = updatedAt,
        )
    } else {
        SubagentIndexFacts(
            parentAgentId = checkNotNull(identity.parentAgentId),
            awaitingEvent = awaitingEvent,
            activityAt = activityAt,
        )
    }

/** Projects [RootIndexFacts] for a root [DurableAgentState], or `null` for a subagent. */
public fun DurableAgentState.toRootIndexFactsOrNull(): RootIndexFacts? =
    toIndexFacts() as? RootIndexFacts

/**
 * Applies aligned `ActiveSet` live correction to durable Tasks four-bucket counts (§5.1, §5.2):
 * `Count(q) = Count_D(q, H) + Σ_{i ∈ ActiveSet ∩ q} (e_{b(i)} - e_{b_D(i)})`, preserving
 * independent `durableAwaitCount`, `durableErrorCount`, and `runningCount` in every bucket.
 *
 * Returns [AlignedAggregateResult.Unaligned] whenever [aligned] is false or [activeSet]
 * contradicts [durableCounts].
 */
public expect fun applyTasksLiveCorrection(
    durableCounts: DurableFourBucketCounts,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
    filter: RootLifecycleFilter = RootLifecycleFilter(),
    environmentId: String? = null,
): AlignedAggregateResult<DisplayFourBucketCounts>

/**
 * Applies aligned `ActiveSet` live correction to a Sessions `(environmentId, cwdPath, lifecycle)`
 * durable aggregate without modifying durable counts or `latestUpdatedAt` (§5.2).
 */
public expect fun applySessionGroupLiveCorrection(
    key: SessionGroupAggregateKey,
    durableAggregate: DurableSessionGroupAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
): AlignedAggregateResult<DisplaySessionGroupAggregate>

/**
 * Applies aligned `ActiveSet` live correction to a Sessions environment parent aggregate under
 * [filter] without summing `distinctCwdCount` across lifecycles (§5.2).
 */
public expect fun applyEnvironmentSessionLiveCorrection(
    environmentId: String,
    durableAggregate: DurableEnvironmentSessionAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
    filter: RootLifecycleFilter = RootLifecycleFilter(),
): AlignedAggregateResult<DisplayEnvironmentSessionAggregate>

/**
 * Applies aligned `ActiveSet` live correction to a Subagents direct-parent aggregate (§5.2, §6.3).
 */
public expect fun applySubagentParentLiveCorrection(
    parentAgentId: AgentId,
    durableAggregate: DurableSubagentParentAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
): AlignedAggregateResult<DisplaySubagentParentAggregate>

/**
 * Applies aligned `ActiveSet` live correction to a Schedules environment parent aggregate,
 * deduplicating strictly by scheduled root so multiple schedules on one root never double-count
 * running state (§5.2).
 */
public expect fun applyScheduleEnvironmentLiveCorrection(
    environmentId: String,
    durableAggregate: DurableScheduleEnvironmentAggregate,
    activeSet: Collection<AgentProjection>,
    aligned: Boolean,
): AlignedAggregateResult<DisplayScheduleEnvironmentAggregate>

/**
 * Checks whether one intermediate durable root transition satisfies the §5.2 monotonic
 * `max(updatedAt)` hot-path condition:
 * `oldBucket == newBucket && oldGroup == newGroup && oldLifecycle == newLifecycle &&
 * all independent count contributions unchanged && newUpdatedAt >= oldUpdatedAt`.
 *
 * Creations, deletions, and timestamp regressions (including non-null -> null) return `false`.
 */
public expect fun isMonotonicUpdatedAtStep(
    before: RootIndexFacts?,
    after: RootIndexFacts?,
): Boolean

/**
 * Evaluates server-side hot-path eligibility over all intermediate transitions affecting a single
 * aggregate key before folding (§2.6, §5.2). Any single non-qualifying intermediate transition
 * (such as `100 -> 200 -> 150`) disqualifies the entire key.
 */
public expect fun evaluateMonotonicUpdatedAtHotPath(
    transitions: List<RootIndexTransition>,
): HotPathEligibility

/**
 * Classifies every [SessionGroupAggregateKey] touched by any intermediate transition in
 * [transitions] before folding (§2.6 step 3, §5.2 condition 1), covering intermediate groups in
 * multi-hop moves (`A -> B -> C`).
 */
public expect fun classifyAffectedSessionGroupHotPaths(
    transitions: List<RootIndexTransition>,
): Map<SessionGroupAggregateKey, HotPathEligibility>

/**
 * Classifies every environment ID touched by any intermediate transition in [transitions] before
 * folding (§2.6 step 3, §5.2 condition 1), disqualifying cross-cwd moves within the same
 * environment because `distinctCwdCount` may change.
 */
public expect fun classifyAffectedEnvironmentHotPaths(
    transitions: List<RootIndexTransition>,
): Map<String, HotPathEligibility>

/**
 * Client-side monotonic `max(latestUpdatedAt)` hot-path guard for a Sessions group (§5.2 condition 2).
 * Only updates `latestUpdatedAt` when [current] is non-null, non-empty, and
 * [hasCompleteContinuousAlignedAggregate] holds; never modifies counts or fabricates unknown groups.
 */
public expect fun applyMonotonicLatestUpdatedAt(
    current: DurableSessionGroupAggregate?,
    candidateUpdatedAt: Instant?,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableSessionGroupAggregate>

/**
 * Client-side monotonic `max(latestUpdatedAt)` hot-path guard for a Sessions environment parent
 * (§5.2 condition 2). Never modifies counts or fabricates unknown environment aggregates.
 */
public expect fun applyMonotonicLatestUpdatedAt(
    current: DurableEnvironmentSessionAggregate?,
    candidateUpdatedAt: Instant?,
    hasCompleteContinuousAlignedAggregate: Boolean,
): MonotonicLatestUpdatedAtResult<DurableEnvironmentSessionAggregate>
