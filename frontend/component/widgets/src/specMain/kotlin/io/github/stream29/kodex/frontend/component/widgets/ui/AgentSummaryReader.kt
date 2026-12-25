package io.github.stream29.kodex.frontend.component.widgets.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary

public fun interface AgentSummaryReader {
    public val openTabs: List<AgentId> get() = emptyList()
    public fun readSummary(id: AgentId): AgentSummary?
}

public val LocalAgentSummaryReader: androidx.compose.runtime.ProvidableCompositionLocal<AgentSummaryReader> = staticCompositionLocalOf<AgentSummaryReader> { error("Missing summary reader") }

@Composable
public fun readSummary(id: AgentId): AgentSummary? = LocalAgentSummaryReader.current.readSummary(id)

public interface AgentSummarySnapshotBridge : AgentSummaryReader {
    public fun publish(summaries: Map<AgentId, AgentSummary>): Unit
}

public expect fun createAgentSummarySnapshotBridge(): AgentSummarySnapshotBridge

/**
 * Enables deletion in the menu only for a known idle root with all open tabs
 * resolved and all same-root tabs explicitly idle. Submission rechecks live state.
 */
public expect fun AgentSummaryReader.canDelete(root: AgentId): Boolean
