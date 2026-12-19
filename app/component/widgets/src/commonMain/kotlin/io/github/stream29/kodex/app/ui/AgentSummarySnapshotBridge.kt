package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary

private class AgentSummarySnapshotBridgeImpl : AgentSummarySnapshotBridge {
    private val cells = mutableStateMapOf<AgentId, MutableState<AgentSummary>>()
    override fun readSummary(id: AgentId): AgentSummary? = cells[id]?.value

    override fun publish(summaries: Map<AgentId, AgentSummary>) {
        Snapshot.withoutReadObservation {
            Snapshot.withMutableSnapshot {
                for (id in cells.keys - summaries.keys) {
                    cells.remove(id)
                }
                summaries.forEach { (id, summary) ->
                    cells.getOrPut(id) { mutableStateOf(summary) }.value = summary
                }
            }
        }
    }
}

public actual fun createAgentSummarySnapshotBridge(): AgentSummarySnapshotBridge = AgentSummarySnapshotBridgeImpl()
