package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef

/** One locally owned tab. Each opening has its own handle, even when reopening the same ID. */
public sealed interface ApplicationTab {
    public class BuiltInAgent(public val tab: AgentTabViewModel) : ApplicationTab
    public class AcpSession(public val tab: AcpSessionTabViewModel) : ApplicationTab
}

public sealed interface ApplicationTabSelection {
    public data object NewSession : ApplicationTabSelection
    public data class SelectedTab(public val index: Int) : ApplicationTabSelection
}

/**
 * Atomic persisted tab order and union selection; an empty registry is valid.
 *
 * The ordered handles and selection are published atomically. The only delegation
 * metadata retained here is the direct return links learned from creation rows,
 * including closed ancestors reachable from an open child.
 * Child mutable state stays in each tab's ViewModel.
 *
 * @throws IllegalArgumentException if a selected index is outside this snapshot,
 * or an ID appears more than once within its own tab kind.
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
        val acpSessions = mutableSetOf<AcpSessionId>()
        for (tab in tabs) {
            when (tab) {
                is ApplicationTab.BuiltInAgent ->
                    require(agents.add(tab.tab.agentId)) { "An Agent ID must not appear in more than one tab." }
                is ApplicationTab.AcpSession ->
                    require(acpSessions.add(tab.tab.sessionId)) { "An ACP session ID must not appear in more than one tab." }
            }
        }
    }

    public val selectedApplicationTab: ApplicationTab?
        get() = when (selection) {
            ApplicationTabSelection.NewSession -> null
            is ApplicationTabSelection.SelectedTab -> tabs[selection.index]
        }

    /** Built-in handles in tab order. Selection indices always index [tabs], not this projection. */
    public val builtInTabs: List<AgentTabViewModel>
        get() = tabs.mapNotNull { (it as? ApplicationTab.BuiltInAgent)?.tab }

    /** The selected built-in Agent handle; null on ACP pages and creation drafts. */
    public val selectedTab: AgentTabViewModel?
        get() = (selectedApplicationTab as? ApplicationTab.BuiltInAgent)?.tab

    /** Session management is available only on a root Agent's Session handle. */
    public val selectedSession: PersistedSessionViewModel?
        get() = selectedTab as? PersistedSessionViewModel

    public val selectedSessionRef: SessionRef?
        get() = when (val tab = selectedApplicationTab) {
            is ApplicationTab.AcpSession -> SessionRef.Acp(tab.tab.sessionId)
            is ApplicationTab.BuiltInAgent -> selectedRootAgentId?.let { SessionRef.BuiltIn(it) }
            null -> null
        }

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
