package io.github.stream29.kodex.agentstate.tool

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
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
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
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

val pendingToolEventProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("projects spawn_terminal with zero timeout and with explicit options") {
        val defaults = SpawnTerminalArguments(cmd = "pwd", name = "  检查结果 🧪  ", timeout = 0)
        for ((args, expected) in listOf(
            """{"cmd":"pwd","name":"  检查结果 🧪  ","timeout":0}""" to defaults,
            """{"cmd":"pwd","name":"  检查结果 🧪  ","timeout":3,"notify_on_exit":false,"workdir":".","max_output_tokens":50}""" to
                defaults.copy(timeout = 3, notifyOnExit = false, workdir = ".", maxOutputTokens = 50),
        )) {
            val call = functionCall(SpawnTerminalTools.Name, args)
            assertEquals(PendingToolDraft.Ready(PendingSpawnTerminal(call.callId, ItemId, expected)), call.toPendingToolDraft())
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
            assertInvalidArguments(SpawnTerminalTools.Name, args)
        }
    }

    test("await_event projects unanchored intent and anchors cleanly against storage clock") {
        val call = functionCall(AwaitEventTools.Name, """{"message":"Wait for terminal results","timeout":3}""")
        val draft = assertIs<PendingToolDraft.Await>(call.toPendingToolDraft())
        assertEquals(
            PendingAwaitIntent(call.callId, ItemId, AwaitEventArguments("Wait for terminal results", 3)),
            draft.intent,
        )
        assertEquals(
            PendingAwait(
                call.callId,
                ItemId,
                AwaitEventArguments("Wait for terminal results", 3),
                timeoutAt = CallTimestamp + 3.seconds,
                armedForAgentId = null,
                awaitId = AwaitId(42L),
            ),
            draft.intent.anchor(CallTimestamp, AwaitId(42L)),
        )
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

    test("projects read_media, update_plan, apply_patch, and rejects retired or unknown namespaced calls") {
        for ((name, arguments) in listOf(
            "exec_command" to """{"cmd":"pwd","name":"Inspect cwd","yield_time_ms":250}""",
            "set_cwd" to """{"cwd":"dev:/repo"}""",
            "write_stdin" to """{"session_id":9,"chars":"","yield_time_ms":250}""",
        )) {
            val call = functionCall(name, arguments)
            assertEquals(
                PendingToolDraft.Ready(PendingInvalidToolCall(call.callId, ItemId, PendingInvalidToolInvocation.Function(name, arguments = arguments), "Unknown or unsupported tool call: $name.")),
                call.toPendingToolDraft(),
            )
        }

        val readMedia = ReadMediaToolArguments(path = "diagram.png", detail = MediaDetail.Original)
        val plan = UpdatePlanArgs("Cut over model surface.", listOf(PlanItemArg("Verify tools.", StepStatus.InProgress)))
        val readCall = functionCall(ReadMediaTools.Name, OpenAiJsonCodec.encodeToString(ReadMediaToolArguments.serializer(), readMedia))
        val planCall = functionCall("update_plan", OpenAiJsonCodec.encodeToString(UpdatePlanArgs.serializer(), plan))
        assertEquals(PendingToolDraft.Ready(PendingReadMedia(readCall.callId, ItemId, readMedia)), readCall.toPendingToolDraft())
        assertEquals(PendingToolDraft.Ready(PendingPlanUpdate(planCall.callId, ItemId, plan)), planCall.toPendingToolDraft())

        val searchArguments = buildJsonObject { put("query", "connected drive tools"); put("limit", 3) }
        val searchCall = ResponseItem.ClientToolSearchCall(id = ItemId, callId = "call_search", arguments = searchArguments)
        assertEquals(
            PendingToolDraft.Ready(
                PendingInvalidToolCall(
                    searchCall.callId, ItemId,
                    PendingInvalidToolInvocation.Function("tool_search", arguments = searchArguments.toString()),
                    "Client tool_search is no longer supported.",
                ),
            ),
            searchCall.toPendingToolDraft(),
        )

        val patchText = "*** Begin Patch\n*** Delete File: obsolete.txt\n*** End Patch"
        val patchCall = ResponseItem.CustomToolCall(id = ItemId, callId = "call_patch", name = ApplyPatchTools.Name, input = patchText)
        assertEquals(PendingToolDraft.Ready(PendingPatch(patchCall.callId, ItemId, patchText.parsePatch())), patchCall.toPendingToolDraft())

        val namespaced = functionCall("search", """{"query":"design context"}""").copy(namespace = "google_drive")
        assertEquals(
            PendingToolDraft.Ready(
                PendingInvalidToolCall(
                    namespaced.callId, ItemId,
                    PendingInvalidToolInvocation.Function(namespaced.name, namespaced.namespace, namespaced.arguments),
                    "Unknown or unsupported tool call: google_drive.search.",
                ),
            ),
            namespaced.toPendingToolDraft(),
        )
    }
}

private fun functionCall(name: String, arguments: String) =
    ResponseItem.FunctionCall(id = ItemId, callId = "call_$name", name = name, arguments = arguments)

private fun assertInvalidArguments(name: String, arguments: String) {
    val call = functionCall(name, arguments)
    val ready = assertIs<PendingToolDraft.Ready>(call.toPendingToolDraft(), arguments)
    val pending = assertIs<PendingInvalidToolCall>(ready.record, arguments)
    assertEquals(call.callId, pending.callId)
    assertEquals(ItemId, pending.itemId)
    assertEquals(PendingInvalidToolInvocation.Function(name, arguments = arguments), pending.invocation)
    assertTrue(pending.message.startsWith("Invalid JSON arguments for $name:"), pending.message)
}
