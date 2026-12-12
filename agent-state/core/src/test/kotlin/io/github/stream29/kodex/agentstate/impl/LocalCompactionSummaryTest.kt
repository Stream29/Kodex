package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val localCompactionSummaryTest by testSuite {
    test("requests a plaintext handoff summary in the conversation's language") {
        val summary = "已保留用户要求。"
        mockOpenAiClient {
            createResponse { request ->
                assertContains(request.instructions, "plaintext handoff summary in the conversation's language.")
                flowOf(ResponsesStreamEvent.OutputTextDelta("summary", 0, 0, summary))
            }
        }.use { client ->
            assertEquals(summary, requestLocalCompactionSummary(
                client, target = null, model = OpenAiModelId("fixture-model"),
                historyInput = listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("保留用户要求。")))),
            ))
        }
    }

    test("backtracking uses only state commits at the captured generation and starts at the summary ordinal") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings())
        val host = ProjectionTestHost(storage)
        host.acquire()
        val obsolete = StableUserMessage(listOf(ContentItem.InputText("preceded the plaintext summary")))
        val summary = StableSummaryCompaction("existing summary")
        val after = StableUserMessage(listOf(ContentItem.InputText("new followup")))
        host.commit(host.currentFrontier(), listOf(obsolete, summary))
        host.commit(host.currentFrontier(), listOf(StableContextCompaction(encryptedContent = "discard")))
        val atIndex = host.commit(host.currentFrontier(), listOf(StableContinuationInvalid(), after, StableRetry(1, "excluded")))
        val frontier = host.currentFrontier()
        assertEquals(listOf(summary, after), readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock))
        storage.revertTo(frontier.revertClock, frontier.turnClock, atIndex)
        assertFailsWith<RevertClockMismatchException> {
            readPlaintextCommitsForHandoff(storage, atIndex, frontier.revertClock)
        }
    }

    test("projectPlaintextHistoryForCompaction includes ACP tool calls, ACP plans, and summary compactions while stripping encrypted blobs") {
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("Retained requirement")))
        val summaryCompaction = StableSummaryCompaction(
            summary = "Completed S1 migration",
            retainedItems = listOf(retainedUser),
        )
        val acpToolCall = StableAcpToolCall(
            toolCallId = "secret-acp-id",
            title = "Read build.gradle.kts",
            kind = "read",
            status = "completed",
            summary = "Loaded project modules",
            rawInput = buildJsonObject { put("secret_raw", "never-leak-input") },
            rawOutput = buildJsonObject { put("secret_out", "never-leak-output") },
        )
        val acpPlanUpdate = StableAcpPlanUpdate(
            arguments = UpdatePlanArgs(
                explanation = "Verify core test suite",
                plan = listOf(
                    PlanItemArg("Update tests", StepStatus.Completed),
                    PlanItemArg("Run Gradle", StepStatus.InProgress),
                ),
            ),
        )
        val nativeRetained = StableUserMessage(listOf(ContentItem.InputText("Retained by native checkpoint")))
        val encryptedCompaction = StableContextCompaction(
            encryptedContent = "encrypted-compaction-blob", retainedItems = listOf(nativeRetained),
        )
        val encryptedReasoning = StableReasoning(
            ResponseItem.Reasoning(encryptedContent = "encrypted-reasoning-blob"),
        )
        val commits: List<AgentCommit> = listOf(
            summaryCompaction,
            encryptedCompaction,
            encryptedReasoning,
            StableContinuationInvalid("private-cursor-invalidation"),
            StableError("private-observation"),
            acpToolCall,
            acpPlanUpdate,
            StableAssistantMessage(listOf(ContentItem.OutputText("All checks lined up."))),
        )

        val projected = projectPlaintextHistoryForCompaction(commits)
        assertTrue(projected.none { it is ResponseItem.Compaction })
        assertTrue(projected.none { it is ResponseItem.Reasoning })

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
        assertTrue("Retained requirement" in rendered)
        assertTrue("Retained by native checkpoint" in rendered)
        assertTrue("[Context Summary]\nCompleted S1 migration" in rendered)
        assertTrue("[External Tool] Read build.gradle.kts (completed): Loaded project modules" in rendered)
        assertTrue("[Plan Update]" in rendered)
        assertTrue("Update tests" in rendered)
        assertTrue("Run Gradle" in rendered)
        assertTrue("All checks lined up." in rendered)

        val serialized = projected.toString()
        for (secret in listOf(
            "encrypted-compaction-blob", "encrypted-reasoning-blob", "secret-acp-id", "never-leak-input",
            "never-leak-output", "private-cursor-invalidation", "private-observation",
        )) {
            assertFalse(secret in serialized, "Unexpected leak of $secret in $serialized")
        }
        assertTrue(messages.any { it.role == MessageRole.User && ContentItem.InputText("[Context Summary]\nCompleted S1 migration") in it.content })
    }

    test("buildDeterministicPlaintextSummary formats prior summaries, messages, ACP tools, and ACP plans and handles empty history") {
        assertEquals(
            "Previous conversation history was compacted.",
            buildDeterministicPlaintextSummary(emptyList()),
        )
        assertEquals(
            "Previous conversation history was compacted.",
            buildDeterministicPlaintextSummary(listOf(StableContextCompaction(encryptedContent = "ignored"))),
        )

        val commits: List<AgentCommit> = listOf(
            StableSummaryCompaction(summary = "Prior milestone done."),
            StableUserMessage(listOf(ContentItem.InputText("Fix backend tests"))),
            StableAcpToolCall(
                toolCallId = "tc-1",
                title = "Run gradle",
                status = "completed",
                summary = "All passed",
            ),
            StableAcpToolCall(
                toolCallId = "tc-2",
                title = "Inspect diff",
                status = "failed",
                summary = null,
            ),
            StableAcpPlanUpdate(
                arguments = UpdatePlanArgs(
                    plan = listOf(
                        PlanItemArg("Fix tests", StepStatus.Completed),
                        PlanItemArg("Report results", StepStatus.Pending),
                    ),
                ),
            ),
            StableAssistantMessage(listOf(ContentItem.OutputText("Backend tests are green."))),
        )

        val summary = buildDeterministicPlaintextSummary(commits + List(50) { StableRetry(it + 1, "ignore") })
        assertTrue("Prior summary:\nPrior milestone done." in summary)
        assertTrue("User: Fix backend tests" in summary)
        assertTrue("Tool [Run gradle]: All passed" in summary)
        assertTrue("Tool [Inspect diff]: failed" in summary)
        assertTrue("Plan: Fix tests (Completed); Report results (Pending)" in summary)
        assertTrue("Assistant: Backend tests are green." in summary)
    }
}
