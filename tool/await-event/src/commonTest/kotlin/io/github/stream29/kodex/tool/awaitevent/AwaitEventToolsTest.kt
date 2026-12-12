package io.github.stream29.kodex.tool.awaitevent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private fun decodeAwaitEventsRequest(input: String): AwaitEventsRequest =
    Json.decodeFromString(AwaitEventsRequest.serializer(), input)

val awaitEventToolsTest by testSuite {
    test("serialized await_event schema requires only a message and an integer timeout in seconds") {
        val spec = AwaitEventTools.spec
        assertEquals("await_event", AwaitEventTools.Name)
        assertEquals(AwaitEventTools.Name, spec.name)
        assertEquals(AwaitEventTools.Description, spec.description)
        assertContains(AwaitEventTools.Description, "mailbox")
        assertContains(AwaitEventTools.Description, "end your response without calling `await_event`")
        assertFalse(spec.strict)
        val schema = Json.encodeToJsonElement(ObjectPropertyDefinition.serializer(), spec.parameters).jsonObject
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        assertEquals(setOf(JsonPrimitive("message"), JsonPrimitive("timeout")), assertIs<JsonArray>(schema["required"]).toSet())
        val properties = schema.getValue("properties").jsonObject
        assertEquals(setOf("message", "timeout"), properties.keys)
        val message = properties.getValue("message").jsonObject
        assertEquals(JsonPrimitive("string"), message["type"])
        assertContains(assertIs<JsonPrimitive>(message["description"]).content, "single-line")
        val timeout = properties.getValue("timeout").jsonObject
        assertEquals(JsonPrimitive("integer"), timeout["type"])
        assertEquals(JsonPrimitive(1.0), timeout["minimum"])
        assertContains(assertIs<JsonPrimitive>(timeout["description"]).content, "seconds")
    }

    test("new arguments encode only message and numeric timeout even when defaults are enabled") {
        val serializer = AwaitEventArguments.serializer()
        for (seconds in listOf(1L, 4_294_967_297L)) {
            val args = AwaitEventArguments(message = " 等待后台任务 🧪 ", timeoutSeconds = seconds)
            val input = """{"message":" 等待后台任务 🧪 ","timeout":$seconds}"""
            assertEquals(input, Json.encodeToString(serializer, args))
            assertEquals(input, OpenAiJsonCodec.encodeToString(serializer, args))
            assertEquals(args, decodeAwaitEventArguments(input))
            assertEquals(args, OpenAiJsonCodec.decodeFromString(serializer, input))
            assertEquals(args.message, args.displayMessage)
            assertEquals(args.message, args.name)
            assertEquals(seconds.seconds, args.timeoutDelay)
            val started = Instant.parse("2026-11-18T00:00:00.001Z")
            assertEquals(started + seconds.seconds, args.timeoutAt(started))
        }
    }

    test("deadline rejects Instant overflow but accepts the exact boundary") {
        val args = AwaitEventArguments(message = "Wait for work", timeoutSeconds = 1)
        val latest = Instant.fromEpochSeconds(Long.MAX_VALUE)
        assertEquals(latest, args.timeoutAt(latest - 1.seconds))
        assertFailsWith<IllegalArgumentException> {
            args.timeoutAt(latest - 1.milliseconds)
        }
    }

    test("historical model arguments preserve duplicates and the shortest timeout") {
        val input = """
            {"name":"Wait for work","events":[
                {"type":"user_message"},{"type":"user_message"},
                {"type":"schedule_triggered"},{"type":"ask_user_answered"},
                {"type":"terminal_exited","session_id":7},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"agent_stopped","agent_id":3,"expected_cache_nonce":1},
                {"type":"agent_stopped","agent_id":3,"expected_cache_nonce":2},
                {"type":"timeout","duration_ms":5000},{"type":"timeout","duration_ms":250}
            ]}
        """.trimIndent()
        val serializer = AwaitEventArguments.serializer()
        val args = OpenAiJsonCodec.decodeFromString(serializer, input)
        assertEquals(args, Json.decodeFromString(serializer, input))
        assertEquals("Wait for work", args.message)
        assertEquals(args.message, args.displayMessage)
        assertNull(args.timeoutSeconds)
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        assertEquals(listOf(
            AwaitEventInput.UserMessage, AwaitEventInput.UserMessage,
            AwaitEventInput.ScheduleTriggered, AwaitEventInput.AskUserAnswered,
            AwaitEventInput.TerminalExited(7),
            AwaitEventInput.TerminalExited(terminal), AwaitEventInput.TerminalExited(terminal),
            AwaitEventInput.AgentStopped(3, 1), AwaitEventInput.AgentStopped(3, 2),
            AwaitEventInput.Timeout(5000), AwaitEventInput.Timeout(250),
        ), args.events)
        assertEquals(setOf(terminal), args.terminalIds)
        assertEquals(250.milliseconds, args.timeoutDelay)
        val started = Instant.parse("2026-11-18T00:00:00.001Z")
        assertEquals(started + 250.milliseconds, args.timeoutAt(started))
        assertEquals(args, OpenAiJsonCodec.decodeFromString(serializer, OpenAiJsonCodec.encodeToString(serializer, args)))
    }

    test("historical arguments with no timeout event have no deadline") {
        val input = """{"events":[{"type":"user_message"}],"name":"Wait for input"}"""
        val args = Json.decodeFromString(AwaitEventArguments.serializer(), input)
        assertEquals(AwaitEventArguments(listOf(AwaitEventInput.UserMessage), name = "Wait for input"), args)
        assertNull(args.timeoutSeconds)
        assertNull(args.timeoutDelay)
        assertNull(args.timeoutAt(Instant.fromEpochMilliseconds(0)))
    }

    test("strict model input rejects non-objects, missing keys, legacy keys, and unknown keys") {
        for (input in listOf(
            "", "null", "[]", "true", "\"wait\"", "{}",
            """{"message":"Wait for input"}""",
            """{"timeout":1}""",
            """{"events":[{"type":"user_message"}],"name":"Wait for input"}""",
            """{"name":"Wait for input","timeout":1}""",
            """{"message":"Wait for input","timeout":1,"name":"Wait for input"}""",
            """{"message":"Wait for input","timeout":1,"events":[]}""",
            """{"message":"Wait for input","timeout":1,"other":null}""",
            """{"message":"Wait for input","timeout":1,}""",
        )) {
            assertFailsWith<IllegalArgumentException>(input) { decodeAwaitEventArguments(input) }
        }
        assertFailsWith<IllegalArgumentException> { AwaitEventArguments(message = "Wait for input") }
    }

    test("new timeouts must be unquoted, positive, representable JSON integers") {
        for (literal in listOf(
            "\"1\"", "1.0", "1.5", "1e1", "01", "+1", "0", "-1", "true", "null", "[]", "{}",
            "9223372036854775807", "9223372036854775808",
        )) {
            val input = """{"message":"Wait for input","timeout":$literal}"""
            assertFailsWith<IllegalArgumentException>(input) { decodeAwaitEventArguments(input) }
        }
        for (seconds in listOf(0L, -1L, Long.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { AwaitEventArguments("Wait for work", seconds) }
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

    test("new await arguments reject non-string, blank, and non-single-line messages") {
        for (literal in listOf("null", "123", "false", "{}", "[]", "\"\"")) {
            val input = """{"message":$literal,"timeout":1}"""
            val rejected = assertFailsWith<IllegalArgumentException> { decodeAwaitEventArguments(input) }
            assertEquals("`message` must be nonblank, single-line text.", rejected.message)
        }
        for (invalid in listOf("", " \u3000 ", "one\ttwo", "one\ntwo", "one\rtwo", "one\u0085two", "one\u2028two", "one\u2029two")) {
            assertFailsWith<IllegalArgumentException> { AwaitEventArguments(invalid, 1) }
            assertFailsWith<IllegalArgumentException> {
                decodeAwaitEventArguments("""{"message":${JsonPrimitive(invalid)},"timeout":1}""")
            }
        }
    }

    test("new outputs round-trip with only the timestamp and true timed_out") {
        val timestamp = Instant.parse("2026-11-18T00:00:00.001Z")
        val serializer = AwaitEventOutput.serializer()
        for (timedOut in listOf(false, true)) {
            val output = AwaitEventOutput(timestamp, timedOut = timedOut)
            val expected = if (timedOut) {
                """{"timestamp":"$timestamp","timed_out":true}"""
            } else {
                """{"timestamp":"$timestamp"}"""
            }
            assertEquals(expected, OpenAiJsonCodec.encodeToString(serializer, output))
            assertEquals(output, OpenAiJsonCodec.decodeFromString(serializer, expected))
        }
    }

    test("historical output keeps triggers and defaults timed_out to false") {
        val input = """
            {"timestamp":"2026-11-18T00:00:00.001Z","triggered":[
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA","status":"exited","exit_code":0},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAQ","status":"disconnected","exit_code":null},
                {"type":"agent_stopped","agent_id":3,"cache_nonce":42}
            ]}
        """.trimIndent()
        val output = OpenAiJsonCodec.decodeFromString(AwaitEventOutput.serializer(), input)
        assertEquals(Instant.parse("2026-11-18T00:00:00.001Z"), output.timestamp)
        assertFalse(output.timedOut)
        assertEquals(
            listOf(
                AwaitEventTrigger.TerminalExited(
                    EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"), AwaitEventTrigger.TerminalExited.Status.Exited, 0,
                ),
                AwaitEventTrigger.TerminalExited(
                    EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ"), AwaitEventTrigger.TerminalExited.Status.Disconnected, null,
                ),
                AwaitEventTrigger.AgentStopped(3, 42),
            ),
            output.triggered,
        )
    }
}
