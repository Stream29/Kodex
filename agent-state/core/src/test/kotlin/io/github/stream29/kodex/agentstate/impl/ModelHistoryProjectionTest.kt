package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import kotlin.test.assertEquals
import kotlin.test.assertIs

val modelHistoryProjectionTest by testSuite {
    test("only state-track commits become model input and their order is preserved") {
        val settings = testResponsesSettings()
        val user = StableUserMessage(listOf(ContentItem.InputText("real input")))
        val checkpoint = StableContextCompaction(
            encryptedContent = "native checkpoint",
            retainedItems = listOf(user),
        )
        val cursor = StableContinuation(
            ContinuationCursor.Responses("test-provider", OpenAiModelId("test-model"), settings.cwd, previousResponseId = "remote"),
            revertClock = 1,
        )
        val note = StableMessageCommit("operator note, not a model message")
        assertEquals(AgentCommitTrack.Observation, note.commitType.track)
        val projected = ModelHistoryProjection().project(listOf(
            settings, UnstableSnapshot(emptyList()), cursor, checkpoint, StableRetry(1, "retry"),
            LlmRequestMeta.Usage(42), AskUserSnapshot(emptyList()), StableError("error"), note,
            StableContinuationInvalid(), user,
        ))
        assertEquals(checkpoint.toResponseHistoryItems() + user.toResponseHistoryItems(), projected)
    }

    test("replays persisted exec_command records without projecting them as new tool calls") {
        val historical = StableCommandExecution(
            callId = "legacy-exec",
            action = StableCommandExecutionAction.ExecCommand(
                ExecCommandArguments(command = "pwd", name = "Inspect cwd", yieldTimeMillis = 1000),
            ),
            result = StableCommandExecutionResult.Failure("interrupted"),
        )
        val decoded = assertIs<StableCommandExecution>(
            historical.commitType.decodePayloadJson(historical.encodePayloadJson()),
        )
        assertEquals(historical, decoded)
        val projected = ModelHistoryProjection().project(listOf(decoded))
        assertEquals("exec_command", assertIs<ResponseItem.FunctionCall>(projected[0]).name)
        assertEquals(historical.callId, assertIs<ResponseItem.FunctionCallOutput>(projected[1]).callId)
    }
}
