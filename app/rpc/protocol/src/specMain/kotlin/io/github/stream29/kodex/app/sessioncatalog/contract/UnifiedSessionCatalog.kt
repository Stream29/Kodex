package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
public enum class TaskSessionStatus { AwaitingReply, Running, AwaitingEvent, Idle }

@Serializable
public data class UnifiedSessionEntry(
    public val rootAgentId: AgentId,
    public val runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    public val name: String?,
    public val cwd: String?,
    public val environmentId: String,
    public val completionStatus: AgentCompletionOutcome?,
    public val hasSchedule: Boolean,
    public val running: Boolean,
    public val hasPendingAsk: Boolean,
    public val awaitingEvent: Boolean,
    /** First matching status in priority order. The independent facts above remain available. */
    public val taskStatus: TaskSessionStatus,
    /** Reachability does not change [taskStatus]. */
    public val environmentOnline: Boolean,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
    public val clientConfigId: String? = null,
) {
    public val archived: Boolean get() = completionStatus != null

    public constructor(
        rootAgentId: AgentId, runnerKind: SessionRunnerKind = SessionRunnerKind.Responses, name: String?,
        cwd: String?, environmentId: String, archived: Boolean, hasSchedule: Boolean, running: Boolean,
        hasPendingAsk: Boolean, awaitingEvent: Boolean, taskStatus: TaskSessionStatus, environmentOnline: Boolean,
        createdAt: Instant?, updatedAt: Instant?, clientConfigId: String? = null,
    ) : this(
        rootAgentId, runnerKind, name, cwd, environmentId, AgentCompletionOutcome.Success.takeIf { archived },
        hasSchedule, running, hasPendingAsk, awaitingEvent, taskStatus, environmentOnline, createdAt, updatedAt, clientConfigId,
    )
}

/** The last four flags describe exact archive/schedule combinations, not overlapping counts. */
@Serializable
public data class UnifiedSessionGroupSummary(
    public val environmentId: String,
    public val cwd: String?,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasDefaultVisible: Boolean,
    public val hasArchivedOnly: Boolean,
    public val hasScheduledOnly: Boolean,
    public val hasArchivedAndScheduled: Boolean,
    /** Exact partitions; an empty list represents an older producer. */
    public val partitions: List<UnifiedSessionGroupPartition> = emptyList(),
)

@Serializable
public data class UnifiedSessionGroupPartition(
    public val archived: Boolean,
    public val scheduled: Boolean,
    public val hasRunning: Boolean,
    public val latestUpdatedAt: Instant?,
)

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
