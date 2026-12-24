package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import kotlin.test.assertEquals

val scheduleCompactionRetentionTest by testSuite {
    test("compaction retains progress but not administrative notices") {
        val db = InMemoryKodexAgentStorage.empty()
        val owner = TestTurnOwner(db)
        val progress = IndexEvent.NoSteer.ProgressNote("written")
        owner.commit(owner.acquire(), listOf(progress))
        val notice = IndexEvent.NoSteer.ProgressNote("reverted", systemNotice = true)
        val index = owner.commit(owner.acquire(), listOf(notice))
        val retained = db.buildCompactionRetainedItems(index)
        assertEquals(listOf(progress), retained.filterIsInstance<IndexEvent.NoSteer.ProgressNote>())
    }
}
