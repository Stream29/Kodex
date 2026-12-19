package io.github.stream29.kodex.app.ui

import io.github.stream29.kodex.app.sessioncatalog.contract.Known
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import kotlin.test.*

class AgentSummarySnapshotBridgeTest {
    @Test fun deleteTracksOnlyRootAndRelatedOrUnresolvedOpenTabs() {
        val bridge = createAgentSummarySnapshotBridge()
        val root = AgentId(1)
        val child = AgentId(2)
        val other = AgentId(3)
        val reader = object : AgentSummaryReader by bridge {
            override val openTabs = listOf(root, child, other)
        }
        val session = AgentSummary(root, root, Known(null), running = false)
        val worker = AgentSummary(child, root, Known(root), running = false)
        fun publish(summary: AgentSummary) = bridge.publish(mapOf(
            root to session, child to summary, other to AgentSummary(other, other, Known(null), running = true),
        ))
        publish(worker)
        assertTrue(reader.canDelete(root))
        publish(worker.copy(running = true))
        assertFalse(reader.canDelete(root))
        assertEquals(false, reader.readSummary(root)?.running)
        publish(worker.copy(running = null))
        assertFalse(reader.canDelete(root))
        publish(AgentSummary(child))
        assertFalse(reader.canDelete(root))
        publish(worker)
        assertTrue(reader.canDelete(root))
    }

    @Test fun onlyLeavesReadingTheChangedEntityInvalidate() {
        val bridge = createAgentSummarySnapshotBridge()
        val ids = listOf(AgentId(1), AgentId(2))
        val rows = ids.associateWith { AgentSummary(it, running = false) }
        bridge.publish(rows)
        val changed = mutableSetOf<AgentId>()
        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            ids.forEach { id -> observer.observeReads(id, { changed += it }) { bridge.readSummary(id) } }
            bridge.publish(rows + (ids.first() to rows.getValue(ids.first()).copy(running = true)))
            Snapshot.sendApplyNotifications()
            assertEquals(setOf(ids.first()), changed)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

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
