package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.snapshots.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import kotlin.test.*

class AgentSummarySnapshotBridgeTest {
    @Test fun oneSnapshotSeesOneGenerationAndReleasedIdsDisappear() {
        val bridge = createAgentSummarySnapshotBridge()
        val reader: AgentSummaryReader = bridge
        val ids = listOf(AgentId(1), AgentId(2))
        bridge.publish(ids.associateWith { AgentSummary(it, running = false) })
        val before = Snapshot.takeSnapshot()
        try {
            bridge.publish(ids.associateWith { AgentSummary(it, running = true) })
            before.enter { assertTrue(ids.all { reader.readSummary(it)?.running == false }) }
            assertTrue(ids.all { reader.readSummary(it)?.running == true })
            bridge.publish(emptyMap())
            before.enter { assertTrue(ids.all { reader.readSummary(it)?.running == false }) }
        } finally { before.dispose() }
        bridge.publish(emptyMap())
        assertTrue(ids.all { reader.readSummary(it) == null })
    }
}
