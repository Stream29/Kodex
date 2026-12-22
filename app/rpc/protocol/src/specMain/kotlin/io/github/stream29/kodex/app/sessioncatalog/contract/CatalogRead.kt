package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class Key(public val environmentId: String, public val cwd: String?)

@Serializable
public data class EnvExpansion(public val environmentId: String, public val expanded: Boolean)

@Serializable
public data class Expansion(public val key: Key, public val expanded: Boolean)

@Serializable
public data class Limit(public val key: Key, public val limit: Int)

@Serializable
public data class Page(public val key: Key, public val page: UnifiedSessionGroupPage)

@Serializable
public sealed interface CatalogReadQuery {
    @Serializable
    @SerialName("view")
    public data class View(
        public val showArchived: Boolean,
        public val showScheduled: Boolean,
        public val focusKey: Key?,
        public val manualEnvironmentExpansion: List<EnvExpansion>,
        public val manualExpansion: List<Expansion>,
        public val pageLimits: List<Limit>,
    ) : CatalogReadQuery {
        public fun expandedLimits(groups: List<UnifiedSessionGroupSummary>): Map<Key, Int> =
            CatalogExpansion(groups, this).expandedLimits()
    }

    @Serializable
    @SerialName("groups_only")
    public data object GroupsOnly : CatalogReadQuery

    @Serializable
    @SerialName("group_page")
    public data class GroupPage(public val query: UnifiedSessionGroupQuery) : CatalogReadQuery

    public fun isValid(): Boolean = when (this) {
        GroupsOnly -> true
        is GroupPage -> Key(query.environmentId, query.cwd).isValid() && (query.limit ?: 0) >= 0
        is View -> (focusKey == null || focusKey.isValid()) &&
            manualEnvironmentExpansion.all { it.environmentId.isNotBlank() } &&
            manualExpansion.all { it.key.isValid() } && pageLimits.all { it.key.isValid() && it.limit >= 0 } &&
            manualEnvironmentExpansion.distinctBy { it.environmentId }.size == manualEnvironmentExpansion.size &&
            manualExpansion.distinctBy { it.key }.size == manualExpansion.size &&
            pageLimits.distinctBy { it.key }.size == pageLimits.size
    }
}

/**
 * Checks whether a session catalog group key has a non-blank environment ID and a non-empty cwd.
 * `null` and whitespace-only paths stay valid and distinct; this is looser than a submitted `AgentCwd`.
 */
@Suppress("NOTHING_TO_INLINE")
public inline fun Key.isValid(): Boolean = environmentId.isNotBlank() && cwd != ""

public const val DefaultCatalogPageLimit: Int = 5

/**
 * Orders group heads over their supplied partitions by newest non-null `latestUpdatedAt`
 * (groups without timestamps last), then ascending `environmentId`, then ascending exact `cwd`.
 */
public val sessionGroupOrder: Comparator<UnifiedSessionGroupSummary> =
    compareByDescending<UnifiedSessionGroupSummary> { group ->
        group.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
    }.thenBy { it.environmentId }.thenBy { it.cwd }

/** The same filtered order and manual overrides drive rendering and the server's batch selection. */
public class CatalogExpansion(groups: List<UnifiedSessionGroupSummary>, query: CatalogReadQuery.View) {
    public val visibleGroups: List<UnifiedSessionGroupSummary> = groups.mapNotNull { group ->
        val visible = group.visiblePartitions(query.showScheduled, query.showArchived)
        if (visible.isEmpty()) null else group.copy(partitions = visible)
    }.sortedWith(sessionGroupOrder)
    private val focus = query.focusKey
    private val environments = query.manualEnvironmentExpansion.associate { it.environmentId to it.expanded }
    private val directories = query.manualExpansion.associate { it.key to it.expanded }
    private val limits = query.pageLimits.associate { it.key to it.limit }
    private val defaultEnvironments = visibleGroups.asSequence().map { it.environmentId }.distinct().take(2).toSet()
    private val defaultDirectories = visibleGroups.take(2).map { Key(it.environmentId, it.cwd) }

    /**
     * @param focusKey Optional focus key matched against [environmentId]; defaults to `query.focusKey`
     * when omitted. An explicit `null` means no focus key is applied and never matches.
     */
    public fun isEnvironmentExpanded(environmentId: String, focusKey: Key? = focus): Boolean =
        environments[environmentId] ?: (focusKey?.environmentId == environmentId || environmentId in defaultEnvironments)

    /**
     * @param focusKey Optional focus key matched against [key]; defaults to `query.focusKey`
     * when omitted. An explicit `null` means no focus key is applied and never matches;
     * `Key(env, null)` remains a valid directory key.
     */
    public fun isDirectoryExpanded(key: Key, focusKey: Key? = focus): Boolean =
        directories[key] ?: (key == focusKey || key in defaultDirectories)

    public fun expandedLimits(): Map<Key, Int> = buildMap {
        for (group in visibleGroups) {
            val key = Key(group.environmentId, group.cwd)
            if (isEnvironmentExpanded(key.environmentId) && isDirectoryExpanded(key)) {
                put(key, limits[key] ?: DefaultCatalogPageLimit)
            }
        }
    }
}

@Serializable
public sealed interface CatalogReadResult {
    @Serializable
    @SerialName("view")
    public data class View(
        public val groups: List<UnifiedSessionGroupSummary>,
        public val pages: List<Page>,
    ) : CatalogReadResult

    @Serializable
    @SerialName("groups_only")
    public data class GroupsOnly(public val groups: List<UnifiedSessionGroupSummary>) : CatalogReadResult

    @Serializable
    @SerialName("group_page")
    public data class GroupPage(public val page: UnifiedSessionGroupPage) : CatalogReadResult
}

/**
 * In-memory equivalent of the batched catalog read. Entries are newest first, ties by descending ID.
 *
 * @throws IllegalArgumentException if the query is invalid, or if a [CatalogReadQuery.View] or
 * [CatalogReadQuery.GroupsOnly] projection encounters any entry with `cwd == null` (even when mixed
 * with valid entries or belonging to a hidden partition); no partial result is returned.
 */
public expect fun CatalogReadQuery.project(entries: List<UnifiedSessionEntry>): CatalogReadResult

@Serializable
public data class TabsQuery(public val agentIds: List<AgentId>) {
    public fun isValid(): Boolean = agentIds.size <= 32 && agentIds.toSet().size == agentIds.size
}

@Serializable
public data class TabsSnapshot(
    public val entries: List<TabLookup>,
    public val parents: List<TabLookup.Found> = emptyList(),
)

@Serializable
public sealed interface TabLookup {
    public val agentId: AgentId

    @Serializable
    @SerialName("found")
    public data class Found(
        override val agentId: AgentId,
        public val rootAgentId: AgentId,
        public val parentAgentId: AgentId?,
        public val name: String?,
        public val cwd: AgentCwd,
        public val lifecycle: SessionLifecycle?,
        public val state: AgentStateValue,
        public val hasPendingAsk: Boolean = false,
    ) : TabLookup {
        public val running: Boolean get() = state is AgentStateValue.Running
        public val hasError: Boolean get() = state.hasError
    }

    @Serializable
    @SerialName("not_found")
    public data class NotFound(override val agentId: AgentId) : TabLookup
}
