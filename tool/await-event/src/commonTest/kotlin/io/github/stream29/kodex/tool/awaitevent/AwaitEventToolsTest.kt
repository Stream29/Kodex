package io.github.stream29.kodex.tool.awaitevent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private fun decodeAwaitEventsRequest(input: String): AwaitEventsRequest =
    Json.decodeFromString(AwaitEventsRequest.serializer(), input)

val awaitEventToolsTest by testSuite {
    test("serialized await_event schema requires a nonempty array of closed tagged variants") {
        val spec = AwaitEventTools.spec
        assertEquals("await_event", AwaitEventTools.Name)
        assertEquals(AwaitEventTools.Name, spec.name)
        assertEquals(AwaitEventTools.Description, spec.description)
        assertFalse(spec.strict)
        val schema = Json.encodeToJsonElement(ObjectPropertyDefinition.serializer(), spec.parameters).jsonObject
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        assertEquals(setOf(JsonPrimitive("name"), JsonPrimitive("events")), assertIs<JsonArray>(schema["required"]).toSet())
        val properties = schema.getValue("properties").jsonObject
        assertEquals(JsonPrimitive("string"), properties.getValue("name").jsonObject["type"])
        val events = properties.getValue("events").jsonObject
        assertEquals(JsonPrimitive(1), events["minItems"])
        assertEquals(JsonPrimitive(true), events["uniqueItems"])
        val branches = assertIs<JsonArray>(events.getValue("items").jsonObject.getValue("oneOf"))
        val fieldsByType = branches.associate { branch ->
            val obj = assertIs<JsonObject>(branch)
            assertEquals(JsonPrimitive(false), obj["additionalProperties"])
            val fields = obj.getValue("properties").jsonObject
            val type = assertIs<JsonPrimitive>(
                assertIs<JsonArray>(fields.getValue("type").jsonObject.getValue("enum")).single(),
            ).content
            val required = fields.keys - setOf("expected_cache_nonce")
            assertEquals(required.map(::JsonPrimitive).toSet(), assertIs<JsonArray>(obj["required"]).toSet())
            type to (fields.keys - "type")
        }
        assertEquals(
            mapOf(
                "user_message" to emptySet(),
                "ask_user_answered" to emptySet(),
                "schedule_triggered" to emptySet(),
                "terminal_exited" to setOf("terminal_id"),
                "agent_stopped" to setOf("agent_id", "expected_cache_nonce"),
                "timeout" to setOf("duration_ms"),
            ),
            fieldsByType,
        )
    }

    test("all model await branches round trip with distinct targets and a single timeout") {
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val otherTerminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ")
        val inputs = AwaitEventArguments(listOf(
            AwaitEventInput.UserMessage,
            AwaitEventInput.AskUserAnswered,
            AwaitEventInput.ScheduleTriggered,
            AwaitEventInput.TerminalExited(terminal),
            AwaitEventInput.AgentStopped(0, 9L),
            AwaitEventInput.TerminalExited(otherTerminal),
            AwaitEventInput.AgentStopped(1, 9L),
            AwaitEventInput.Timeout(250),
        ), name = "等待后台任务 🧪")
        val encoded = OpenAiJsonCodec.encodeToString(AwaitEventArguments.serializer(), inputs)
        assertEquals(inputs, decodeAwaitEventArguments(encoded))
        assertEquals(setOf(terminal, otherTerminal), inputs.terminalIds)
        val started = Instant.parse("2026-11-18T00:00:00.001Z")
        assertEquals(started + 250.milliseconds, inputs.timeoutAt(started))
        assertNull(AwaitEventArguments(listOf(AwaitEventInput.UserMessage), name = "Wait for input").timeoutAt(started))
        assertFailsWith<IllegalArgumentException> {
            inputs.timeoutAt(Instant.fromEpochSeconds(Long.MAX_VALUE) - 1.milliseconds)
        }
    }

    test("historical model arguments preserve duplicates and the shortest timeout") {
        val input = """
            {"name":"Wait for work","events":[
                {"type":"user_message"},{"type":"user_message"},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"agent_stopped","agent_id":3,"expected_cache_nonce":1},
                {"type":"agent_stopped","agent_id":3,"expected_cache_nonce":2},
                {"type":"timeout","duration_ms":5000},{"type":"timeout","duration_ms":250}
            ]}
        """.trimIndent()
        val args = OpenAiJsonCodec.decodeFromString(AwaitEventArguments.serializer(), input)
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        assertEquals(listOf(
            AwaitEventInput.UserMessage, AwaitEventInput.UserMessage,
            AwaitEventInput.TerminalExited(terminal), AwaitEventInput.TerminalExited(terminal),
            AwaitEventInput.AgentStopped(3, 1), AwaitEventInput.AgentStopped(3, 2),
            AwaitEventInput.Timeout(5000), AwaitEventInput.Timeout(250),
        ), args.events)
        val started = Instant.parse("2026-11-18T00:00:00.001Z")
        assertEquals(started + 250.milliseconds, args.timeoutAt(started))
    }

    test("new model arguments reject every duplicate semantic key") {
        val terminal = """{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"}"""
        val stop = """{"type":"agent_stopped","agent_id":4,"expected_cache_nonce":1}"""
        val timeout = """{"type":"timeout","duration_ms":10}"""
        val cases = listOf("user_message", "ask_user_answered", "schedule_triggered").map { type ->
            val event = """{"type":"$type"}"""
            "$event,$event" to "Duplicate `$type` event in `events`."
        } + listOf(
            "$terminal,$terminal" to "Duplicate `terminal_exited` event for terminal `AAAAAAAAAAAAAAAAAAAAAA`",
            "$stop,$stop" to "Duplicate `agent_stopped` event for agent 4",
            "$stop,${stop.replace("nonce\":1", "nonce\":2")}" to "Duplicate `agent_stopped` event for agent 4",
            "$timeout,$timeout" to "Duplicate `timeout` event",
            "$timeout,${timeout.replace("10", "20")}" to "specify at most one timeout",
        )
        for ((events, diagnostic) in cases) {
            val failure = assertFailsWith<IllegalArgumentException> {
                decodeAwaitEventArguments("""{"name":"Wait for work","events":[$events]}""")
            }
            assertContains(failure.message.orEmpty(), diagnostic)
        }
    }

    test("strict model input rejects legacy, empty or malformed variants") {
        for (input in listOf(
            "",
            ""","terminals":[11]""",
            ""","events":[]""",
            ""","events":null""",
            ""","events":[{"type":"schedule_triggered"}],"terminals":[]""",
            ""","events":[{"type":"schedule_triggered","id":2}]""",
            ""","events":[{}]""",
            ""","events":[{"type":"unknown"}]""",
            ""","events":[{"type":"terminal_exited"}]""",
            ""","events":[{"type":"terminal_exited","session_id":true}]""",
            ""","events":[{"type":"terminal_exited","session_id":"11"}]""",
            ""","events":[{"type":"terminal_exited","session_id":11}]""",
            ""","events":[{"type":"terminal_exited","session_id":2147483648}]""",
            ""","events":[{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAB"}]""",
            ""","events":[{"type":"timeout","duration_ms":0}]""",
            ""","events":[{"type":"timeout","duration_ms":-1}]""",
            ""","events":[{"type":"timeout","duration_ms":0.01}]""",
            ""","events":[{"type":"timeout","duration_ms":9223372036854775807}]""",
        )) {
            assertFailsWith<IllegalArgumentException>(input) {
                decodeAwaitEventArguments("""{"name":"Wait for input"$input}""")
            }
        }
    }

    test("CLI wait supports all three targets, distinct ask IDs, and an optional timeout") {
        val request = decodeAwaitEventsRequest("""
            {"events":[
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"agent_stopped","agent_id":0,"expected_cache_nonce":9007199254740997},
                {"type":"ask_user_answered","agent_id":3,"ask_id":0},
                {"type":"ask_user_answered","agent_id":3,"ask_id":1},
                {"type":"ask_user_answered","agent_id":4,"ask_id":1}
            ]}
        """.trimIndent())
        assertEquals(listOf(
            CliAwaitEventInput.TerminalExited(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")),
            CliAwaitEventInput.AgentStopped(0, 9007199254740997),
            CliAwaitEventInput.AskUserAnswered(3, 0),
            CliAwaitEventInput.AskUserAnswered(3, 1),
            CliAwaitEventInput.AskUserAnswered(4, 1),
        ), request.events)
        assertNull(request.timeoutDelay)
        val finite = request.copy(events = request.events + CliAwaitEventInput.Timeout(960_000))
        assertEquals(960_000.milliseconds, finite.timeoutDelay)
        assertEquals(finite, decodeAwaitEventsRequest(Json.encodeToString(AwaitEventsRequest.serializer(), finite)))
    }

    test("CLI JSON and direct request construction reject every duplicate semantic key") {
        val terminal = CliAwaitEventInput.TerminalExited(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"))
        val stop = CliAwaitEventInput.AgentStopped(3, 1)
        val ask = CliAwaitEventInput.AskUserAnswered(3, 2)
        val timeout = CliAwaitEventInput.Timeout(10)
        for ((events, diagnostic) in listOf(
            listOf(terminal, terminal) to "Duplicate `terminal_exited` event for terminal `AAAAAAAAAAAAAAAAAAAAAA`",
            listOf(stop, stop.copy(expectedCacheNonce = 9)) to "Duplicate `agent_stopped` event for agent 3",
            listOf(ask, ask) to "Duplicate `ask_user_answered` event for agent 3 ask 2",
            listOf(timeout, timeout.copy(durationMillis = 20)) to "Duplicate `timeout` event",
        )) {
            val wire = """{"events":${Json.encodeToString<List<CliAwaitEventInput>>(events)}}"""
            val decoded = assertFailsWith<IllegalArgumentException> { decodeAwaitEventsRequest(wire) }
            val constructed = assertFailsWith<IllegalArgumentException> { AwaitEventsRequest(events) }
            assertContains(decoded.message.orEmpty(), diagnostic)
            assertEquals(decoded.message, constructed.message)
        }
    }

    test("CLI wait rejects wrong root and event shapes, unknown fields and noninteger timeouts") {
        for (input in listOf(
            "[]", "{}", """{"events":[]}""", """{"events":null}""",
            """{"events":[false]}""", """{"events":[{"type":7}]}""",
            """{"events":[{"type":"user_message"}]}""",
            """{"events":[{"type":"timeout","duration_ms":1}],"name":"wait"}""",
            """{"events":[{"type":"timeout","duration_ms":1,"wrong":2}]}""",
            """{"events":[{"type":"terminal_exited","session_id":7}]}""",
            """{"events":[{"type":"terminal_exited","terminal_id":7}]}""",
            """{"events":[{"type":"acp_session_stopped","acp_session_id":1}]}""",
            """{"events":[{"type":"agent_stopped","agent_id":-1}]}""",
            """{"events":[{"type":"agent_stopped","agent_id":0,"expected_cache_nonce":"1"}]}""",
            """{"events":[{"type":"ask_user_answered","agent_id":1}]}""",
            """{"events":[{"type":"ask_user_answered","agent_id":1,"ask_id":1.0}]}""",
        ) + listOf(
            "0", "-1", "1.0", "1e1", "01", "\"1\"", "null", "true", "9223372036854775807", "9223372036854775808",
        ).map { """{"events":[{"type":"timeout","duration_ms":$it}]}""" }) {
            assertFailsWith<IllegalArgumentException>(input) { decodeAwaitEventsRequest(input) }
        }
    }

    test("new await arguments reject missing, non-string and non-single-line names") {
        val common = """"events":[{"type":"user_message"}]"""
        for (literal in listOf(null, "null", "123", "false", "{}", "[]", "\"\"")) {
            val field = literal?.let { ""","name":$it""" }.orEmpty()
            val rejected = assertFailsWith<IllegalArgumentException> { decodeAwaitEventArguments("{$common$field}") }
            assertEquals("`name` must be nonblank, single-line text.", rejected.message)
        }
        for (invalid in listOf("", " \u3000 ", "one\ttwo", "one\ntwo", "one\u0085two", "one\u2028two", "one\u2029two")) {
            assertFailsWith<IllegalArgumentException> { AwaitEventArguments(listOf(AwaitEventInput.UserMessage), invalid) }
            assertFailsWith<IllegalArgumentException> { decodeAwaitEventArguments("""{$common,"name":${JsonPrimitive(invalid)}}""") }
        }
        assertEquals(" 等待输入 🧪 ", decodeAwaitEventArguments("""{$common,"name":" 等待输入 🧪 "}""").name)
    }

    test("AwaitEventOutput round-trips instant timestamp through JSON") {
        val instant = Instant.fromEpochMilliseconds(1_762_000_123_456L)
        val output = AwaitEventOutput(timestamp = instant)
        val encoded = OpenAiJsonCodec.encodeToString(AwaitEventOutput.serializer(), output)
        assertEquals(output, OpenAiJsonCodec.decodeFromString(AwaitEventOutput.serializer(), encoded))
    }
}
