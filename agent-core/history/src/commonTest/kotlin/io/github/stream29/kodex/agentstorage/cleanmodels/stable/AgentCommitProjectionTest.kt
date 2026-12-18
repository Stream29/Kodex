package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val agentCommitProjectionTest by testSuite {
    test("stop visibility controls replay and cursor invalidation independently of cancellation and deduplication") {
        val failure = StableError("lost connection", stopCommandId = "failed-command")
        val cancelled = failure.copy(abortReason = TurnAbortReason.Cancelled)
        assertFalse(failure.wasCancelled)
        assertTrue(cancelled.wasCancelled)
        for (hidden in listOf(failure, cancelled)) {
            assertFalse(hidden.invalidatesContinuation)
            assertEquals(emptyList(), hidden.toResponseHistoryItems())
        }
        val visible = failure.copy(abortReason = TurnAbortReason.Interrupted, modelVisible = true)
        assertFalse(visible.wasCancelled)
        assertTrue(visible.invalidatesContinuation)
        assertEquals(
            listOf(ResponseItem.Message(
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("[Turn ended: interrupted] lost connection")),
            )),
            visible.toResponseHistoryItems(),
        )
        assertFailsWith<IllegalArgumentException> { failure.copy(modelVisible = true) }
    }

    test("root projection rejects metadata and runtime snapshots") {
        val records: List<AgentCommit> = listOf(
            KodexAgentSettings(
                cwd = AgentCwd("env-1", "."),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture"))),
            ),
            LlmRequestMeta.Response(totalTokens = 5L, elapsedNanoseconds = 1_000_000L, outputTokens = 0),
            UnstableSnapshot(emptyList()),
            AskUserSnapshot(emptyList()),
        )
        for (record in records) {
            val failure = assertFailsWith<IllegalArgumentException> { record.toResponseHistoryItems() }
            assertTrue(failure.message.orEmpty().contains(record.commitType.wireName))
        }
    }

    test("root projection keeps a checkpoint's ordered retained prefix") {
        val first = ContentItem.InputText("one")
        val second = ContentItem.InputText("two")
        val commit: AgentCommit = StableContextCompaction(
            encryptedContent = "fixture",
            retainedItems = listOf(StableUserMessage(listOf(first)), StableUserMessage(listOf(second))),
        )
        assertEquals(
            listOf(
                ResponseItem.Message(role = MessageRole.User, content = listOf(first)),
                ResponseItem.Message(role = MessageRole.User, content = listOf(second)),
                ResponseItem.Compaction(encryptedContent = "fixture"),
            ),
            commit.toResponseHistoryItems(),
        )
    }
}
