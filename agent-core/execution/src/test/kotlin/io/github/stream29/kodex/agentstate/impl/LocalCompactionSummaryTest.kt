package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val localCompactionSummaryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("readPlaintextCommitsForHandoff consumes only the active model window at the captured generation") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(101))
        val host = TestProviderHost(storage).also { it.acquire() }
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = CompactionPoint.Summary("existing summary")
        val native = CompactionPoint.Native(encryptedContent = "discard")
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary, Resume()))
        host.commit(host.currentFrontier(), listOf(native, Resume()))
        val atIndex = host.commit(host.currentFrontier(), listOf(Continuation.Invalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(native, after), readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex, resume = false)
        assertFailsWith<RevertClockMismatchException> { readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock) }
    }

    test("active window starting with Handoff does not backtrack into older Pruned checkpoints and projects with current agent identity") {
        val agentId = AgentId(3744)
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = agentId)
        val host = TestProviderHost(storage).also { it.acquire() }
        val oldUser = StableUserMessage(listOf(ContentItem.InputText("old pre-handoff message")))
        val oldProgress = IndexEvent.NoSteer.ProgressNote(
            "old nested progress",
            todo = listOf(PlanItemArg("Old step", StepStatus.Completed)),
        )
        val oldPlan = IndexEvent.NoSteer.PlanUpdate(
            UpdatePlanArgs(plan = listOf(PlanItemArg("Old plan step", StepStatus.Pending))),
        )
        val earlierPruned = CompactionPoint.Pruned(
            listOf(oldUser, oldProgress, oldPlan, CompactionPoint.Handoff(883L, 1)),
        )
        host.commit(host.currentFrontier(), listOf(earlierPruned, Resume()))

        val retainedProgress = IndexEvent.NoSteer.ProgressNote(
            "handoff retained progress",
            todo = listOf(PlanItemArg("Retained todo", StepStatus.InProgress)),
        )
        val retainedPlan = IndexEvent.NoSteer.PlanUpdate(
            UpdatePlanArgs(plan = listOf(PlanItemArg("Retained plan", StepStatus.Pending))),
        )
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained handoff user context")))
        val currentHandoff = CompactionPoint.Handoff(
            throughCommitIndex = 2000L,
            throughPartIndex = 0,
            retainedItems = listOf(retainedUser, retainedProgress, retainedPlan),
        )
        host.commit(host.currentFrontier(), listOf(currentHandoff, Resume()))

        val followup = StableUserMessage(listOf(ContentItem.InputText("current window question")))
        val trailingProgress = IndexEvent.NoSteer.ProgressNote("trailing progress", todo = emptyList())
        val atIndex = host.commit(host.currentFrontier(), listOf(followup, trailingProgress))
        val frontier = host.currentFrontier()

        val activeCommits = readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock)
        assertEquals(listOf(currentHandoff, followup, trailingProgress), activeCommits)

        val projected = projectPlaintextHistoryForCompaction(activeCommits, storage.agentId, frontier.revertClock.value)
        val serialized = projected.toString()
        assertTrue("--agent 3744 --to 2000 --expected-epoch ${frontier.revertClock.value}" in serialized)
        assertTrue("Retained handoff user context" in serialized)
        assertTrue("current window question" in serialized)
        for (excluded in listOf(
            "old pre-handoff message",
            "old nested progress",
            "Old step",
            "Old plan step",
            "handoff retained progress",
            "Retained todo",
            "Retained plan",
            "trailing progress",
            "[Plan Update]",
        )) {
            assertFalse(excluded in serialized, "Unexpected leak of '$excluded' in $serialized")
        }
    }

    test("nested Handoff and structured progress inside Pruned and Repaired project cleanly for Responses, DeepSeek, and suffix estimation") {
        val agentId = AgentId(3744)
        val keptUser = StableUserMessage(listOf(ContentItem.InputText("kept active user message")))
        val nestedProgress = IndexEvent.NoSteer.ProgressNote(
            "nested progress note",
            todo = listOf(PlanItemArg("Nested todo", StepStatus.InProgress)),
        )
        val nestedPlan = IndexEvent.NoSteer.PlanUpdate(
            UpdatePlanArgs(plan = listOf(PlanItemArg("Nested plan", StepStatus.Pending))),
        )
        val encryptedReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret-reasoning"))
        val nestedHandoff = CompactionPoint.Handoff(883L, 1)
        val pruned = CompactionPoint.Pruned(listOf(keptUser, nestedProgress, nestedPlan, encryptedReasoning, nestedHandoff))
        val repaired = CompactionPoint.Repaired(listOf(nestedProgress, nestedPlan, keptUser, nestedHandoff))

        for (checkpoint in listOf<AgentCommit>(pruned, repaired)) {
            val projected = projectPlaintextHistoryForCompaction(listOf(checkpoint), agentId, 3L)
            assertTrue(projected.none { it is ResponseItem.Reasoning })
            val serialized = projected.toString()
            assertTrue("kept active user message" in serialized)
            assertTrue("--agent 3744 --to 883 --expected-epoch 3" in serialized)
            for (excluded in listOf("nested progress note", "Nested todo", "Nested plan", "[Plan Update]", "secret-reasoning")) {
                assertFalse(excluded in serialized, "Unexpected leak of '$excluded' in $serialized")
            }

            val deepSeekInput = projectDeepSeekHistory(
                listOf(checkpoint).withoutStructuredProgress().renderHandoffs(agentId, 3L),
                OpenAiModelId("deepseek-v4-pro"),
                summary = true,
            )
            val deepSeekSerialized = deepSeekInput.toString()
            assertTrue("kept active user message" in deepSeekSerialized)
            assertTrue("--agent 3744 --to 883 --expected-epoch 3" in deepSeekSerialized)
            assertFalse("nested progress note" in deepSeekSerialized)
            assertFalse("Nested plan" in deepSeekSerialized)

            for (protocol in listOf(OpenAiResponsesProtocol.CodexApi, OpenAiResponsesProtocol.DeepSeekResponses)) {
                assertTrue(estimateResponsesSuffixTokens(listOf(checkpoint), protocol, agentId, 3L) > 0L)
                assertTrue(estimateResponsesSuffixTokens(listOf(checkpoint), protocol, agentId = null, revertClock = 0L) > 0L)
            }
        }
    }

    test("projectPlaintextHistoryForCompaction keeps ACP tools separate from plans and summary compactions while stripping encrypted blobs") {
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained requirement")))
        val summaryCompaction = CompactionPoint.Summary(summary = "Completed S1 migration", retainedItems = listOf(retainedUser))
        val acpToolCall = StableAcpToolCall(
            toolCallId = "secret-acp-id", title = "Read build.gradle.kts", kind = "read", status = "completed", summary = "Loaded project modules",
            rawInput = buildJsonObject { put("secret_raw", "never-leak-input") },
            rawOutput = buildJsonObject { put("secret_out", "never-leak-output") },
        )
        val acpPlanUpdate = IndexEvent.NoSteer.PlanUpdate(UpdatePlanArgs(
            explanation = "Verify core test suite",
            plan = listOf(PlanItemArg("Update tests", StepStatus.Completed), PlanItemArg("Run Gradle", StepStatus.InProgress)),
        ))
        val nativeRetained = StableUserMessage(listOf(ContentItem.InputText("Retained by native checkpoint")))
        val commits: List<AgentCommit> = listOf(
            summaryCompaction,
            CompactionPoint.Native(encryptedContent = "encrypted-compaction-blob", retainedItems = listOf(nativeRetained)),
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "encrypted-reasoning-blob")),
            Continuation.Invalid("private-cursor-invalidation"),
            Completed.Failure("private-observation"),
            acpToolCall,
            acpPlanUpdate,
            AssistantMessage.Final(listOf(ContentItem.OutputText("All checks lined up."))),
        )
        val projected = projectPlaintextHistoryForCompaction(commits)
        assertTrue(projected.none { it is ResponseItem.Compaction || it is ResponseItem.Reasoning })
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
            "Retained requirement", "Retained by native checkpoint", "[Context Summary]\nCompleted S1 migration",
            "[External Tool] Read build.gradle.kts (completed): Loaded project modules",
            "All checks lined up.",
        )) {
            assertTrue(expected in rendered, "Missing expected fragment: $expected")
        }
        val serialized = projected.toString()
        for (secret in listOf(
            "encrypted-compaction-blob", "encrypted-reasoning-blob", "secret-acp-id", "[Plan Update]", "Update tests", "Run Gradle",
            "never-leak-input", "never-leak-output", "private-cursor-invalidation", "private-observation",
        )) {
            assertFalse(secret in serialized, "Unexpected leak of $secret in $serialized")
        }
        assertTrue(messages.any { it.role == MessageRole.User && ContentItem.InputText("[Context Summary]\nCompleted S1 migration") in it.content })
    }
}
