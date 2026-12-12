package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel

/** One locally owned tab. Each opening has its own handle, even when reopening the same ID. */
public sealed interface ApplicationTab {
    public class BuiltInAgent(public val tab: AgentTabViewModel) : ApplicationTab
}

/** Immutable ancestry supplied by the tab registry for directly opened subagents. */
public interface SubagentTabAncestry {
    public val parentAgentId: AgentId?
    public val rootAgentId: AgentId?
    public val parentName: String?
}

public sealed interface ApplicationTabSelection {
    public data object NewSession : ApplicationTabSelection
    public data class SelectedTab(public val index: Int) : ApplicationTabSelection
}

/**
 * Atomic persisted tab order and union selection; an empty registry is valid.
 *
 * The ordered handles and selection are published atomically. The only delegation
 * metadata retained here is the direct return links learned from creation rows or the Subagents sidebar,
 * including closed ancestors reachable from an open child.
 * Child mutable state stays in each tab's ViewModel.
 *
 * @throws IllegalArgumentException if a selected index is outside this snapshot,
 * or an Agent ID appears more than once.
 */
public data class ApplicationNavigationState(
    public val tabs: List<ApplicationTab>,
    public val selection: ApplicationTabSelection,
    public val parentAgentIds: Map<AgentId, AgentId> = emptyMap(),
) {
    init {
        require(selection !is ApplicationTabSelection.SelectedTab || selection.index in tabs.indices) {
            "The selected tab index must address the same navigation snapshot."
        }
        val agents = mutableSetOf<AgentId>()
        require(tabs.all { agents.add((it as ApplicationTab.BuiltInAgent).tab.agentId) }) {
            "An Agent ID must not appear in more than one tab."
        }
    }

    public val selectedApplicationTab: ApplicationTab?
        get() = when (selection) {
            ApplicationTabSelection.NewSession -> null
            is ApplicationTabSelection.SelectedTab -> tabs[selection.index]
        }

    public val builtInTabs: List<AgentTabViewModel>
        get() = tabs.map { (it as ApplicationTab.BuiltInAgent).tab }

    public val selectedTab: AgentTabViewModel?
        get() = (selectedApplicationTab as? ApplicationTab.BuiltInAgent)?.tab

    /** Session management is available only on a root Agent's Session handle. */
    public val selectedSession: PersistedSessionViewModel?
        get() = selectedTab as? PersistedSessionViewModel

    /** Resolves a selected Agent's session through its direct parent chain. */
    public val selectedRootAgentId: AgentId?
        get() = selectedTab?.let(::rootAgentIdOf)

    public fun rootAgentIdOf(tab: AgentTabViewModel): AgentId? {
        var current = tab.agentId
        val visited = mutableSetOf<AgentId>()
        while (visited.add(current)) {
            val handle = if (current == tab.agentId) tab else builtInTabs.firstOrNull { it.agentId == current }
            if (handle is SubagentTabAncestry) handle.rootAgentId?.let { return it }
            if (handle is PersistedSessionViewModel) return handle.rootAgentId
            current = parentAgentIds[current] ?: return current
        }
        return null
    }
}
