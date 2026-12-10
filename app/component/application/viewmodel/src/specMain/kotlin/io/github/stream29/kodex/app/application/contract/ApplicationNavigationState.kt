package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel

/** One locally owned tab. Each opening has its own handle, even when reopening the same ID. */
public sealed interface ApplicationTab {
    public class BuiltInAgent(public val tab: AgentTabViewModel) : ApplicationTab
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
        for (tab in tabs) {
            when (tab) {
                is ApplicationTab.BuiltInAgent ->
                    require(agents.add(tab.tab.agentId)) { "An Agent ID must not appear in more than one tab." }
            }
        }
    }

    public val selectedApplicationTab: ApplicationTab?
        get() = when (selection) {
            ApplicationTabSelection.NewSession -> null
            is ApplicationTabSelection.SelectedTab -> tabs[selection.index]
        }

    /** Agent handles in tab order. Selection indices always index [tabs], not this projection. */
    public val builtInTabs: List<AgentTabViewModel>
        get() = tabs.mapNotNull { (it as? ApplicationTab.BuiltInAgent)?.tab }

    /** The selected Agent handle; null on creation drafts. */
    public val selectedTab: AgentTabViewModel?
        get() = (selectedApplicationTab as? ApplicationTab.BuiltInAgent)?.tab

    /** Session management is available only on a root Agent's Session handle. */
    public val selectedSession: PersistedSessionViewModel?
        get() = selectedTab as? PersistedSessionViewModel

    /** Resolves a selected Agent's session through its direct parent chain. */
    public val selectedRootAgentId: AgentId?
        get() {
            var current = selectedTab?.agentId ?: return null
            val visited = mutableSetOf<AgentId>()
            while (visited.add(current)) {
                current = parentAgentIds[current] ?: return current
            }
            return null
        }
}
