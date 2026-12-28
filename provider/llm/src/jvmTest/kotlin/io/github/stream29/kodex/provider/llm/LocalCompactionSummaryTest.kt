package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.responses.ModelHistoryProjection
import io.github.stream29.kodex.provider.llm.deepseek.projectDeepSeekHistory
import io.github.stream29.kodex.provider.llm.responses.estimateResponsesSuffixTokens

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun List<ResponseItem>.wirePayload() = joinToString("\n") {
    OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), it)
}

val localCompactionSummaryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("closed remote input strips progress without applying stale slot numbers to its projection") {
        val user = testUserMessage("same")
        val progress = IndexEvent.NoSteer.ProgressNote("p")
        val retained = listOf(progress, user, user)
        val state = CompactionWindowState(v = 1, anchor = 2)
        val point = CompactionPoint.Native(encryptedContent = "opaque", retainedItems = retained, windowState = state)
        val projected = listOf(point, progress, user).withoutStructuredProgress()
        assertEquals(listOf(CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(user, user)), user), projected)
        assertEquals(state, point.windowState)
        assertEquals(retained, point.retainedItems)
    }

    test("active message window starts at the latest checkpoint and requires the captured generation") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(101))
        val host = TestTurnOwner(storage).also { it.acquire() }
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = CompactionPoint.Summary("existing summary")
        val native = CompactionPoint.Native(encryptedContent = "discard")
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary, Resume()))
        host.commit(host.currentFrontier(), listOf(native, Resume()))
        val atIndex = host.commit(host.currentFrontier(), listOf(Continuation.Invalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(native, after), storage.activeMessageWindowAt(atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex, resume = false)
        assertFailsWith<RevertClockMismatchException> { storage.activeMessageWindowAt(atIndex, frontier.revertClock) }
    }

    test("active window starting with Handoff does not backtrack into older Pruned checkpoints") {
        val agentId = AgentId(3744)
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = agentId)
        val host = TestTurnOwner(storage).also { it.acquire() }
        val oldUser = StableUserMessage(listOf(ContentItem.InputText("old pre-handoff message")))
        val oldProgress = IndexEvent.NoSteer.ProgressNote("old nested progress")
        val earlierPruned = CompactionPoint.Pruned(
            listOf(oldUser, oldProgress, CompactionPoint.Handoff(883L, 1)),
        )
        host.commit(host.currentFrontier(), listOf(earlierPruned, Resume()))

        val retainedProgress = IndexEvent.NoSteer.ProgressNote("handoff retained progress")
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained handoff user context")))
        val currentHandoff = CompactionPoint.Handoff(
            throughCommitIndex = 2000L,
            throughPartIndex = 0,
            retainedItems = listOf(retainedUser, retainedProgress),
        )
        host.commit(host.currentFrontier(), listOf(currentHandoff, Resume()))

        val followup = StableUserMessage(listOf(ContentItem.InputText("current window question")))
        val trailingProgress = IndexEvent.NoSteer.ProgressNote("trailing progress")
        val atIndex = host.commit(host.currentFrontier(), listOf(followup, trailingProgress))
        val frontier = host.currentFrontier()

        val activeCommits = storage.activeMessageWindowAt(atIndex, frontier.revertClock)
        assertEquals(listOf(currentHandoff, followup, trailingProgress), activeCommits)

        val rendered = activeCommits.withoutStructuredProgress().renderHandoffs(agentId, frontier.revertClock.value)
        assertEquals(listOf(retainedUser), assertIs<CompactionPoint.Summary>(rendered.first()).retainedItems)
        assertEquals(followup, rendered.last())
        val projected = ModelHistoryProjection().project(rendered)
        val serialized = projected.wirePayload()
        assertTrue("Retained handoff user context" in serialized)
        assertTrue("current window question" in serialized)
        for (excluded in listOf(
            "old pre-handoff message",
            "old nested progress",
            "handoff retained progress",
            "trailing progress",
        )) {
            assertFalse(excluded in serialized, "Unexpected leak of '$excluded' in $serialized")
        }
    }

    test("nested Handoff and structured progress inside Pruned and Repaired project cleanly for Responses, DeepSeek, and suffix estimation") {
        val agentId = AgentId(3744)
        val keptUser = StableUserMessage(listOf(ContentItem.InputText("kept active user message")))
        val nestedProgress = IndexEvent.NoSteer.ProgressNote("nested progress note")
        val encryptedReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret-reasoning"))
        val nestedHandoff = CompactionPoint.Handoff(883L, 1)
        val pruned = CompactionPoint.Pruned(listOf(keptUser, nestedProgress, encryptedReasoning, nestedHandoff))
        val repaired = CompactionPoint.Repaired(listOf(nestedProgress, keptUser, nestedHandoff))

        for (checkpoint in listOf<AgentCommit>(pruned, repaired)) {
            val rendered = listOf(checkpoint).withoutStructuredProgress().renderHandoffs(agentId, 3L)
            val expanded = assertIs<CompactionPoint>(rendered.single()).expandWindow()
            assertFalse(expanded.ambiguous)
            assertEquals(listOf<CompactionRetainedItem>(keptUser), expanded.history)
            assertIs<CompactionPoint.Summary>(expanded.artifact)
            assertTrue(expanded.active.isEmpty())

            val projected = ModelHistoryProjection().project(rendered)
            // Pre-boundary reasoning belongs to history and must not be extracted into Responses or DeepSeek replay.
            assertTrue(projected.filterIsInstance<ResponseItem.Reasoning>().isEmpty())
            val serialized = projected.wirePayload()
            assertTrue("kept active user message" in serialized)
            assertFalse("nested progress note" in serialized)
            assertFalse("secret-reasoning" in serialized)

            val deepSeekInput = projectDeepSeekHistory(
                rendered,
                OpenAiModelId("deepseek-v4-pro"),
            )
            val deepSeekSerialized = deepSeekInput.wirePayload()
            assertTrue("kept active user message" in deepSeekSerialized)
            assertFalse("nested progress note" in deepSeekSerialized)
            assertFalse("secret-reasoning" in deepSeekSerialized)

            for (protocol in listOf(OpenAiResponsesProtocol.CodexApi, OpenAiResponsesProtocol.DeepSeekResponses)) {
                assertTrue(estimateResponsesSuffixTokens(listOf(checkpoint), protocol, agentId, 3L) > 0L)
                assertTrue(estimateResponsesSuffixTokens(listOf(checkpoint), protocol, agentId = null, revertClock = 0L) > 0L)
            }
        }

        // Post-boundary reasoning stays in active (raw Responses projection only; trust gating lives in ResponsesWindow).
        val activePruned = CompactionPoint.Pruned(listOf(keptUser, nestedProgress, nestedHandoff, encryptedReasoning))
        val renderedActive = listOf(activePruned).withoutStructuredProgress().renderHandoffs(agentId, 3L)
        val expandedActive = assertIs<CompactionPoint>(renderedActive.single()).expandWindow()
        assertFalse(expandedActive.ambiguous)
        assertEquals(listOf<CompactionRetainedItem>(keptUser), expandedActive.history)
        assertIs<CompactionPoint.Summary>(expandedActive.artifact)
        assertEquals(listOf<AgentCommit>(encryptedReasoning), expandedActive.active)
        assertEquals(
            listOf(encryptedReasoning.item),
            ModelHistoryProjection().project(renderedActive).filterIsInstance<ResponseItem.Reasoning>(),
        )
        val activeDeepSeekSerialized = projectDeepSeekHistory(renderedActive, OpenAiModelId("deepseek-v4-pro")).wirePayload()
        assertTrue("kept active user message" in activeDeepSeekSerialized)
        assertFalse("nested progress note" in activeDeepSeekSerialized)
        assertFalse("secret-reasoning" in activeDeepSeekSerialized)
    }

    test("Responses preserves valid encrypted history while deterministic summaries expose only readable content") {
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained requirement")))
        val summaryCompaction = CompactionPoint.Summary(summary = "Completed S1 migration", retainedItems = listOf(retainedUser))
        val acpToolCall = StableAcpToolCall(
            toolCallId = "secret-acp-id", title = "Read build.gradle.kts", kind = "read", status = "completed", summary = "Loaded project modules",
            rawInput = buildJsonObject { put("secret_raw", "never-leak-input") },
            rawOutput = buildJsonObject { put("secret_out", "never-leak-output") },
        )
        val progressNote = IndexEvent.NoSteer.ProgressNote("Verify core test suite")
        val nativeRetained = StableUserMessage(listOf(ContentItem.InputText("Retained by native checkpoint")))
        val commits: List<AgentCommit> = listOf(
            summaryCompaction,
            CompactionPoint.Native(encryptedContent = "encrypted-compaction-blob", retainedItems = listOf(nativeRetained)),
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "encrypted-reasoning-blob")),
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "  ")),
            Continuation.Invalid("private-cursor-invalidation"),
            Completed.Failure("private-observation"),
            acpToolCall,
            progressNote,
            AssistantMessage.Final(listOf(ContentItem.OutputText("All checks lined up."))),
        )
        val projected = ModelHistoryProjection().project(commits.withoutStructuredProgress())
        val native = projected.filterIsInstance<ResponseItem.Compaction>().single()
        assertEquals("encrypted-compaction-blob", native.encryptedContent)
        val beforeNative = assertIs<ResponseItem.Message>(projected[projected.indexOf(native) - 1])
        assertEquals(nativeRetained.content, beforeNative.content)
        assertEquals("encrypted-reasoning-blob", projected.filterIsInstance<ResponseItem.Reasoning>().single().encryptedContent)
        val messages = projected.filterIsInstance<ResponseItem.Message>()
        val rendered = messages.joinToString("\n") { msg ->
            msg.content.joinToString("\n") { part ->
                when (part) {
                    is ContentItem.InputText -> part.text
                    is ContentItem.OutputText -> part.text
                    is ContentItem.InputImage -> "[image]"
                }
            }
        }
        for (expected in listOf(
            "Retained requirement", "Retained by native checkpoint",
            "Read build.gradle.kts", "Loaded project modules",
            "All checks lined up.",
        )) {
            assertTrue(expected in rendered, "Missing expected fragment: $expected")
        }
        val serialized = projected.wirePayload()
        val plaintext = buildDeterministicPlaintextSummary(commits)
        for (marker in listOf("Completed S1 migration", "Read build.gradle.kts", "Loaded project modules", "All checks lined up.")) {
            assertTrue(marker in plaintext)
        }
        assertFalse("encrypted-compaction-blob" in plaintext)
        assertFalse("encrypted-reasoning-blob" in plaintext)
        for (secret in listOf(
            "secret-acp-id", "Verify core test suite", "secret_raw", "secret_out",
            "never-leak-input", "never-leak-output", "private-cursor-invalidation", "private-observation",
        )) {
            assertFalse(secret in serialized, "Unexpected leak of $secret in $serialized")
            assertFalse(secret in plaintext)
        }
        assertTrue(messages.any { message ->
            message.role == MessageRole.User && message.content.any {
                it is ContentItem.InputText && "Completed S1 migration" in it.text
            }
        })
    }
}
