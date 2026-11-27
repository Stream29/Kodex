package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.Flow

/** Only catalog reads; no Agent runtime is acquired to populate the panel. */
public interface SessionGroupReads {
    public fun getSessionGroupsNonceFlow(): Flow<Long>
    public suspend fun listSessionGroups(): List<SessionGroupSummary>
    public fun getSessionGroupNonceFlow(cwd: String?): Flow<Long>
    public suspend fun listSessionsInGroup(cwd: String?, includeArchived: Boolean, limit: Int?): SessionGroupPage
}

/** Null focus (no Agent) is distinct from a focused Agent whose cwd is unset. */
public data class SessionGroupFocus(public val cwd: String?, public val agentId: AgentId)

/** Local choices and loaded snapshots survive panel unmount; subscriptions do not. */
public data class SessionGroupsState(
    public val groups: List<SessionGroupSummary>? = null,
    public val pages: Map<String?, SessionGroupPage> = emptyMap(),
    public val manualExpansion: Map<String?, Boolean> = emptyMap(),
    public val expandedLimitGroups: Set<String?> = emptySet(),
    public val showArchivedGroups: Set<String?> = emptySet(),
    public val showArchivedDirectories: Boolean = false,
) {
    public val visibleGroups: List<SessionGroupSummary>? =
        if (showArchivedDirectories) groups else groups?.filter { it.hasUnarchived }

    public fun includesArchived(group: SessionGroupSummary): Boolean =
        if (group.hasUnarchived) group.cwd in showArchivedGroups else showArchivedDirectories

    public fun isExpanded(cwd: String?, focus: SessionGroupFocus?): Boolean =
        manualExpansion[cwd]
            ?: ((focus != null && focus.cwd == cwd) || visibleGroups.orEmpty().take(2).any { it.cwd == cwd })

    public fun visibleEntries(cwd: String?): List<SessionCatalogEntry> {
        val group = visibleGroups?.firstOrNull { it.cwd == cwd } ?: return emptyList()
        val entries = pages[cwd]?.entries.orEmpty()
        val visible = if (includesArchived(group)) entries else entries.filterNot { it.archived }
        return if (cwd in expandedLimitGroups) visible else visible.take(5)
    }
}
