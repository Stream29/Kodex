package io.github.stream29.kodex.agentstate.tool

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val CallTimestamp = Instant.parse("2026-11-18T00:00:00.001Z")
private val ItemId = ResponseItemId("item_1")

val pendingToolEventProjectionTest by testSuite {
    test("projects spawn_terminal with zero timeout and with explicit options") {
        val name = UnifiedExecTools.SpawnTerminalName
        val defaults = SpawnTerminalArguments(cmd = "pwd", name = "  检查结果 🧪  ", timeout = 0)
        for ((args, expected) in listOf(
            """{"cmd":"pwd","name":"  检查结果 🧪  ","timeout":0}""" to defaults,
            """{"cmd":"pwd","name":"  检查结果 🧪  ","timeout":3,"notify_on_exit":false,"workdir":".","max_output_tokens":50}""" to
                defaults.copy(timeout = 3, notifyOnExit = false, workdir = ".", maxOutputTokens = 50),
        )) {
            val call = functionCall(name, args)
            assertEquals(
                PendingCommandExecution(call.callId, ItemId, PendingCommandExecutionAction.SpawnTerminal(expected)),
                call.toPendingToolEvent(CallTimestamp),
            )
        }
    }

    test("spawn_terminal rejects invalid JSON, unknown keys, and malformed fields") {
        val base = """"cmd":"pwd","name":"Inspect cwd""""
        val valid = """$base,"timeout":1"""
        for (args in listOf(
            "[]", """{"cmd":""", "{}", "{$base}", """{"cmd":" ","name":"Inspect cwd","timeout":0}""",
            """{"cmd":false,"name":"Inspect cwd","timeout":0}""",
            """{"cmd":"pwd","name":" ","timeout":0}""", """{"cmd":"pwd","name":"a\u2028b","timeout":0}""",
            """{"cmd":"pwd","name":123,"timeout":0}""",
            """{$base,"timeout":-1}""", """{$base,"timeout":"1"}""", """{$base,"timeout":1.0}""",
            """{$base,"timeout":1e0}""", """{$base,"timeout":true}""",
            """{$valid,"notify_on_exit":"false"}""", """{$valid,"notify_on_exit":null}""",
            """{$valid,"max_output_tokens":"50"}""", """{$valid,"workdir":false}""",
            """{$valid,"shell":42}""", """{$valid,"yield_time_ms":10}""",
        )) {
            assertInvalidArguments(UnifiedExecTools.SpawnTerminalName, args)
        }
    }

    test("await_event projects a required deadline anchored to the call timestamp") {
        val call = functionCall(AwaitEventTools.Name, """{"message":"Wait for terminal results","timeout":3}""")
        assertEquals(
            PendingAwait(
                callId = call.callId,
                itemId = ItemId,
                arguments = AwaitEventArguments(message = "Wait for terminal results", timeoutSeconds = 3),
                timeoutAt = CallTimestamp + 3.seconds,
            ),
            call.toPendingToolEvent(CallTimestamp),
        )
    }

    test("await_event rejects legacy filters, missing and malformed timeouts, and unknown keys") {
        val message = """"message":"Wait for work""""
        for (args in listOf(
            "[]", "{}", "{$message}", """{"timeout":3}""",
            """{"name":"Wait for work","events":[{"type":"user_message"}]}""",
            """{$message,"timeout":3,"events":[]}""", """{$message,"timeout":3,"other":false}""",
            """{$message,"timeout":0}""", """{$message,"timeout":-1}""", """{$message,"timeout":"3"}""",
            """{$message,"timeout":3.0}""", """{$message,"timeout":3e0}""", """{$message,"timeout":null}""",
            """{"message":" ","timeout":3}""", """{"message":"line\u2029break","timeout":3}""",
            """{"message":42,"timeout":3}""",
        )) {
            assertInvalidArguments(AwaitEventTools.Name, args)
        }
    }

    test("retired exec_command, set_cwd and write_stdin are unsupported even with valid legacy arguments") {
        for ((name, arguments) in listOf(
            "exec_command" to """{"cmd":"pwd","name":"Inspect cwd","yield_time_ms":250}""",
            "set_cwd" to """{"cwd":"dev:/repo"}""",
            "write_stdin" to """{"session_id":9,"chars":"","yield_time_ms":250}""",
        )) {
            val call = functionCall(name, arguments)
            assertEquals(
                PendingInvalidToolCall(
                    call.callId, ItemId, PendingInvalidToolInvocation.Function(name, arguments = arguments),
                    "Unknown or unsupported tool call: $name.",
                ),
                call.toPendingToolEvent(CallTimestamp),
            )
        }
    }

    test("projects read_media and update_plan into direct pending branches") {
        val readMedia = ReadMediaToolArguments(path = "diagram.png", detail = MediaDetail.Original)
        val plan = UpdatePlanArgs(
            explanation = "Cut over model surface.",
            plan = listOf(PlanItemArg("Verify tools.", StepStatus.InProgress)),
        )
        val readCall = functionCall(ReadMediaTools.Name, OpenAiJsonCodec.encodeToString(ReadMediaToolArguments.serializer(), readMedia))
        val planCall = functionCall("update_plan", OpenAiJsonCodec.encodeToString(UpdatePlanArgs.serializer(), plan))
        assertEquals(PendingReadMedia(readCall.callId, ItemId, readMedia), readCall.toPendingToolEvent(CallTimestamp))
        assertEquals(PendingPlanUpdate(planCall.callId, ItemId, plan), planCall.toPendingToolEvent(CallTimestamp))
    }

    test("projects retired client tool search to invalid tool call and apply patch to patch event") {
        val searchArguments = buildJsonObject {
            put("query", "connected drive tools")
            put("limit", 3)
        }
        val searchCall = ResponseItem.ClientToolSearchCall(id = ItemId, callId = "call_search", arguments = searchArguments)
        val patchText = """
            *** Begin Patch
            *** Delete File: obsolete.txt
            *** End Patch
        """.trimIndent()
        val patchCall = ResponseItem.CustomToolCall(id = ItemId, callId = "call_patch", name = ApplyPatchTools.Name, input = patchText)
        assertEquals(
            PendingInvalidToolCall(
                searchCall.callId, ItemId,
                PendingInvalidToolInvocation.Function("tool_search", arguments = searchArguments.toString()),
                "Client tool_search is no longer supported.",
            ),
            searchCall.toPendingToolEvent(CallTimestamp),
        )
        assertEquals(PendingPatch(patchCall.callId, ItemId, patchText.parsePatch()), patchCall.toPendingToolEvent(CallTimestamp))
    }

    test("routes unknown namespaced function calls to pending invalid tool calls") {
        val function = functionCall("search", """{"query":"design context"}""").copy(namespace = "google_drive")
        assertEquals(
            PendingInvalidToolCall(
                function.callId, ItemId,
                PendingInvalidToolInvocation.Function(function.name, function.namespace, function.arguments),
                "Unknown or unsupported tool call: google_drive.search.",
            ),
            function.toPendingToolEvent(CallTimestamp),
        )
    }
}

private fun functionCall(name: String, arguments: String) =
    ResponseItem.FunctionCall(id = ItemId, callId = "call_$name", name = name, arguments = arguments)

private fun assertInvalidArguments(name: String, arguments: String) {
    val call = functionCall(name, arguments)
    val pending = assertIs<PendingInvalidToolCall>(call.toPendingToolEvent(CallTimestamp), arguments)
    assertEquals(call.callId, pending.callId)
    assertEquals(ItemId, pending.itemId)
    assertEquals(PendingInvalidToolInvocation.Function(name, arguments = arguments), pending.invocation)
    assertTrue(pending.message.startsWith("Invalid JSON arguments for $name:"), pending.message)
}
