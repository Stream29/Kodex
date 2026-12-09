package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private val pendingEventJson = Json

val pendingToolEventSerializationTest by testSuite {
    test("round trips typed pending events without duplicate raw calls") {
        val patchText = """
            *** Begin Patch
            *** Delete File: obsolete.txt
            *** End Patch
        """.trimIndent()
        val events: List<PendingToolCall> = listOf(
            PendingSetCwd(
                callId = "call_set_cwd",
                itemId = ResponseItemId("item_set_cwd"),
                rawCwd = "mac:/repo",
            ),
            PendingPatch(
                callId = "call_apply_patch",
                itemId = ResponseItemId("item_apply_patch"),
                diff = patchText.parsePatch(),
            ),
            PendingReadMedia(
                callId = "call_read_media",
                itemId = ResponseItemId("item_read_media"),
                arguments = ReadMediaToolArguments(path = "diagram.png"),
            ),
        )

        events.forEach { event ->
            val encoded = pendingEventJson.encodeToString(event)
            val element = pendingEventJson.parseToJsonElement(encoded).jsonObject
            assertEquals(true, "type" in element)
            assertEquals(event, pendingEventJson.decodeFromString<PendingToolCall>(encoded))
        }
    }

    test("failed pending plan_update and set_cwd produce typed stable tool commits") {
        val plan = PendingPlanUpdate(
            callId = "call_plan",
            arguments = UpdatePlanArgs("exp", listOf(PlanItemArg("s1", StepStatus.Pending))),
        )
        val failedPlan = assertIs<StablePlanUpdate>(plan.toFailedToolEvent("interrupted"))
        assertEquals(StablePlanUpdateResult.Failure("interrupted"), failedPlan.result)

        val setCwd = PendingSetCwd(callId = "call_cwd", rawCwd = "mac:/repo")
        val failedSetCwd = assertIs<StableSetCwd>(setCwd.toFailedToolEvent("interrupted"))
        assertEquals(StableSetCwdResult.Failure(message = "interrupted"), failedSetCwd.result)
    }

    test("preserves specialized tool identity and rejects malformed command payloads") {
        val cases: List<Pair<PendingToolCall, Pair<String, String?>>> = listOf(
            PendingSetCwd(callId = "call_cwd", rawCwd = "mac:/repo") to ("set_cwd" to null),
            PendingReadMedia(
                callId = "call_read_media",
                arguments = ReadMediaToolArguments("image.png"),
            ) to ("read_media" to null),
            PendingAwait(
                callId = "call_await",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(7)), name = "Wait for terminal exit"),
            ) to ("await_event" to null),
            PendingCommandExecution(
                callId = "call_exec",
                action = PendingCommandExecutionAction.ExecCommand(
                    ExecCommandArguments("pwd", name = "Inspect working directory", yieldTimeMillis = 10_000),
                ),
            ) to ("exec_command" to null),
            PendingCommandExecution(
                callId = "call_write",
                action = PendingCommandExecutionAction.WriteStdin(
                    WriteStdinArguments(7, yieldTimeMillis = 250),
                ),
            ) to ("write_stdin" to null),
            PendingPlanUpdate(
                callId = "call_update_plan",
                arguments = UpdatePlanArgs(
                    explanation = null,
                    plan = listOf(PlanItemArg("Review", StepStatus.InProgress)),
                ),
            ) to ("update_plan" to null),
        )

        cases.forEach { (event, identity) ->
            assertEquals(identity.first, event.toolName)
            assertEquals(identity.second, event.toolNamespace)
        }

        assertFailsWith<SerializationException> {
            pendingEventJson.decodeFromString<PendingToolCall>(
                """{"type":"command_execution","call_id":"call_exec","action":{"type":"exec_command","arguments":{"cmd":"pwd","name":"Inspect working directory"}}}""",
            )
        }
        assertFailsWith<SerializationException> {
            pendingEventJson.decodeFromString<PendingToolCall>(
                """{"type":"command_execution","call_id":"call_write","action":{"type":"write_stdin","arguments":{"session_id":7}}}""",
            )
        }
    }
}
