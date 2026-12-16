package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public typealias SessionGroupKey = Key

public inline val UnifiedSessionGroupSummary.key: SessionGroupKey
    get() = SessionGroupKey(environmentId, cwd)

public val UnifiedSessionGroupSummary.hasRunning: Boolean
    get() = partitions.values.any { it.hasRunning }

public val UnifiedSessionGroupSummary.hasError: Boolean
    get() = partitions.values.any { it.hasError }

public val UnifiedSessionGroupSummary.latestUpdatedAt: Instant?
    get() = partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()

public expect fun defaultSessionCatalogEnvironmentsState(): StateFlow<List<EnvironmentDescriptor>>

/** `running` is runtime turn activity, not the display group or environment's reachability. */
@Suppress("NOTHING_TO_INLINE")
public inline fun canDeleteSession(running: Boolean): Boolean = !running

/** A global/unbound directory action has no environment constraint; a named target must be online. */
@Suppress("NOTHING_TO_INLINE")
public inline fun canStartSessionIn(environmentId: String?, status: EnvironmentStatus?): Boolean =
    environmentId.isNullOrBlank() || status == EnvironmentStatus.Online

/** Authoritative catalog snapshots and their independent BusinessWire invalidation feed. */
public interface SessionGroupReads {
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /**
     * G87 frame revisions. The shared RPC source assigns each reconnect a fresh revision,
     * even when its initial wire nonce repeats. Replayed revisions identify covered reads.
     */
    public fun unifiedSessionCatalogNonce(): Flow<Long>
    public suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult
    public suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot
}

/** Common row data; runtime identity is used for commands, not for presentation. */
public data class SessionCatalogRow(
    public val rootAgentId: AgentId,
    public val name: String?,
    public val cwd: String?,
    public val environmentId: String,
    public val lifecycle: SessionLifecycle? = SessionLifecycle.Active,
    public val running: Boolean,
    public val hasPendingAsk: Boolean,
    public val awaitingEvent: Boolean = false,
    public val hasError: Boolean = false,
    public val offline: Boolean,
    public val updatedAt: Instant?,
    public val createdAt: Instant?,
    public val runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    public val clientConfigId: String? = null,
    public val environmentDisplayName: String? = null,
    public val completionStatus: AgentCompletionOutcome? = null,
    public val isChild: Boolean = false,
) {
    init {
        require(isChild || completionStatus == null) {
            "Root SessionCatalogRow cannot carry completionStatus."
        }
        require(!isChild || lifecycle == null) {
            "Subagent SessionCatalogRow cannot carry SessionLifecycle."
        }
    }

    public val archived: Boolean get() = !isChild && lifecycle?.isArchived == true
    public val hasSchedule: Boolean get() = !isChild && lifecycle?.isScheduled == true
    public val completionLabel: String? get() = if (!isChild) null else when (completionStatus) {
        AgentCompletionOutcome.Success -> "Completed"
        AgentCompletionOutcome.Failure -> "Failed"
        null -> null
    }
    /** For display only. Actions and keys must use [rootAgentId]. */
    public val displayId: Int get() = rootAgentId.value
    public val title: String get() = name?.takeIf { it.isNotBlank() } ?: if (isChild) "Agent #$displayId" else "Session $displayId"
    /** Row-only display projection: hides relative updated time while the session is running. */
    public val visibleUpdatedAt: Instant? get() = if (running) null else updatedAt
    public val environmentDisplayLabel: String
        get() = environmentDisplayName?.takeIf(String::isNotBlank) ?: "Unknown"
}

public data class SessionGroupFocus(public val key: SessionGroupKey?, public val rootAgentId: AgentId)

public data class SessionGroupRows(public val entries: List<SessionCatalogRow>, public val hiddenCount: Int)

/** Null groups means initial loading. Local choices survive panel unmount. */
public data class SessionGroupsState(
    public val groups: List<UnifiedSessionGroupSummary>? = null,
    public val pages: Map<SessionGroupKey, SessionGroupRows> = emptyMap(),
    public val manualExpansion: Map<SessionGroupKey, Boolean> = emptyMap(),
    public val pageLimits: Map<SessionGroupKey, Int> = emptyMap(),
    public val showArchived: Boolean = false,
    public val showScheduled: Boolean = false,
    public val manualEnvironmentExpansion: Map<String, Boolean> = emptyMap(),
    public val failure: Throwable? = null,
) {
    public fun isLifecycleVisible(kind: SessionLifecycleKind): Boolean = when (kind) {
        SessionLifecycleKind.Active -> true
        SessionLifecycleKind.Scheduled -> showScheduled
        SessionLifecycleKind.Archived -> showArchived
    }

    public fun query(focusKey: SessionGroupKey?): CatalogReadQuery.View = CatalogReadQuery.View(
        showArchived, showScheduled, focusKey,
        manualEnvironmentExpansion.map { (id, expanded) -> EnvExpansion(id, expanded) },
        manualExpansion.map { (key, expanded) -> Expansion(key, expanded) },
        pageLimits.map { (key, limit) -> Limit(key, limit) },
    )

    private val expansion = CatalogExpansion(groups.orEmpty(), query(null))
    public val visibleGroups: List<UnifiedSessionGroupSummary>? = groups?.let { expansion.visibleGroups }
    private val visibleKeys = visibleGroups.orEmpty().mapTo(hashSetOf()) { it.key }

    public fun isEnvironmentExpanded(environmentId: String, focus: SessionGroupFocus?): Boolean =
        if (focus?.key?.environmentId == environmentId) manualEnvironmentExpansion[environmentId] ?: true
        else expansion.isEnvironmentExpanded(environmentId)

    public fun isDirectoryExpanded(key: SessionGroupKey, focus: SessionGroupFocus?): Boolean =
        if (focus?.key == key) manualExpansion[key] ?: true else expansion.isDirectoryExpanded(key)

    public fun pageLimit(key: SessionGroupKey): Int = pageLimits[key] ?: DefaultCatalogPageLimit

    public fun visibleEntries(key: SessionGroupKey): List<SessionCatalogRow> {
        if (key !in visibleKeys) return emptyList()
        return pages[key]?.entries.orEmpty().asSequence()
            .filter { it.lifecycle != null && isLifecycleVisible(it.lifecycle.kind) }
            .take(pageLimit(key)).toList()
    }
}

public data class TaskEnvironmentKey(
    public val status: TaskSessionStatus,
    public val environmentId: String,
)

public val TaskSessionStatus.displayTitle: String
    get() = when (this) {
        TaskSessionStatus.AwaitingReply -> "Awaiting reply"
        TaskSessionStatus.Running -> "Running"
        TaskSessionStatus.AwaitingEvent -> "Awaiting event"
        TaskSessionStatus.Error -> "Error"
        TaskSessionStatus.Idle -> "Idle"
    }

public data class TaskSessionGroup(
    public val status: TaskSessionStatus,
    public val rows: List<SessionCatalogRow>,
) {
    public val title: String get() = status.displayTitle
}

/** Null groups means loading; otherwise all five groups are present in priority order. */
public data class TasksCatalogState(
    public val groups: List<TaskSessionGroup>? = null,
    public val showArchived: Boolean = false,
    public val showScheduled: Boolean = false,
    public val manualEnvironmentExpansion: Map<TaskEnvironmentKey, Boolean> = emptyMap(),
    public val idleLimit: Int = 20,
    public val hiddenIdleCount: Int = 0,
    public val failure: Throwable? = null,
) {
    public fun isEnvironmentExpanded(key: TaskEnvironmentKey): Boolean =
        manualEnvironmentExpansion[key] ?: true
}
