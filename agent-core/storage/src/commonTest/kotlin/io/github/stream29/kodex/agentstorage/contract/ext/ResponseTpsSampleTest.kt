package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val responseTpsSampleTest by testSuite {
    test("latest provider sample is bounded by the latest compaction point") {
        val db = InMemoryKodexAgentStorage.empty()
        assertNull(db.getLlmRequestMetaAtOrNull(0))
        val sample = LlmRequestMeta.Response(totalTokens = 200, elapsedNanoseconds = 5, outputTokens = 17)
        assertEquals(sample, db.getLlmRequestMetaAtOrNull(db.appendFixture(sample)))
        assertNull(db.getLlmRequestMetaAtOrNull(db.appendFixture(CompactionPoint.Summary("new window"))))
        val usage = LlmRequestMeta.Usage(totalTokens = 101)
        assertEquals(usage, db.getLlmRequestMetaAtOrNull(db.appendFixture(usage)))
    }
}
