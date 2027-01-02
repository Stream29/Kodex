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
        val point = CompactionPoint(retained, CompactionPoint.Native(encryptedContent = "opaque"), emptyList(), state)
        val projected = listOf<AgentCommit>(point, progress, user).withoutStructuredProgress()
        assertEquals(
            listOf<AgentCommit>(
                CompactionPoint(listOf(user, user), CompactionPoint.Native(encryptedContent = "opaque"), emptyList(), CompactionWindowState(v = 1)),
                user,
            ),
            projected,
        )
        assertEquals(state, point.windowState)
        assertEquals(retained, point.retainedItems)
    }

    test("active message window starts at the latest checkpoint and requires the captured generation") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(101))
        val host = TestTurnOwner(storage).also { it.acquire() }
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = testCompactionPoint(CompactionPoint.Summary("existing summary"))
        val native = testCompactionPoint(CompactionPoint.Native(encryptedContent = "discard"))
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary, Resume()))
        host.commit(host.currentFrontier(), listOf(native, Resume()))
        val atIndex = host.commit(host.currentFrontier(), listOf(Continuation.Invalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(native, after), storage.activeMessageWindowAt(atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex, resume = false)
        assertFailsWith<RevertClockMismatchException> { storage.activeMessageWindowAt(atIndex, frontier.revertClock) }
    }

    test("active window starting with Handoff does not backtrack into older checkpoints") {
        val agentId = AgentId(3744)
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = agentId)
        val host = TestTurnOwner(storage).also { it.acquire() }
        val oldUser = StableUserMessage(listOf(ContentItem.InputText("old pre-handoff message")))
        val oldProgress = IndexEvent.NoSteer.ProgressNote("old nested progress")
        val earlierPoint = CompactionPoint(
            retainedItems = listOf(oldUser, oldProgress),
            artifact = CompactionPoint.Handoff(883L, 1),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        host.commit(host.currentFrontier(), listOf(earlierPoint, Resume()))

        val retainedProgress = IndexEvent.NoSteer.ProgressNote("handoff retained progress")
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained handoff user context")))
        val currentHandoff = CompactionPoint(
            retainedItems = listOf(retainedUser, retainedProgress),
            artifact = CompactionPoint.Handoff(throughCommitIndex = 2000L, throughPartIndex = 0),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        host.commit(host.currentFrontier(), listOf(currentHandoff, Resume()))

        val followup = StableUserMessage(listOf(ContentItem.InputText("current window question")))
        val trailingProgress = IndexEvent.NoSteer.ProgressNote("trailing progress")
        val atIndex = host.commit(host.currentFrontier(), listOf(followup, trailingProgress))
        val frontier = host.currentFrontier()

        val activeCommits = storage.activeMessageWindowAt(atIndex, frontier.revertClock)
        assertEquals(listOf(currentHandoff, followup, trailingProgress), activeCommits)

        val rendered = activeCommits.withoutStructuredProgress().renderHandoffs(agentId, frontier.revertClock.value)
        val renderedPoint = assertIs<CompactionPoint>(rendered.first())
        assertIs<CompactionPoint.Summary>(renderedPoint.artifact)
        assertEquals(listOf(retainedUser), renderedPoint.retainedItems)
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

    test("Handoff and structured progress inside unified CompactionPoint project cleanly for Responses, DeepSeek, and suffix estimation") {
        val agentId = AgentId(3744)
        val keptUser = StableUserMessage(listOf(ContentItem.InputText("kept active user message")))
        val nestedProgress = IndexEvent.NoSteer.ProgressNote("nested progress note")
        val encryptedReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret-reasoning"))
        val nestedHandoff = CompactionPoint.Handoff(883L, 1)
        val retainedFirst = CompactionPoint(
            retainedItems = listOf(keptUser, nestedProgress),
            artifact = nestedHandoff,
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        val progressFirst = CompactionPoint(
            retainedItems = listOf(nestedProgress, keptUser),
            artifact = nestedHandoff,
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )

        for (checkpoint in listOf<AgentCommit>(retainedFirst, progressFirst)) {
            val rendered = listOf(checkpoint).withoutStructuredProgress().renderHandoffs(agentId, 3L)
            val point = assertIs<CompactionPoint>(rendered.single())
            assertEquals(listOf<CompactionRetainedItem>(keptUser), point.retainedItems)
            assertIs<CompactionPoint.Summary>(point.artifact)
            assertTrue(point.active.isEmpty())

            val projected = ModelHistoryProjection().project(rendered)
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
        val activePoint = CompactionPoint(
            retainedItems = listOf(keptUser, nestedProgress),
            artifact = nestedHandoff,
            active = listOf(encryptedReasoning),
            windowState = CompactionWindowState(v = 1),
        )
        val renderedActive = listOf<AgentCommit>(activePoint).withoutStructuredProgress().renderHandoffs(agentId, 3L)
        val renderedSingle = assertIs<CompactionPoint>(renderedActive.single())
        assertEquals(listOf<CompactionRetainedItem>(keptUser), renderedSingle.retainedItems)
        assertIs<CompactionPoint.Summary>(renderedSingle.artifact)
        assertEquals(listOf<AgentCommit>(encryptedReasoning), renderedSingle.active)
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
        val summaryCompaction = CompactionPoint(
            retainedItems = listOf(retainedUser),
            artifact = CompactionPoint.Summary(summary = "Completed S1 migration"),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        val acpToolCall = StableAcpToolCall(
            toolCallId = "secret-acp-id", title = "Read build.gradle.kts", kind = "read", status = "completed", summary = "Loaded project modules",
            rawInput = buildJsonObject { put("secret_raw", "never-leak-input") },
            rawOutput = buildJsonObject { put("secret_out", "never-leak-output") },
        )
        val progressNote = IndexEvent.NoSteer.ProgressNote("Verify core test suite")
        val nativeRetained = StableUserMessage(listOf(ContentItem.InputText("Retained by native checkpoint")))
        val binding = CompactionPrivateBinding(
            protocol = OpenAiResponsesProtocol.CodexApi.name,
            providerId = "test-provider",
            model = "test-model",
            cwd = AgentCwd("test-env", "."),
            generation = "gen-1",
            agentId = AgentId(1),
            revertClock = 0L,
        )
        val nativeCompaction = CompactionPoint(
            retainedItems = listOf(nativeRetained),
            artifact = CompactionPoint.Native(encryptedContent = "encrypted-compaction-blob"),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1, privateBinding = binding),
        )
        val tail: List<AgentCommit> = listOf(
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "encrypted-reasoning-blob")),
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "  ")),
            Continuation.Invalid("private-cursor-invalidation"),
            Completed.Failure("private-observation"),
            acpToolCall,
            progressNote,
            AssistantMessage.Final(listOf(ContentItem.OutputText("All checks lined up."))),
        )
        val nativeProjected = ModelHistoryProjection().project((listOf(nativeCompaction) + tail).withoutStructuredProgress())
        val native = nativeProjected.filterIsInstance<ResponseItem.Compaction>().single()
        assertEquals("encrypted-compaction-blob", native.encryptedContent)
        val beforeNative = assertIs<ResponseItem.Message>(nativeProjected[nativeProjected.indexOf(native) - 1])
        assertEquals(nativeRetained.content, beforeNative.content)
        assertEquals("encrypted-reasoning-blob", nativeProjected.filterIsInstance<ResponseItem.Reasoning>().single().encryptedContent)

        val summaryProjected = ModelHistoryProjection().project((listOf(summaryCompaction) + tail).withoutStructuredProgress())
        val messages = (summaryProjected + nativeProjected).filterIsInstance<ResponseItem.Message>()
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
        val serialized = (summaryProjected + nativeProjected).wirePayload()
        val plaintext = buildDeterministicPlaintextSummary(listOf(summaryCompaction, nativeCompaction) + tail)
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
