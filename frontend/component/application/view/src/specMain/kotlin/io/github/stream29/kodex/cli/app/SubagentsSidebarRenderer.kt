package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentRow
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState

/** Capture once at the anchor. Never retarget an open menu to a replacement page. */
public data class SubagentMenuTarget(
    public val source: SubagentsSidebarState.Ready,
    public val agentId: AgentId,
)

/** Re-read via [SubagentsSidebarRenderer.Sidebar]'s menu callback while the popup is open. */
public data class SubagentMenu(
    public val row: SubagentRow,
    public val fullTitle: String,
    public val agentLabel: String,
    public val details: List<String>,
    public val copy: SubagentSidebarAction?,
    public val resume: SubagentSidebarAction?,
)

public class SubagentSidebarAction(
    public val label: String,
    public val onClick: () -> Unit,
)

public interface SubagentsSidebarRenderer {
    /**
     * Key rows by agent ID. [notice] is a loading, draft or confirmed empty message.
     * [failure] and [retry] can appear above retained rows. Absent actions are hidden.
     * Capture [source] and ID on a menu gesture instead of calling [onOpen].
     * Resolve the target through [menu] on each composition; dismiss on null or anchor loss.
     */
    @Composable
    public fun Sidebar(
        title: String,
        filterLabel: String,
        includeCompleted: Boolean,
        onIncludeCompleted: (Boolean) -> Unit,
        onCollapse: (() -> Unit)?,
        notice: String?,
        failure: String?,
        retry: SubagentSidebarAction?,
        source: SubagentsSidebarState.Ready?,
        rows: List<SubagentRow>,
        onOpen: (AgentId) -> Unit,
        menu: (SubagentMenuTarget) -> SubagentMenu?,
        showMore: SubagentSidebarAction?,
        showLess: SubagentSidebarAction?,
    )
}
