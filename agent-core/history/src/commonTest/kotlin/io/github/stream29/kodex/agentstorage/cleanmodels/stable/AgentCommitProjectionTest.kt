package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItem
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

val agentCommitProjectionTest by testSuite {
    test("stop visibility controls replay and cursor invalidation independently of cancellation and deduplication") {
        val failure = Completed.Failure("lost connection")
        val cancelled = failure.copy(abortReason = TurnAbortReason.Cancelled)
        assertFalse(failure.wasCancelled)
        assertTrue(cancelled.wasCancelled)
        for (hidden in listOf(failure, cancelled, Completed.Success, Resume(), IndexEvent.NoSteer.FailureNotice("failed"))) {
            assertEquals(emptyList(), hidden.toResponseHistoryItems())
        }
        val visible = IndexEvent.Steer.TurnAborted(TurnAbortReason.Interrupted, "lost connection")
        val message = assertIs<ResponseItem.Message>(visible.toResponseHistoryItems().single())
        assertEquals(MessageRole.Assistant, message.role)
        assertIs<ContentItem.OutputText>(message.content.single())
    }

    test("root projection rejects metadata and runtime snapshots") {
        val records: List<AgentCommit> = listOf(
            KodexAgentSettings(
                cwd = AgentCwd("env-1", "."),
                runner = AgentRunnerSettings.fresh(LlmConfig.Codex("test-provider", OpenAiModelId("fixture"), ReasoningEffort.Medium)),
            ),
            LlmRequestMeta.Response(totalTokens = 5L, elapsedNanoseconds = 1_000_000L, outputTokens = 0),
            Snapshot.PendingTools(emptyList()),
            AskUserSnapshot(emptyList()),
        )
        for (record in records) {
            assertFailsWith<IllegalArgumentException> { record.toResponseHistoryItems() }
        }
    }

    test("root projection keeps a checkpoint's ordered retained prefix, artifact, and active tail") {
        val first = ContentItem.InputText("one")
        val second = ContentItem.InputText("two")
        val tail = ContentItem.InputText("tail")
        val commit: AgentCommit = CompactionPoint(
            retainedItems = listOf(StableUserMessage(listOf(first)), StableUserMessage(listOf(second))),
            artifact = CompactionPoint.Native(encryptedContent = "fixture"),
            active = listOf(StableUserMessage(listOf(tail))),
            windowState = CompactionWindowState(v = 1, anchor = 0),
        )
        assertEquals(
            listOf(
                ResponseItem.Message(role = MessageRole.User, content = listOf(first)),
                ResponseItem.Message(role = MessageRole.User, content = listOf(second)),
                ResponseItem.Compaction(encryptedContent = "fixture"),
                ResponseItem.Message(role = MessageRole.User, content = listOf(tail)),
            ),
            commit.toResponseHistoryItems(),
        )

        val handoff: AgentCommit = CompactionPoint(
            retainedItems = listOf(StableUserMessage(listOf(first))),
            artifact = CompactionPoint.Handoff(throughCommitIndex = 4L, throughPartIndex = 2),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        assertFailsWith<IllegalArgumentException> { handoff.toResponseHistoryItems() }
        val handoffItems = handoff.toResponseHistoryItems(AgentId(7), revertClock = 3L)
        assertEquals(2, handoffItems.size)
        assertEquals(ResponseItem.Message(role = MessageRole.User, content = listOf(first)), handoffItems[0])
        val notice = assertIs<ResponseItem.Message>(handoffItems[1])
        assertEquals(MessageRole.Developer, notice.role)
        val noticeText = assertIs<ContentItem.InputText>(notice.content.single()).text
        assertTrue("agent 7" in noticeText)
        assertTrue("commit 4, part 2" in noticeText)
        assertTrue("revert clock 3" in noticeText)

        val windowOnly: AgentCommit = CompactionPoint(
            retainedItems = emptyList(),
            artifact = null,
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        assertEquals(emptyList(), windowOnly.toResponseHistoryItems())
    }
}
