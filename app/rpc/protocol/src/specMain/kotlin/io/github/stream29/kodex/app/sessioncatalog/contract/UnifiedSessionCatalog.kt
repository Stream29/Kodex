package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Identifies a top-level session; equal numeric IDs in different runtimes are distinct. */
@Serializable
public sealed interface SessionRef {
    @Serializable
    @SerialName("built_in")
    public data class BuiltIn(public val rootAgentId: AgentId) : SessionRef

    @Serializable
    @SerialName("acp")
    public data class Acp(public val sessionId: AcpSessionId) : SessionRef
}

/** Declaration order is the order of the Tasks groups. */
@Serializable
public enum class TaskSessionStatus { AwaitingReply, Running, AwaitingEvent, Idle }

@Serializable
public data class UnifiedSessionEntry(
    public val ref: SessionRef,
    public val name: String?,
    public val cwd: String?,
    public val environmentId: String,
    public val archived: Boolean,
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
)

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
)

@Serializable
public data class UnifiedSessionGroupPage(
    public val environmentId: String,
    public val entries: List<UnifiedSessionEntry>,
    /** Matching entries omitted by the limit. */
    public val hiddenCount: Int,
)

/** Ordered by status priority, then `updatedAt` (newest first, nulls last), then descending internal session ID. */
@Serializable
public data class UnifiedTasksSnapshot(public val entries: List<UnifiedSessionEntry>)

@Serializable
public data class UnifiedSessionGroupQuery(
    public val environmentId: String,
    public val cwd: String?,
    public val includeArchived: Boolean = false,
    public val includeScheduled: Boolean = false,
    /** Applied after both visibility filters; zero returns only the matching count. */
    public val limit: Int? = null,
)

@Serializable
public data class UnifiedTasksQuery(
    public val includeArchived: Boolean = false,
    public val includeScheduled: Boolean = false,
)
