package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary

public fun interface AgentSummaryReader {
    public fun readSummary(id: AgentId): AgentSummary?
}

public val LocalAgentSummaryReader: androidx.compose.runtime.ProvidableCompositionLocal<AgentSummaryReader> = staticCompositionLocalOf<AgentSummaryReader> { error("Missing summary reader") }

@Composable
public fun readSummary(id: AgentId): AgentSummary? = LocalAgentSummaryReader.current.readSummary(id)

public interface AgentSummarySnapshotBridge : AgentSummaryReader {
    public fun publish(summaries: Map<AgentId, AgentSummary>): Unit
}

public expect fun createAgentSummarySnapshotBridge(): AgentSummarySnapshotBridge
