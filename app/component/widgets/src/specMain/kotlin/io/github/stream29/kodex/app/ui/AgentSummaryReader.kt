package io.github.stream29.kodex.app.ui

import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.app.session.contract.AgentTabRole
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

public fun AgentSummaryReader.canDelete(root: AgentId): Boolean {
    val target = readSummary(root) ?: return false
    if (target.role != AgentTabRole.Root || target.displayRunning != false) return false
    return openTabs.none { id ->
        val tab = readSummary(id)
        tab == null || tab.role == AgentTabRole.Resolving || tab.rootAgentId == root && tab.displayRunning != false
    }
}
