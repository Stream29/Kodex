package io.github.stream29.kodex.agentstate.tool

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val CallTimestamp = Instant.parse("2026-11-18T00:00:00.001Z")

val pendingToolEventProjectionTest by testSuite {
    test("projects specialized function calls into direct pending branches") {
        val exec = ExecCommandArguments(
            command = "./gradlew check",
            name = "Verify project checks",
            workdir = "Kodex",
            yieldTimeMillis = 10_000,
        )
        val readMedia = ReadMediaToolArguments(path = "diagram.png", detail = MediaDetail.Original)
        val planArgs = UpdatePlanArgs(
            explanation = "Cut over model surface.",
            plan = listOf(PlanItemArg("Verify tools.", StepStatus.InProgress)),
        )
        val awaitEvent = AwaitEventArguments(
            listOf(
                AwaitEventInput.TerminalExited(terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")),
                AwaitEventInput.Timeout(3000),
            ),
            name = "Wait for terminal results",
        )
        val cases: List<Pair<ResponseItem.FunctionCall, PendingToolCall>> = listOf(
            functionCall(
                UnifiedExecTools.ExecCommandName,
                ExecCommandArguments.serializer(),
                exec,
            ) to PendingCommandExecution(
                callId = "call_${UnifiedExecTools.ExecCommandName}",
                itemId = ItemId,
                action = PendingCommandExecutionAction.ExecCommand(exec),
            ),
            functionCall(
                AwaitEventTools.Name,
                AwaitEventArguments.serializer(),
                awaitEvent,
            ) to PendingAwait(
                callId = "call_${AwaitEventTools.Name}",
                itemId = ItemId,
                arguments = awaitEvent,
                timeoutAt = CallTimestamp + 3000.milliseconds,
            ),
            functionCall(
                ReadMediaTools.Name,
                ReadMediaToolArguments.serializer(),
                readMedia,
            ) to PendingReadMedia(
                callId = "call_${ReadMediaTools.Name}",
                itemId = ItemId,
                arguments = readMedia,
            ),
            functionCall(
                "update_plan",
                UpdatePlanArgs.serializer(),
                planArgs,
            ) to PendingPlanUpdate(
                callId = "call_update_plan",
                itemId = ItemId,
                arguments = planArgs,
            ),
            ResponseItem.FunctionCall(
                id = ItemId,
                callId = "call_set_cwd",
                name = "set_cwd",
                arguments = """{"cwd":"dev:/repo"}""",
            ) to PendingSetCwd(
                callId = "call_set_cwd",
                itemId = ItemId,
                rawCwd = "dev:/repo",
            ),
        )

        cases.forEach { (call, expected) ->
            assertEquals(expected, call.toPendingToolEvent(CallTimestamp))
        }
    }

    test("projects retired client tool search to invalid tool call and apply patch to patch event") {
        val searchArguments = buildJsonObject {
            put("query", "connected drive tools")
            put("limit", 3)
        }
        val searchCall = ResponseItem.ClientToolSearchCall(
            id = ItemId,
            callId = "call_search",
            arguments = searchArguments,
        )
        val patchText = """
            *** Begin Patch
            *** Delete File: obsolete.txt
            *** End Patch
        """.trimIndent()
        val patchCall = ResponseItem.CustomToolCall(
            id = ItemId,
            callId = "call_patch",
            name = ApplyPatchTools.Name,
            input = patchText,
        )

        assertEquals(
            PendingInvalidToolCall(
                callId = "call_search",
                itemId = ItemId,
                invocation = PendingInvalidToolInvocation.Function(
                    name = "tool_search",
                    namespace = null,
                    arguments = searchArguments.toString(),
                ),
                message = "Client tool_search is no longer supported.",
            ),
            searchCall.toPendingToolEvent(CallTimestamp),
        )
        assertEquals(
            PendingPatch("call_patch", ItemId, patchText.parsePatch()),
            patchCall.toPendingToolEvent(CallTimestamp),
        )
    }

    test("routes parse failures and missing or invalid yield_time_ms to pending invalid tool call") {
        val invalidCalls = listOf(
            ResponseItem.FunctionCall(
                id = ItemId,
                callId = "call_invalid",
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":""",
            ),
            ResponseItem.FunctionCall(
                id = ItemId,
                callId = "call_exec_missing_yield",
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":"pwd","name":"Inspect cwd"}""",
            ),
            ResponseItem.FunctionCall(
                id = ItemId,
                callId = "call_exec_null_yield",
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":"pwd","name":"Inspect cwd","yield_time_ms":null}""",
            ),
            ResponseItem.FunctionCall(
                id = ItemId,
                callId = "call_exec_bad_yield",
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":"pwd","name":"Inspect cwd","yield_time_ms":"10s"}""",
            ),
            ResponseItem.FunctionCall(
                id = ItemId,
                callId = "call_await_bad_terminals",
                name = AwaitEventTools.Name,
                arguments = """{"name":"Wait for work","terminals":"not-an-array"}""",
            ),
        )

        invalidCalls.forEach { call ->
            val event = assertIs<PendingInvalidToolCall>(
                call.toPendingToolEvent(CallTimestamp),
                "Expected PendingInvalidToolCall for ${call.callId}",
            )
            assertEquals(call.callId, event.callId)
            assertEquals(call.id, event.itemId)
            val detail = when (call.callId) {
                "call_invalid" -> "unexpected end of the input at path: $"
                "call_await_bad_terminals" -> "`events` must be an array."
                "call_exec_bad_yield" -> "$.yield_time_ms"
                else -> "yield_time_ms"
            }
            assertTrue(detail in event.message, event.message)
            assertEquals(
                PendingInvalidToolInvocation.Function(
                    name = call.name,
                    arguments = call.arguments,
                ),
                event.invocation,
            )
        }
    }

    test("duplicate await events project an actionable invalid call rather than a pending wait") {
        for ((events, diagnostic) in listOf(
            """{"type":"user_message"},{"type":"user_message"}""" to "Duplicate `user_message` event",
            """{"type":"agent_stopped","agent_id":7,"expected_cache_nonce":1},
                {"type":"agent_stopped","agent_id":7,"expected_cache_nonce":2}""" to "Duplicate `agent_stopped` event for agent 7",
            """{"type":"timeout","duration_ms":10},{"type":"timeout","duration_ms":20}""" to "specify at most one timeout",
        )) {
            val call = ResponseItem.FunctionCall(
                name = AwaitEventTools.Name, callId = "duplicate-await",
                arguments = """{"name":"Wait for work","events":[$events]}""",
            )
            val invalid = assertIs<PendingInvalidToolCall>(call.toPendingToolEvent(CallTimestamp))
            assertEquals(call.callId, invalid.callId)
            assertTrue(diagnostic in invalid.message, invalid.message)
        }
    }

    test("rejects unnamed or malformed await calls as invalid instead of arming a deadline") {
        val events = """"events":[{"type":"timeout","duration_ms":1000}]"""
        for (name in listOf("", ""","name":null""", ""","name":123""", ""","name":"line\u2029break"""")) {
            val call = ResponseItem.FunctionCall(name = AwaitEventTools.Name, callId = "invalid-await", arguments = "{$events$name}")
            val rejected = assertIs<PendingInvalidToolCall>(call.toPendingToolEvent(CallTimestamp))
            assertTrue("`name` must be nonblank, single-line text." in rejected.message)
        }
    }

    test("strictly validates new exec_command names before projecting typed pending work") {
        val base = """"cmd":"not-in-diagnostic","yield_time_ms":100"""
        for (name in listOf(null, "null", "7", "true", "[]", "{}", "\"\"", "\"  \"", "\"a\\tb\"", "\"a\\r\\nb\"", "\"a\\u0085b\"", "\"a\\u2028b\"")) {
            val field = if (name == null) "" else ",\"name\":$name"
            val call = ResponseItem.FunctionCall(name = UnifiedExecTools.ExecCommandName, callId = "bad-name", arguments = "{$base$field}")
            val rejected = assertIs<PendingInvalidToolCall>(call.toPendingToolEvent(CallTimestamp))
            assertEquals("Expected nonblank, single-line text at $.name.", rejected.message)
        }
        val call = ResponseItem.FunctionCall(name = UnifiedExecTools.ExecCommandName, callId = "valid-name",
            arguments = """{$base,"name":"  检查结果 🧪  "}""")
        val pending = assertIs<PendingCommandExecution>(call.toPendingToolEvent(CallTimestamp))
        assertEquals("  检查结果 🧪  ", assertIs<PendingCommandExecutionAction.ExecCommand>(pending.action).arguments.name)
    }

    test("projects explicit exec_command yield_time_ms and rejects legacy write_stdin as invalid") {
        listOf(10_000L, 250L, 600_000L).forEach { yieldMillis ->
            val exec = ExecCommandArguments(command = "echo wait", name = "Check wait output", yieldTimeMillis = yieldMillis)
            val execCall = functionCall(
                UnifiedExecTools.ExecCommandName,
                ExecCommandArguments.serializer(),
                exec,
            )
            assertTrue(""""yield_time_ms":$yieldMillis""" in execCall.arguments)
            val execPending = assertIs<PendingCommandExecution>(execCall.toPendingToolEvent(CallTimestamp))
            assertEquals(PendingCommandExecutionAction.ExecCommand(exec), execPending.action)

            val write = WriteStdinArguments(sessionId = 9, chars = "", yieldTimeMillis = yieldMillis)
            val writeCall = functionCall(
                LegacyWriteStdinName,
                WriteStdinArguments.serializer(),
                write,
            )
            assertTrue(""""yield_time_ms":$yieldMillis""" in writeCall.arguments)
            assertEquals(
                PendingInvalidToolCall(
                    callId = writeCall.callId,
                    itemId = ItemId,
                    invocation = PendingInvalidToolInvocation.Function(
                        name = LegacyWriteStdinName,
                        namespace = null,
                        arguments = writeCall.arguments,
                    ),
                    message = "Unknown or unsupported tool call: $LegacyWriteStdinName.",
                ),
                writeCall.toPendingToolEvent(CallTimestamp),
            )
        }
    }

    test("routes unknown namespaced function calls to pending invalid tool calls") {
        val arguments = buildJsonObject { put("query", "design context") }
        val function = ResponseItem.FunctionCall(
            id = ItemId,
            callId = "call_dynamic",
            namespace = "google_drive",
            name = "search",
            arguments = arguments.toString(),
        )

        assertEquals(
            PendingInvalidToolCall(
                callId = function.callId,
                itemId = function.id,
                invocation = PendingInvalidToolInvocation.Function(
                    name = function.name,
                    namespace = function.namespace,
                    arguments = arguments.toString(),
                ),
                message = "Unknown or unsupported tool call: google_drive.search.",
            ),
            function.toPendingToolEvent(CallTimestamp),
        )
    }
}

private val ItemId: ResponseItemId = ResponseItemId("item_1")
private const val LegacyWriteStdinName: String = "write_stdin"

private fun <Arguments> functionCall(
    name: String,
    serializer: SerializationStrategy<Arguments>,
    arguments: Arguments,
    namespace: String? = null,
): ResponseItem.FunctionCall =
    ResponseItem.FunctionCall(
        id = ItemId,
        callId = "call_$name",
        namespace = namespace,
        name = name,
        arguments = OpenAiJsonCodec.encodeToString(serializer, arguments),
    )
