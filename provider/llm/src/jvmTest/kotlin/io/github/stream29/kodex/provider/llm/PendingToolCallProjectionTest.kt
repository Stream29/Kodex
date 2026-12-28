package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.ResponsesApiNamespace
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
import io.github.stream29.kodex.utils.applypatch.DeleteFileHunk
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val CallTimestamp = Instant.parse("2026-11-18T00:00:00.001Z")
private val ItemId = ResponseItemId("item_1")

val pendingToolEventProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("visible tool specs advertise spawn_script without the retired spawn_terminal alias") {
        val names = visibleToolSpecs(emptyList()).map { spec ->
            when (spec) {
                is ResponsesApiTool -> spec.name
                is FreeformTool -> spec.name
                is ResponsesApiNamespace -> spec.name
            }
        }
        assertEquals(true, "spawn_script" in names)
        assertEquals(false, "spawn_terminal" in names)
    }

    test("projects spawn_script with zero timeout and with explicit options") {
        val defaults = SpawnTerminalArguments(cmd = "pwd", name = "  检查结果 🧪  ", timeout = 0)
        for ((args, expected) in listOf(
            """{"script":"pwd","name":"  检查结果 🧪  ","timeout":0}""" to defaults,
            """{"script":"pwd","name":"  检查结果 🧪  ","timeout":0,"workdir":null,"interpreter":null}""" to defaults,
            """{"script":"pwd","name":"  检查结果 🧪  ","timeout":3,"notify_on_exit":false,"workdir":".","interpreter":" bash ","max_output_tokens":50}""" to
                defaults.copy(timeout = 3, notifyOnExit = false, workdir = ".", shell = " bash ", maxOutputTokens = 50),
        )) {
            val call = functionCall(SpawnTerminalTools.Name, args)
            assertEquals(PendingToolDraft.Ready(PendingSpawnTerminal(call.callId, ItemId, expected)), call.toPendingToolDraft())
        }
    }

    test("spawn_script rejects invalid JSON, old or mixed keys, unknown keys, and malformed fields") {
        val base = """"script":"pwd","name":"Inspect cwd""""
        val valid = """$base,"timeout":1"""
        for (args in listOf(
            "[]", """{"script":""", "{}", "{$base}",
            """{"cmd":"pwd","name":"Inspect cwd","timeout":0}""",
            """{$valid,"cmd":"pwd"}""", """{$valid,"shell":"bash"}""",
            """{$valid,"interpreter":"zsh","shell":"bash"}""",
            """{"script":" ","name":"Inspect cwd","timeout":0}""",
            """{"script":false,"name":"Inspect cwd","timeout":0}""",
            """{"script":"pwd","name":" ","timeout":0}""", """{"script":"pwd","name":"a\u2028b","timeout":0}""",
            """{"script":"pwd","name":123,"timeout":0}""",
            """{$base,"timeout":-1}""", """{$base,"timeout":"1"}""", """{$base,"timeout":1.0}""",
            """{$base,"timeout":1e0}""", """{$base,"timeout":true}""",
            """{$valid,"notify_on_exit":"false"}""", """{$valid,"notify_on_exit":null}""",
            """{$valid,"max_output_tokens":"50"}""", """{$valid,"max_output_tokens":0}""", """{$valid,"max_output_tokens":null}""",
            """{$valid,"workdir":false}""",
            """{$valid,"interpreter":42}""", """{$valid,"yield_time_ms":10}""", """{$valid,"extra":true}""",
        )) {
            assertInvalidArguments(SpawnTerminalTools.Name, args)
        }
        assertInvalidArguments("spawn_terminal", """{"cmd":"pwd","name":"Inspect cwd","timeout":0}""")
        assertInvalidArguments("spawn_terminal", """{"script":"pwd","name":"Inspect cwd","timeout":0}""")
        assertInvalidCall(
            functionCall(SpawnTerminalTools.Name, """{"script":"pwd","name":"Inspect cwd","timeout":0}""")
                .copy(namespace = "external"),
        )
    }

    test("invalid spawn_script call does not prevent sibling valid calls from projecting") {
        val invalid = functionCall(SpawnTerminalTools.Name, """{"cmd":"pwd","name":"Old key","timeout":0}""").copy(callId = "call_old")
        val valid = functionCall(SpawnTerminalTools.Name, """{"script":"pwd","name":"New key","timeout":0}""").copy(callId = "call_new")
        val drafts = listOf(invalid, valid).map { it.toPendingToolDraft() }
        val invalidPending = assertIs<PendingInvalidToolCall>(assertIs<PendingToolDraft.Ready>(drafts[0]).record)
        assertEquals("call_old", invalidPending.callId)
        assertEquals(ItemId, invalidPending.itemId)
        assertEquals(
            PendingInvalidToolInvocation.Function(SpawnTerminalTools.Name, null, invalid.arguments),
            invalidPending.invocation,
        )
        assertEquals(
            PendingToolDraft.Ready(
                PendingSpawnTerminal(
                    "call_new",
                    ItemId,
                    SpawnTerminalArguments(cmd = "pwd", name = "New key", timeout = 0),
                ),
            ),
            drafts[1],
        )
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
            ),
            draft.intent.anchor(CallTimestamp),
        )
        val canonicalIds = listOf(
            "terminal:AAAAAAAAAAAAAAAAAAAAAA:exited",
            "agent:42:completed",
            "agent:7:ask:0:3:resolved",
            "agent:7:stopped:2",
        )
        val withIdsCall = functionCall(
            AwaitEventTools.Name,
            """{"message":"Wait for events","timeout":5,"event_ids":["terminal:AAAAAAAAAAAAAAAAAAAAAA:exited","agent:42:completed","agent:7:ask:0:3:resolved","agent:7:stopped:2"]}""",
        )
        val withIdsDraft = assertIs<PendingToolDraft.Await>(withIdsCall.toPendingToolDraft())
        assertEquals(
            PendingAwaitIntent(
                withIdsCall.callId,
                ItemId,
                AwaitEventArguments("Wait for events", 5, eventIds = canonicalIds),
            ),
            withIdsDraft.intent,
        )
        val mixedIdsCall = functionCall(
            AwaitEventTools.Name,
            """{"message":"Wait for events","timeout":5,"event_ids":["script:12:7:exited","agent:42:completed","script:cli:9:exited","script:AAAAAAAAAAAAAAAAAAAAAA:exited"]}""",
        )
        val mixedIdsDraft = assertIs<PendingToolDraft.Await>(mixedIdsCall.toPendingToolDraft())
        assertEquals(
            PendingAwaitIntent(
                mixedIdsCall.callId,
                ItemId,
                AwaitEventArguments(
                    "Wait for events",
                    5,
                    eventIds = listOf(
                        "terminal:12:7:exited",
                        "agent:42:completed",
                        "terminal:cli:9:exited",
                        "terminal:AAAAAAAAAAAAAAAAAAAAAA:exited",
                    ),
                ),
            ),
            mixedIdsDraft.intent,
        )
        val message = """"message":"Wait for work""""
        for (args in listOf(
            "[]", "{}", "{$message}", """{"timeout":3}""",
            """{$message,"event_ids":["agent:1:completed"]}""",
            """{"name":"Wait for work","events":[{"type":"user_message"}]}""",
            """{$message,"timeout":3,"events":[]}""", """{$message,"timeout":3,"other":false}""",
            """{$message,"timeout":0}""", """{$message,"timeout":-1}""", """{$message,"timeout":"3"}""",
            """{$message,"timeout":3.0}""", """{$message,"timeout":3e0}""", """{$message,"timeout":null}""",
            """{"message":" ","timeout":3}""", """{"message":"line\u2029break","timeout":3}""",
            """{"message":42,"timeout":3}""",
            """{$message,"timeout":3,"event_ids":["agent:42:done"]}""",
            """{$message,"timeout":3,"event_ids":["agent:0:stopped:0"]}""",
            """{$message,"timeout":3,"event_ids":["terminal:bad ref:exited"]}""",
            """{$message,"timeout":3,"event_ids":["script:bad ref:exited"]}""",
            """{$message,"timeout":3,"event_ids":["script:12:7:exited:extra"]}""",
            """{$message,"timeout":3,"event_ids":["script:12:7:exited","terminal:12:7:exited"]}""",
            """{$message,"timeout":3,"event_ids":["terminal:12:7:exited","script:12:7:exited"]}""",
            """{$message,"timeout":3,"event_ids":["agent:1:completed","agent:42:done"]}""",
        )) {
            assertInvalidArguments(AwaitEventTools.Name, args)
        }
    }

    test("projects read_media and apply_patch, and rejects retired or unknown namespaced calls") {
        assertInvalidCall(functionCall("update_plan", """{"plan":[]}"""))

        val readMedia = ReadMediaToolArguments(path = "diagram.png", detail = MediaDetail.Original)
        val readCall = functionCall(ReadMediaTools.Name, OpenAiJsonCodec.encodeToString(ReadMediaToolArguments.serializer(), readMedia))
        assertEquals(PendingToolDraft.Ready(PendingReadMedia(readCall.callId, ItemId, readMedia)), readCall.toPendingToolDraft())

        val searchArguments = buildJsonObject { put("query", "connected drive tools"); put("limit", 3) }
        val searchCall = ResponseItem.ClientToolSearchCall(id = ItemId, callId = "call_search", arguments = searchArguments)
        val search = assertIs<PendingInvalidToolCall>(assertIs<PendingToolDraft.Ready>(searchCall.toPendingToolDraft()).record)
        assertEquals(searchCall.callId, search.callId)
        assertEquals(ItemId, search.itemId)
        val invocation = assertIs<PendingInvalidToolInvocation.Function>(search.invocation)
        assertEquals("tool_search", invocation.name)
        assertEquals(null, invocation.namespace)
        assertEquals(searchArguments, OpenAiJsonCodec.parseToJsonElement(invocation.arguments))

        val patchText = "*** Begin Patch\n*** Delete File: obsolete.txt\n*** End Patch"
        val patchCall = ResponseItem.CustomToolCall(id = ItemId, callId = "call_patch", name = ApplyPatchTools.Name, input = patchText)
        val patch = assertIs<PendingPatch>(assertIs<PendingToolDraft.Ready>(patchCall.toPendingToolDraft()).record)
        assertEquals(patchCall.callId, patch.callId)
        assertEquals(ItemId, patch.itemId)
        assertEquals(DeleteFileHunk("obsolete.txt"), patch.diff.hunks.single())

        val namespaced = functionCall("search", """{"query":"design context"}""").copy(namespace = "google_drive")
        assertInvalidCall(namespaced)
    }
}

private fun functionCall(name: String, arguments: String) =
    ResponseItem.FunctionCall(id = ItemId, callId = "call_$name", name = name, arguments = arguments)

private fun assertInvalidArguments(name: String, arguments: String) = assertInvalidCall(functionCall(name, arguments))

private fun assertInvalidCall(call: ResponseItem.FunctionCall) {
    val ready = assertIs<PendingToolDraft.Ready>(call.toPendingToolDraft(), call.arguments)
    val pending = assertIs<PendingInvalidToolCall>(ready.record, call.arguments)
    assertEquals(call.callId, pending.callId)
    assertEquals(ItemId, pending.itemId)
    assertEquals(PendingInvalidToolInvocation.Function(call.name, call.namespace, call.arguments), pending.invocation)
}
