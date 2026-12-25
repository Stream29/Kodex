package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel

public sealed interface ApplicationTabSelection {
    public data object NewSession : ApplicationTabSelection
    public data class SelectedTab(public val index: Int) : ApplicationTabSelection
}

/** Identifies the publisher of the tab order or selection, not a storage receipt or a command to replay. */
public sealed interface ApplicationNavigationOrigin {
    /** Initial navigation or an ordinary command that changed membership or selection. */
    public data object Command : ApplicationNavigationOrigin

    /** The application published a restored set of tabs and its selection. */
    public data object Restore : ApplicationNavigationOrigin

    /**
     * One uninterrupted run of removals after initial lookups reported missing tabs.
     * Consecutive removals share this instance by identity so a conflating observer can recover
     * the starting projection once, without retaining closed handles or earlier snapshots.
     *
     * @property agentIds Ordered IDs immediately before the first removal.
     * @property selected Selected ID before that removal, or null for New Session.
     * @property fromRestore Whether [Restore] published that starting navigation.
     */
    public class InitialNotFound(
        public val agentIds: List<AgentId>,
        public val selected: AgentId?,
        public val fromRestore: Boolean,
    ) : ApplicationNavigationOrigin
}

/**
 * Atomic persisted tab order and union selection; an empty registry is valid.
 *
 * The ordered handles and selection are published atomically. The only delegation
 * metadata retained here is the direct return links learned from roles, creation rows or the Subagents sidebar,
 * including closed ancestors reachable from an open child.
 * Child mutable state stays in each tab's ViewModel.
 *
 * @property origin Identifies only the source of the latest membership or selection change.
 * A repeated selection or a return-link-only update preserves it.
 * @throws IllegalArgumentException if a selected index is outside this snapshot,
 * or an Agent ID appears more than once.
 */
public data class ApplicationNavigationState(
    public val tabs: List<AgentTabViewModel>,
    public val selection: ApplicationTabSelection,
    public val returnLinks: Map<AgentId, AgentId> = emptyMap(),
    public val origin: ApplicationNavigationOrigin = ApplicationNavigationOrigin.Command,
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
