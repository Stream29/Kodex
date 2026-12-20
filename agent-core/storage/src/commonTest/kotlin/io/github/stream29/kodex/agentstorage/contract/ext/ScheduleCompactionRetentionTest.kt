package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val scheduleCompactionRetentionTest by testSuite {
    test("compaction retains progress but not administrative notices") {
        val db = InMemoryKodexAgentStorage.empty()
        val progress = IndexEvent.NoSteer.ProgressNote("written")
        db.appendFixture(progress)
        val index = db.appendFixture(IndexEvent.NoSteer.ProgressNote("reverted", systemNotice = true))
        val retained = db.buildCompactionRetainedItems(index)
        assertEquals(listOf(progress), retained.filterIsInstance<IndexEvent.NoSteer.ProgressNote>())
    }
}
