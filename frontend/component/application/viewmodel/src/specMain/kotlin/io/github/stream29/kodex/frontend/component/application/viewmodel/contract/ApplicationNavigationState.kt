package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel

public sealed interface ApplicationTabSelection {
    public data object NewSession : ApplicationTabSelection
    public data class SelectedTab(public val index: Int) : ApplicationTabSelection
}

/**
 * Atomic persisted tab order and union selection; an empty registry is valid.
 *
 * The ordered handles and selection are published atomically. The only delegation
 * metadata retained here is the direct return links learned from roles, creation rows or the Subagents sidebar,
 * including closed ancestors reachable from an open child.
 * Child mutable state stays in each tab's ViewModel.
 *
 * @throws IllegalArgumentException if a selected index is outside this snapshot,
 * or an Agent ID appears more than once.
 */
public data class ApplicationNavigationState(
    public val tabs: List<AgentTabViewModel>,
    public val selection: ApplicationTabSelection,
    public val returnLinks: Map<AgentId, AgentId> = emptyMap(),
) {
    init {
        require(selection !is ApplicationTabSelection.SelectedTab || selection.index in tabs.indices) {
            "The selected tab index must address the same navigation snapshot."
        }
        val agents = mutableSetOf<AgentId>()
        require(tabs.all { agents.add(it.agentId) }) {
            "An Agent ID must not appear in more than one tab."
        }
    }

    public val selectedTab: AgentTabViewModel?
        get() = when (selection) {
            ApplicationTabSelection.NewSession -> null
            is ApplicationTabSelection.SelectedTab -> tabs[selection.index]
        }
}
