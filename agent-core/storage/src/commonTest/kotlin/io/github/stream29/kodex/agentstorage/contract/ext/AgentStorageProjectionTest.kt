package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val agentStorageProjectionTest by testSuite {
    test("continuation is explicit and ordered against checkpoints by part") {
        val db = InMemoryKodexAgentStorage(
            KodexAgentSettings(
                cwd = AgentCwd("env", "/repo"),
                runner = AgentRunnerSettings.fresh(
                    AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-5")),
                ),
            ),
        )
        val cursor = Continuation.Acp("client", AgentCwd("env", "/repo"), "session", 1)
        val cp = CompactionPoint.Summary("checkpoint")
        val first = db.appendFixture(listOf(cursor, cp))
        assertNull(db.latestActiveContinuationWithIndex(0, first))
        val second = db.appendFixture(listOf(cp, cursor))
        val last = db.appendFixture(AssistantMessage.Final(listOf(ContentItem.OutputText("after"))))
        val selected = assertNotNull(db.latestActiveContinuationWithIndex(0, last))
        assertEquals(second, selected.commitIndex)
        assertEquals(1, selected.partIndex)
        assertEquals(cursor, selected.cursor)
        assertEquals(last, db.modelWindowAt(last, RevertClock(0), selected).single().commitIndex)
        val invalid = db.appendFixture(Continuation.Invalid("switch_llm", 1))
        assertNull(db.latestActiveContinuationWithIndex(0, invalid))
        val acpAfterInvalid = db.appendFixture(cursor)
        assertEquals(cursor, assertNotNull(db.latestActiveContinuationWithIndex(0, acpAfterInvalid)).cursor)
        val legacyResponses = db.appendFixture(
            Continuation.Responses("provider", OpenAiModelId("gpt-5"), AgentCwd("env", "/repo"), previousResponseId = "resp_old"),
        )
        assertNull(db.latestActiveContinuationWithIndex(0, legacyResponses))
        val head = db.revertTo(RevertClock(0), db.currentMainTrackFrontier().turnClock, last, resume = false)
        assertNull(db.latestActiveContinuationWithIndex(head.revertClock.value, head.headIndex))
    }
}
