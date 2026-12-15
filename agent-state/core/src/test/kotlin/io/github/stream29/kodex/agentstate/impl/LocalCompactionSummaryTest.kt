package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.openai.ProviderTarget
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal fun summaryCompletion(text: String): ResponsesStreamEvent.Completed = ResponsesStreamEvent.Completed(
    Response(id = "summary", output = listOf(
        ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText(text))),
    )),
)

val localCompactionSummaryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("requests a plaintext handoff summary in the conversation's language") {
        val summary = "已保留用户要求。"
        mockOpenAiClient {
            createResponse { request ->
                assertContains(request.instructions, "plaintext handoff summary in the conversation's language.")
                flowOf(ResponsesStreamEvent.OutputTextDelta("summary", 0, 0, "partial"), summaryCompletion(summary))
            }
        }.use { client ->
            assertEquals(summary, requestLocalCompactionSummary(
                client, target = ProviderTarget("https://example.invalid", "test"), model = OpenAiModelId("fixture-model"),
                historyInput = listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("保留用户要求。")))),
            ))
        }
    }

    test("a non-empty summary delta without completion cannot replace the window") {
        mockOpenAiClient {
            createResponse { flowOf(ResponsesStreamEvent.OutputTextDelta("summary", 0, 0, "partial")) }
        }.use { client ->
            assertFailsWith<IllegalStateException> {
                requestLocalCompactionSummary(client, null, OpenAiModelId("fixture"), emptyList())
            }
        }
    }

    test("backtracking uses only state commits at the captured generation and starts at the summary ordinal") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings())
        val host = TestProviderHost(storage).also { it.acquire() }
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = StableSummaryCompaction("existing summary")
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary))
        host.commit(host.currentFrontier(), listOf(StableContextCompaction(encryptedContent = "discard")))
        val atIndex = host.commit(host.currentFrontier(), listOf(StableContinuationInvalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(summary, after), readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex)
        assertFailsWith<RevertClockMismatchException> { readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock) }
    }

    test("projectPlaintextHistoryForCompaction includes ACP tools/plans and summary compactions while stripping encrypted blobs") {
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained requirement")))
        val summaryCompaction = StableSummaryCompaction(summary = "Completed S1 migration", retainedItems = listOf(retainedUser))
        val acpToolCall = StableAcpToolCall(
            toolCallId = "secret-acp-id", title = "Read build.gradle.kts", kind = "read", status = "completed", summary = "Loaded project modules",
            rawInput = buildJsonObject { put("secret_raw", "never-leak-input") },
            rawOutput = buildJsonObject { put("secret_out", "never-leak-output") },
        )
        val acpPlanUpdate = StableAcpPlanUpdate(UpdatePlanArgs(
            explanation = "Verify core test suite",
            plan = listOf(PlanItemArg("Update tests", StepStatus.Completed), PlanItemArg("Run Gradle", StepStatus.InProgress)),
        ))
        val nativeRetained = StableUserMessage(listOf(ContentItem.InputText("Retained by native checkpoint")))
        val commits: List<AgentCommit> = listOf(
            summaryCompaction,
            StableContextCompaction(encryptedContent = "encrypted-compaction-blob", retainedItems = listOf(nativeRetained)),
            StableReasoning(ResponseItem.Reasoning(encryptedContent = "encrypted-reasoning-blob")),
            StableContinuationInvalid("private-cursor-invalidation"),
            StableError("private-observation"),
            acpToolCall,
            acpPlanUpdate,
            StableAssistantMessage(listOf(ContentItem.OutputText("All checks lined up."))),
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
            "[External Tool] Read build.gradle.kts (completed): Loaded project modules", "[Plan Update]",
            "Update tests", "Run Gradle", "All checks lined up.",
        )) {
            assertTrue(expected in rendered, "Missing expected fragment: $expected")
        }
        val serialized = projected.toString()
        for (secret in listOf(
            "encrypted-compaction-blob", "encrypted-reasoning-blob", "secret-acp-id",
            "never-leak-input", "never-leak-output", "private-cursor-invalidation", "private-observation",
        )) {
            assertFalse(secret in serialized, "Unexpected leak of $secret in $serialized")
        }
        assertTrue(messages.any { it.role == MessageRole.User && ContentItem.InputText("[Context Summary]\nCompleted S1 migration") in it.content })
    }

    test("buildDeterministicPlaintextSummary formats prior summaries, messages, ACP tools/plans and handles empty history") {
        assertEquals("Previous conversation history was compacted.", buildDeterministicPlaintextSummary(emptyList()))
        assertEquals("Previous conversation history was compacted.", buildDeterministicPlaintextSummary(listOf(StableContextCompaction(encryptedContent = "ignored"))))
        val commits: List<AgentCommit> = listOf(
            StableSummaryCompaction(summary = "Prior milestone done."),
            StableUserMessage(listOf(ContentItem.InputText("Fix backend tests"))),
            StableAcpToolCall("tc-1", "Run gradle", status = "completed", summary = "All passed"),
            StableAcpToolCall("tc-2", "Inspect diff", status = "failed", summary = null),
            StableAcpPlanUpdate(UpdatePlanArgs(plan = listOf(PlanItemArg("Fix tests", StepStatus.Completed), PlanItemArg("Report results", StepStatus.Pending)))),
            StableAssistantMessage(listOf(ContentItem.OutputText("Backend tests are green."))),
        )
        val summary = buildDeterministicPlaintextSummary(commits + List(50) { StableRetry(it + 1, "ignore") })
        for (expected in listOf(
            "Prior summary:\nPrior milestone done.",
            "User: Fix backend tests",
            "Tool [Run gradle]: All passed",
            "Tool [Inspect diff]: failed",
            "Plan: Fix tests (Completed); Report results (Pending)",
            "Assistant: Backend tests are green.",
        )) {
            assertTrue(expected in summary, "Missing summary fragment: $expected")
        }
    }
}
