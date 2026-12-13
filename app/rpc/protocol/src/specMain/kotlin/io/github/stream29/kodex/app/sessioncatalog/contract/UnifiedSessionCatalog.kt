package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Active runner kind materialized onto `sessions.runner_kind`. */
@Serializable
public enum class SessionRunnerKind {
    @SerialName("responses") Responses,
    @SerialName("acp") Acp,
}

/** Declaration order is the order of the Tasks groups. */
@Serializable
public enum class TaskSessionStatus {
    AwaitingReply,
    Running,
    AwaitingEvent,
    Error,
    Idle;

    public companion object {
        /** Deterministic bucket priority: AwaitingReply > Running > AwaitingEvent > Error > Idle. */
        public fun fromFacts(
            hasPendingAsk: Boolean,
            running: Boolean,
            awaitingEvent: Boolean,
            hasError: Boolean,
        ): TaskSessionStatus = when {
            hasPendingAsk -> AwaitingReply
            running -> Running
            awaitingEvent -> AwaitingEvent
            hasError -> Error
            else -> Idle
        }
    }
}

@Serializable
public data class UnifiedSessionEntry(
    public val rootAgentId: AgentId,
    public val runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    public val name: String?,
    public val cwd: String?,
    public val environmentId: String,
    public val lifecycle: SessionLifecycle,
    public val completionStatus: AgentCompletionOutcome?,
    public val running: Boolean,
    public val hasPendingAsk: Boolean,
    public val awaitingEvent: Boolean,
    public val hasError: Boolean,
    /** Reachability does not change [taskStatus]. */
    public val environmentOnline: Boolean,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
    public val clientConfigId: String? = null,
) {
    /** First matching status in priority order. The independent facts above remain available. */
    public val taskStatus: TaskSessionStatus
        get() = TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = running,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )
}

/** Per-lifecycle partition summary for one `(environmentId, cwd)` workspace group. */
@Serializable
public data class UnifiedSessionGroupPartition(
    public val hasRunning: Boolean,
    public val hasError: Boolean,
    public val latestUpdatedAt: Instant?,
)

/**
 * Workspace group head partitioned uniquely by [SessionLifecycleKind] (`active`, `scheduled`, `archived`).
 *
 * Group-level visibility, running, error, and ordering summaries are always derived from the
 * currently visible partitions rather than duplicated on the wire.
 */
@Serializable
public data class UnifiedSessionGroupSummary(
    public val environmentId: String,
    public val cwd: String?,
    public val partitions: Map<SessionLifecycleKind, UnifiedSessionGroupPartition>,
) {
    init {
        require(partitions.isNotEmpty()) { "UnifiedSessionGroupSummary.partitions must not be empty." }
    }

    /** Returns only the partitions visible under the active schedule and archive visibility toggles. */
    public fun visiblePartitions(
        includeScheduled: Boolean,
        includeArchived: Boolean,
    ): Map<SessionLifecycleKind, UnifiedSessionGroupPartition> =
        partitions.filterKeys { kind ->
            when (kind) {
                SessionLifecycleKind.Active -> true
                SessionLifecycleKind.Scheduled -> includeScheduled
                SessionLifecycleKind.Archived -> includeArchived
            }
        }
}

@Serializable
public data class UnifiedSessionGroupPage(
    public val environmentId: String,
    public val entries: List<UnifiedSessionEntry>,
    /** Matching entries omitted by the limit. */
    public val hiddenCount: Int,
)

/** Ordered by status priority, then `updatedAt` (newest first, nulls last), then descending rootAgentId. */
@Serializable
public data class UnifiedTasksSnapshot(
    public val entries: List<UnifiedSessionEntry>,
    public val hiddenIdleCount: Int = 0,
)

@Serializable
public data class UnifiedSessionGroupQuery(
    public val environmentId: String,
    public val cwd: String?,
    public val includeArchived: Boolean = false,
    public val includeScheduled: Boolean = false,
    /** Applied after both visibility filters; null uses the default page of five and zero returns only the count. */
    public val limit: Int? = null,
)

@Serializable
public data class UnifiedTasksQuery(
    public val includeArchived: Boolean = false,
    public val includeScheduled: Boolean = false,
    /** Active buckets are never capped. Null uses the server's default Idle page size (20). */
    public val idleLimit: Int? = null,
)
