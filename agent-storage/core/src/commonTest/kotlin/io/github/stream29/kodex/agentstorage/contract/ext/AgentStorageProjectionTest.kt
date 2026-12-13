package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

val agentStorageProjectionTest by testSuite {
    test("the active window excludes non-conversation commits sharing dialogue indexes") {
        val storage = InMemoryKodexAgentStorage.empty()
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val prior = StableUserMessage(listOf(ContentItem.InputText("before checkpoint")))
        val after = StableUserMessage(listOf(ContentItem.InputText("after checkpoint")))
        val point = StableContextCompaction(encryptedContent = "fixture", retainedItems = listOf(prior))
        val settings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture"))),
        )
        storage.appendFixture(listOf(prior, settings), stamp)
        storage.appendFixture(listOf(point, settings, LlmRequestMeta.Response(totalTokens = 5L, elapsedNanoseconds = 1_000_000L, outputTokens = 0)), stamp)
        val end = storage.appendFixture(
            listOf(after, UnstableSnapshot(emptyList()), AskUserSnapshot(emptyList())),
            stamp,
        )
        assertEquals(listOf<AgentCommit>(point, after), storage.activeMessageWindowAt(end))
    }

    test("latestActiveContinuation enforces compaction window, invalid sentinel, revertClock, and tail model output") {
        val storage = InMemoryKodexAgentStorage.empty()
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val settings = KodexAgentSettings(
            cwd = AgentCwd("env-1", "/repo"),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        val clock1 = storage.cacheNonce()
        val cont1 = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", AgentCwd("env-1", "/repo"), "ext-1"),
            revertClock = clock1,
        )
        val idx0 = storage.appendFixture(listOf(settings, cont1), stamp)
        assertEquals(cont1, storage.latestActiveContinuation(clock1, idx0))

        // Non-model commits and user input do not invalidate the continuation.
        val idx1 = storage.appendFixture(
            listOf(
                StableUserMessage(listOf(ContentItem.InputText("next"))),
                UnstableSnapshot(emptyList()),
                AskUserSnapshot(emptyList()),
                LlmRequestMeta.Usage(10L),
            ),
            stamp,
        )
        assertEquals(cont1, storage.latestActiveContinuation(clock1, idx1))

        // RevertClock mismatch invalidates the continuation.
        assertNull(storage.latestActiveContinuation(clock1 + 1L, idx1))

        // Subsequent model output invalidates the continuation.
        val idx2 = storage.appendFixture(
            listOf(StableAssistantMessage(listOf(ContentItem.OutputText("reply")), phase = MessagePhase.FinalAnswer)),
            stamp,
        )
        assertNull(storage.latestActiveContinuation(clock1, idx2))

        // New continuation at tail restores validity; ContinuationInvalid supersedes it.
        val cont2 = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", AgentCwd("env-1", "/repo"), "ext-2"),
            revertClock = clock1,
        )
        val idx3 = storage.appendFixture(listOf(cont2), stamp)
        assertEquals(cont2, storage.latestActiveContinuation(clock1, idx3))

        val idx4 = storage.appendFixture(listOf(settings, StableContinuationInvalid("switch_llm")), stamp)
        assertNull(storage.latestActiveContinuation(clock1, idx4))

        // Compaction checkpoint with same-index continuation preserves it; without continuation clears it.
        val idx5 = storage.appendCompaction(
            expected = storage.beginTurn().second,
            output = StableSummaryCompaction("compact"),
            timestamp = stamp,
            nextWindowId = "w2",
            previousSettings = settings,
            continuation = cont2,
        )
        assertEquals(cont2, storage.latestActiveContinuation(clock1, idx5))

        val idx6 = storage.appendCompaction(
            expected = storage.beginTurn().second,
            output = StableSummaryCompaction("compact2"),
            timestamp = stamp,
            nextWindowId = "w3",
            previousSettings = settings,
        )
        assertNull(storage.latestActiveContinuation(clock1, idx6))
    }

    test("activeAcpContinuationWithIndex returns index and watermark and enforces ACP runner binding") {
        val storage = InMemoryKodexAgentStorage.empty()
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val cwd = AgentCwd("env-1", "/repo")
        val acpSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        val responsesSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses("p-1", OpenAiModelId("fixture"))),
        )
        val otherClientSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-2")),
        )
        val otherCwdSettings = KodexAgentSettings(
            cwd = AgentCwd("env-1", "/other"),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        val clock = storage.cacheNonce()
        val cursor = ContinuationCursor.Acp("acp-1", cwd, "ext-1", lastDispatchedCommitIndex = 1)
        val cont = StableContinuation(cursor = cursor, revertClock = clock)
        val idx0 = storage.appendFixture(listOf(acpSettings), stamp)
        val idx1 = storage.appendFixture(listOf(StableUserMessage(listOf(ContentItem.InputText("hi"))), cont), stamp)
        val frontier = storage.currentMainTrackFrontier()

        assertEquals(0, idx0)
        assertEquals(IndexedContinuation(idx1, cursor, clock), storage.latestActiveContinuationWithIndex(clock, idx1))
        assertEquals(IndexedContinuation(idx1, cursor, clock), storage.activeAcpContinuationWithIndex(acpSettings, frontier))
        assertNull(storage.activeAcpContinuationWithIndex(responsesSettings, frontier))
        assertNull(storage.activeAcpContinuationWithIndex(otherClientSettings, frontier))
        assertNull(storage.activeAcpContinuationWithIndex(otherCwdSettings, frontier))
    }
}
