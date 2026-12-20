package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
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
    test("backtracking uses only state commits at the captured generation and starts at the summary ordinal") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings())
        val host = TestProviderHost(storage).also { it.acquire() }
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = CompactionPoint.Summary("existing summary")
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary, Resume()))
        host.commit(host.currentFrontier(), listOf(CompactionPoint.Native(encryptedContent = "discard"), Resume()))
        val atIndex = host.commit(host.currentFrontier(), listOf(Continuation.Invalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(summary, after), readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex, resume = false)
        assertFailsWith<RevertClockMismatchException> { readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock) }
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
