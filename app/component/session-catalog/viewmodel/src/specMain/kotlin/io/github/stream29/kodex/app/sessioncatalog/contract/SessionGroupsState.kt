package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Composite session-group identifier combining the bound [environmentId] and working directory [cwd].
 *
 * Ensures identical directory paths on different execution environments never collide in UI state.
 */
public data class SessionGroupKey(
    public val environmentId: String = "",
    public val cwd: String?,
)

public inline val SessionGroupSummary.key: SessionGroupKey
    get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)

public inline val SessionGroupPage.key: SessionGroupKey
    get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)

/** Shared constant fallback state flow for non-RPC catalog readers. */
public expect fun defaultSessionCatalogEnvironmentsState(): StateFlow<List<EnvironmentDescriptor>>

/** Only catalog reads; no Agent runtime is acquired to populate the panel. */
public interface SessionGroupReads {
    public val environments: StateFlow<List<EnvironmentDescriptor>>
        get() = defaultSessionCatalogEnvironmentsState()
    public fun getSessionGroupsNonceFlow(): Flow<Long>
    public suspend fun listSessionGroups(): List<SessionGroupSummary>
    public fun getSessionGroupNonceFlow(
        cwd: String?,
        environmentId: String = "",
    ): Flow<Long>
    public suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String = "",
    ): SessionGroupPage
}

/** Null focus (no Agent) is distinct from a focused Agent whose cwd is unset. */
public data class SessionGroupFocus(
    public val cwd: String?,
    public val agentId: AgentId,
    public val environmentId: String = "",
) {
    public val key: SessionGroupKey
        get() = SessionGroupKey(environmentId = environmentId, cwd = cwd)
}

/** Local choices and loaded snapshots survive panel unmount; subscriptions do not. */
public data class SessionGroupsState(
    public val groups: List<SessionGroupSummary>? = null,
    public val pages: Map<SessionGroupKey, SessionGroupPage> = emptyMap(),
    public val manualExpansion: Map<SessionGroupKey, Boolean> = emptyMap(),
    public val expandedLimitGroups: Set<SessionGroupKey> = emptySet(),
    public val directoryArchiveVisibility: Map<SessionGroupKey, Boolean> = emptyMap(),
    public val showArchivedDirectories: Boolean = false,
    public val manualEnvironmentExpansion: Map<String, Boolean> = emptyMap(),
    public val environmentArchiveVisibility: Map<String, Boolean> = emptyMap(),
) {
    public fun showsArchivedInEnvironment(environmentId: String): Boolean =
        environmentArchiveVisibility[environmentId] == true

    public val visibleGroups: List<SessionGroupSummary>? =
        groups?.filter {
            it.hasUnarchived || (environmentArchiveVisibility[it.environmentId] ?: showArchivedDirectories)
        }

    public val sessionEnvironmentIds: List<String> =
        groups.orEmpty().map { it.environmentId }.distinct()

    public fun includesArchived(group: SessionGroupSummary): Boolean =
        if (group.hasUnarchived) {
            directoryArchiveVisibility[group.key] ?: showsArchivedInEnvironment(group.environmentId)
        } else {
            environmentArchiveVisibility[group.environmentId] ?: showArchivedDirectories
        }

    public fun isEnvironmentExpanded(environmentId: String, focus: SessionGroupFocus?): Boolean =
        manualEnvironmentExpansion[environmentId]
            ?: ((focus != null && focus.environmentId == environmentId) ||
                sessionEnvironmentIds.take(2).any { it == environmentId })

    public fun isDirectoryExpanded(key: SessionGroupKey, focus: SessionGroupFocus?): Boolean =
        manualExpansion[key]
            ?: ((focus != null && focus.key == key) || visibleGroups.orEmpty().take(2).any { it.key == key })

    public fun isExpanded(key: SessionGroupKey, focus: SessionGroupFocus?): Boolean =
        isEnvironmentExpanded(key.environmentId, focus) && isDirectoryExpanded(key, focus)

    public fun isExpanded(cwd: String?, focus: SessionGroupFocus?): Boolean =
        isExpanded(SessionGroupKey(cwd = cwd), focus)

    public fun visibleEntries(key: SessionGroupKey): List<SessionCatalogEntry> {
        val group = visibleGroups?.firstOrNull { it.key == key } ?: return emptyList()
        val entries = pages[key]?.entries.orEmpty()
        val visible = if (includesArchived(group)) entries else entries.filterNot { it.archived }
        return if (key in expandedLimitGroups) visible else visible.take(5)
    }

    public fun visibleEntries(cwd: String?): List<SessionCatalogEntry> =
        visibleEntries(SessionGroupKey(cwd = cwd))
}
