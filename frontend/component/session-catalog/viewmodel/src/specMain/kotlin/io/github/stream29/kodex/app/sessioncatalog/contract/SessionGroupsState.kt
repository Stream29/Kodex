package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public typealias SessionGroupKey = Key

public inline val UnifiedSessionGroupSummary.key: SessionGroupKey
    get() = SessionGroupKey(environmentId, cwd)

public val UnifiedSessionGroupSummary.hasDisplayRunning: Boolean
    get() = partitions.values.any { it.hasRunning || it.hasAwaitingEvent }

public val UnifiedSessionGroupSummary.hasError: Boolean
    get() = partitions.values.any { it.hasError }

public val UnifiedSessionGroupSummary.latestUpdatedAt: Instant?
    get() = partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()

public expect fun defaultSessionCatalogEnvironmentsState(): StateFlow<List<EnvironmentDescriptor>>

/** A global/unbound directory action has no environment constraint; a named target must be online. */
@Suppress("NOTHING_TO_INLINE")
public inline fun canStartSessionIn(environmentId: String?, status: EnvironmentStatus?): Boolean =
    environmentId.isNullOrBlank() || status == EnvironmentStatus.Online

/** Structural index only. The lifecycle partition belongs to this query, not to command admission. */
public data class SessionCatalogRow(
    public val agentId: AgentId,
    public val cwd: String?,
    public val environmentId: String,
    public val lifecycleKind: SessionLifecycleKind?,
)

/**
 * Returns the target archived flag for a known root: `true` to archive an active root,
 * `false` to unarchive an archived root when [showArchived] is enabled, or `null` for no action.
 */
@Suppress("NOTHING_TO_INLINE")
public inline fun AgentSummary?.catalogArchiveTarget(showArchived: Boolean): Boolean? {
    if (this == null || role != AgentTabRole.Root) return null
    return when (lifecycle?.value) {
        SessionLifecycle.Active -> true
        is SessionLifecycle.Archived -> if (showArchived) false else null
        SessionLifecycle.Scheduled, null -> null
    }
}

public data class SessionGroupFocus(public val key: SessionGroupKey?, public val rootAgentId: AgentId)

public data class SessionGroupRows(public val entries: List<SessionCatalogRow>, public val hiddenCount: Int)

/**
 * Host-local persisted manual fold overrides for the Sessions sidebar.
 * Intentionally excludes auto-expansion results, `showArchived`, `showScheduled`, search terms,
 * and `pageLimits`.
 */
public data class SessionCatalogManualFolds(
    public val manualEnvironmentExpansion: Map<String, Boolean> = emptyMap(),
    public val manualExpansion: Map<SessionGroupKey, Boolean> = emptyMap(),
) {
    public val isEmpty: Boolean
        get() = manualEnvironmentExpansion.isEmpty() && manualExpansion.isEmpty()
}

/**
 * Host-local persisted manual environment fold overrides for the Tasks sidebar.
 * Intentionally excludes `showArchived`, `showScheduled`, `idleLimit`, and `hiddenIdleCount`.
 */
public data class TasksCatalogManualFolds(
    public val manualEnvironmentExpansion: Map<TaskEnvironmentKey, Boolean> = emptyMap(),
) {
    public val isEmpty: Boolean
        get() = manualEnvironmentExpansion.isEmpty()
}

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
    public val groupAggregates: Map<SessionGroupKey, DisplaySessionGroupAggregate> = emptyMap(),
    public val environmentAggregates: Map<String, DisplayEnvironmentSessionAggregate> = emptyMap(),
    public val hasMoreGroups: Boolean = false,
    public val groupHeadTailKey: DurableSortKey.SessionGroupHeadKey? = null,
    public val groupPrefixComplete: Boolean = true,
    public val pageSegmentBounds: Map<SessionGroupKey, QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>> = emptyMap(),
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

    /**
     * @param focus Optional current focus; `null` or a focus with `key == null` means no focus
     * key is applied and never matches.
     */
    public fun isEnvironmentExpanded(environmentId: String, focus: SessionGroupFocus?): Boolean =
        expansion.isEnvironmentExpanded(environmentId, focus?.key)

    /**
     * @param focus Optional current focus; `null` or a focus with `key == null` means no focus
     * key is applied and never matches. `Key(env, null)` remains a valid directory key.
     */
    public fun isDirectoryExpanded(key: SessionGroupKey, focus: SessionGroupFocus?): Boolean =
        expansion.isDirectoryExpanded(key, focus?.key)

    public fun pageLimit(key: SessionGroupKey): Int = pageLimits[key] ?: DefaultCatalogPageLimit

    public fun visibleEntries(key: SessionGroupKey): List<SessionCatalogRow> {
        if (key !in visibleKeys) return emptyList()
        return pages[key]?.entries.orEmpty().asSequence()
            .filter { it.lifecycleKind?.let(::isLifecycleVisible) == true }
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
        TaskSessionStatus.Error -> "Error"
        TaskSessionStatus.Idle -> "Idle"
    }

public data class TaskSessionGroup(
    public val status: TaskSessionStatus,
    public val rows: List<SessionCatalogRow>,
    public val totalCount: Long? = null,
) {
    public val title: String get() = status.displayTitle

    /** Authoritative full bucket total when aligned aggregates are available, falling back to loaded row count. */
    public val effectiveCount: Long get() = totalCount ?: rows.size.toLong()
}

public const val InitialTasksIdleLimit: Int = 20

/** Null groups means loading; otherwise all four groups are present in priority order. */
public data class TasksCatalogState(
    public val groups: List<TaskSessionGroup>? = null,
    public val showArchived: Boolean = false,
    public val showScheduled: Boolean = false,
    public val manualEnvironmentExpansion: Map<TaskEnvironmentKey, Boolean> = emptyMap(),
    public val idleLimit: Int = InitialTasksIdleLimit,
    public val hiddenIdleCount: Int = 0,
    public val failure: Throwable? = null,
    public val bucketCounts: DisplayFourBucketCounts? = null,
    public val environmentBucketCounts: Map<String, DisplayFourBucketCounts> = emptyMap(),
    public val totalIdleCount: Long? = null,
) {
    public fun isEnvironmentExpanded(key: TaskEnvironmentKey): Boolean =
        manualEnvironmentExpansion[key] ?: true

    /** Authoritative live-corrected counts and independent wait/error/running hints for a Tasks environment header (§5.1–§5.2). */
    public fun foldedEnvironmentCounts(key: TaskEnvironmentKey): DisplayBucketCounts? =
        environmentBucketCounts[key.environmentId]?.get(key.status)
}
