package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val Command = "printf ok"
private const val Intent = "Check terminal output"
private const val TerminalId = "AAAAAAAAAAAAAAAAAAAAAA"

/** Overrides are raw JSON values; a Kotlin null removes the member rather than sending JSON null. */
private fun spawnCallJson(vararg overrides: Pair<String, String?>): String =
    (mapOf("cmd" to "\"$Command\"", "name" to "\"$Intent\"", "timeout" to "0") + overrides)
        .entries.mapNotNull { (field, value) -> value?.let { "\"$field\":$it" } }
        .joinToString(prefix = "{", postfix = "}")

private val jsonWithDefaults = Json { encodeDefaults = true }

val spawnTerminalContractTest by testSuite {
    test("constructor defaults to notification with no directory or shell override") {
        val arguments = SpawnTerminalArguments(cmd = Command, name = Intent, timeout = 0L)

        assertEquals(Command, arguments.cmd)
        assertEquals(Intent, arguments.name)
        assertEquals(0L, arguments.timeout)
        assertTrue(arguments.notifyOnExit)
        assertNull(arguments.workdir)
        assertNull(arguments.shell)
        assertEquals(10_000L, arguments.maxOutputTokens)
    }

    test("constructor rejects blank commands and invalid single-line intents") {
        for (cmd in listOf("", " \t\n")) {
            assertFailsWith<IllegalArgumentException>("blank command: ${JsonPrimitive(cmd)}") {
                SpawnTerminalArguments(cmd = cmd, name = Intent, timeout = 0L)
            }
        }
        for (name in listOf("", "  ", "first\nsecond", "first\tsecond", "first\u0085second", "first\u2028second")) {
            assertFailsWith<IllegalArgumentException>("invalid intent: ${JsonPrimitive(name)}") {
                SpawnTerminalArguments(cmd = Command, name = name, timeout = 0L)
            }
        }
    }

    test("constructor allows zero wait but requires a positive output budget") {
        val arguments = SpawnTerminalArguments(cmd = Command, name = Intent, timeout = 0L, maxOutputTokens = 1L)
        assertEquals(1L, arguments.maxOutputTokens)
        assertFailsWith<IllegalArgumentException> { arguments.copy(timeout = -1L) }
        for (budget in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException>("output budget: $budget") {
                arguments.copy(maxOutputTokens = budget)
            }
        }
    }

    test("spawn start keeps the terminal reference with or without an immediate result") {
        val terminalId = EnvironmentTerminalRef(TerminalId)
        val result = terminalOutput(terminalId).copy(status = TerminalExecutionStatus.Running)

        val pending = SpawnTerminalStart(terminalId, immediateResult = null)
        assertEquals(terminalId, pending.terminalId)
        assertNull(pending.immediateResult)
        val immediate = pending.copy(immediateResult = result)
        assertEquals(terminalId, immediate.terminalId)
        assertEquals(result, immediate.immediateResult)
    }

    test("model ingress accepts required fields alone and preserves every supplied override") {
        val defaultArguments = SpawnTerminalArguments(cmd = Command, name = Intent, timeout = 0L)
        assertEquals(defaultArguments, decodeSpawnTerminalArguments(spawnCallJson()))
        assertEquals(defaultArguments, decodeSpawnTerminalArguments(spawnCallJson("workdir" to "null", "shell" to "null")))
        val json = spawnCallJson(
            "timeout" to "2147483648",
            "notify_on_exit" to "false",
            "workdir" to "\"relative/path\"",
            "shell" to "\"bash\"",
            "max_output_tokens" to "1",
        )
        val expected = SpawnTerminalArguments(
            cmd = Command,
            name = Intent,
            timeout = 2_147_483_648L,
            notifyOnExit = false,
            workdir = "relative/path",
            shell = "bash",
            maxOutputTokens = 1L,
        )
        assertEquals(expected, decodeSpawnTerminalArguments(json))
        assertEquals(Json.parseToJsonElement(json), Json.encodeToJsonElement(SpawnTerminalArguments.serializer(), expected))
    }

    test("model ingress requires an object with cmd, name, and timeout") {
        for (input in listOf("null", "[]", "\"command\"", "42")) {
            assertFailsWith<IllegalArgumentException>(input) { decodeSpawnTerminalArguments(input) }
        }
        for (field in listOf("cmd", "name", "timeout")) {
            assertFailsWith<IllegalArgumentException>("missing $field") {
                decodeSpawnTerminalArguments(spawnCallJson(field to null))
            }
        }
    }

    test("model ingress rejects unknown fields and legacy millisecond arguments") {
        for ((field, value) in listOf("extra" to "true", "yield_time_ms" to "1000")) {
            assertFailsWith<IllegalArgumentException>(field) {
                decodeSpawnTerminalArguments(spawnCallJson(field to value))
            }
        }
    }

    test("model ingress does not coerce numbers or booleans") {
        for (field in listOf("timeout", "max_output_tokens")) {
            for (value in listOf("\"1\"", "1.0", "1.5", "1e-1", "9223372036854775808", "true", "null")) {
                assertFailsWith<IllegalArgumentException>("$field = $value") {
                    decodeSpawnTerminalArguments(spawnCallJson(field to value))
                }
            }
        }
        for (value in listOf("\"true\"", "\"false\"", "1", "null")) {
            assertFailsWith<IllegalArgumentException>("notify_on_exit = $value") {
                decodeSpawnTerminalArguments(spawnCallJson("notify_on_exit" to value))
            }
        }
    }

    test("model ingress requires strings for supplied text values") {
        for (field in listOf("cmd", "name", "workdir", "shell")) {
            for (value in listOf("123", "true", "[]", "{}")) {
                assertFailsWith<IllegalArgumentException>("$field = $value") {
                    decodeSpawnTerminalArguments(spawnCallJson(field to value))
                }
            }
        }
        for (field in listOf("cmd", "name")) {
            assertFailsWith<IllegalArgumentException>("$field = null") {
                decodeSpawnTerminalArguments(spawnCallJson(field to "null"))
            }
        }
        val customCatalogShell = decodeSpawnTerminalArguments(spawnCallJson("shell" to "\"conda-ml\""))
        assertEquals("conda-ml", customCatalogShell.shell)
    }

    test("model ingress applies constructor validation to correctly typed values") {
        val invalid = listOf(
            "cmd" to "\" \"",
            "name" to "\"first\\nsecond\"",
            "timeout" to "-1",
            "max_output_tokens" to "0",
            "max_output_tokens" to "-1",
        )
        for ((field, value) in invalid) {
            assertFailsWith<IllegalArgumentException>("$field = $value") {
                decodeSpawnTerminalArguments(spawnCallJson(field to value))
            }
        }
    }

    test("new result JSON round trips every status and only emits timed_out when true") {
        val base = terminalOutput(EnvironmentTerminalRef(TerminalId)).copy(
            exitedEventId = "terminal:$TerminalId:exited",
        )
        val fixtures = listOf(
            base.copy(status = TerminalExecutionStatus.Running, timedOut = true) to
                "\"status\":\"running\",\"timed_out\":true",
            base.copy(status = TerminalExecutionStatus.Exited, exitCode = 7) to
                "\"status\":\"exited\",\"exit_code\":7",
            base.copy(status = TerminalExecutionStatus.Disconnected) to
                "\"status\":\"disconnected\"",
        )
        for ((result, statusFields) in fixtures) {
            val wire = Json.parseToJsonElement(
                """{"chunk_id":"first","wall_time_seconds":0.25,"original_token_count":1,"output":"ok",
                    "terminal_id":"$TerminalId",$statusFields,"exited_event_id":"terminal:$TerminalId:exited"}""",
            ).jsonObject
            assertEquals(result, Json.decodeFromJsonElement(SpawnTerminalOutput.serializer(), wire))
            assertEquals(wire, Json.encodeToJsonElement(SpawnTerminalOutput.serializer(), result))
            val wireWithDefaults = if ("exit_code" in wire) wire else JsonObject(wire + ("exit_code" to JsonNull))
            val encodedWithDefaults = jsonWithDefaults.encodeToJsonElement(SpawnTerminalOutput.serializer(), result)
            assertEquals(wireWithDefaults, encodedWithDefaults)
            assertEquals(
                result,
                jsonWithDefaults.decodeFromJsonElement(SpawnTerminalOutput.serializer(), encodedWithDefaults),
            )
        }
    }

    test("legacy result JSON keeps status and timed_out absent even with encodeDefaults enabled") {
        val legacyExit = Json.parseToJsonElement(
            """{"chunk_id":"first","wall_time_seconds":0.25,"original_token_count":1,"output":"ok",
                "exit_code":7,"session_id":17}""",
        ).jsonObject
        val result = Json.decodeFromJsonElement(SpawnTerminalOutput.serializer(), legacyExit)
        assertEquals(terminalOutput(terminalId = null).copy(exitCode = 7), result)
        val legacyFields = legacyExit - "session_id"
        assertEquals(JsonObject(legacyFields), Json.encodeToJsonElement(SpawnTerminalOutput.serializer(), result))
        assertEquals(
            JsonObject(legacyFields + ("terminal_id" to JsonNull)),
            jsonWithDefaults.encodeToJsonElement(SpawnTerminalOutput.serializer(), result),
        )

        val legacyRunning = JsonObject((legacyFields - "exit_code") + ("terminal_id" to JsonPrimitive(TerminalId)))
        val running = Json.decodeFromJsonElement(SpawnTerminalOutput.serializer(), legacyRunning)
        assertEquals(terminalOutput(EnvironmentTerminalRef(TerminalId)), running)
        assertEquals(legacyRunning, Json.encodeToJsonElement(SpawnTerminalOutput.serializer(), running))
        assertEquals(
            JsonObject(legacyRunning + ("exit_code" to JsonNull)),
            jsonWithDefaults.encodeToJsonElement(SpawnTerminalOutput.serializer(), running),
        )
    }

    test("schema is a closed object with exactly seven fields and integer minima") {
        val schema = Json.encodeToJsonElement(ObjectPropertyDefinition.serializer(), SpawnTerminalParametersSchema).jsonObject
        assertEquals(JsonPrimitive("object"), schema["type"])
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        val required = assertIs<JsonArray>(schema["required"])
        assertEquals(
            setOf(JsonPrimitive("cmd"), JsonPrimitive("name"), JsonPrimitive("timeout")),
            required.toSet(),
        )
        assertEquals(3, required.size)
        val properties = schema.getValue("properties").jsonObject
        assertEquals(
            mapOf(
                "cmd" to JsonPrimitive("string"),
                "name" to JsonPrimitive("string"),
                "timeout" to JsonPrimitive("integer"),
                "notify_on_exit" to JsonPrimitive("boolean"),
                "workdir" to JsonPrimitive("string"),
                "shell" to JsonPrimitive("string"),
                "max_output_tokens" to JsonPrimitive("integer"),
            ),
            properties.mapValues { (_, field) -> assertIs<JsonPrimitive>(field.jsonObject["type"]) },
        )
        for ((field, value) in mapOf("timeout" to 0.0, "max_output_tokens" to 1.0)) {
            val minimum = assertIs<JsonPrimitive>(properties.getValue(field).jsonObject["minimum"], field)
            assertFalse(minimum.isString, field)
            assertEquals(value, minimum.double, field)
        }
    }

    test("spawn_terminal spec binds the schema and explains waiting and daemon usage") {
        val spec = SpawnTerminalTools.spec
        assertEquals("spawn_terminal", SpawnTerminalTools.Name)
        assertEquals(SpawnTerminalTools.Name, spec.name)
        assertEquals(SpawnTerminalParametersSchema, spec.parameters)
        assertFalse(spec.strict)
        assertContains(spec.description, "assigns a terminal_id")
        assertContains(spec.description, "Python source directly for `python`")
        assertContains(spec.description, "registered/derived shell")
        assertContains(spec.description, "awaits completion, interruption, or the timeout in seconds")
        assertContains(spec.description, "snapshot without stopping the process")
        assertContains(spec.description, "timeout = 0 and notify_on_exit = false")

        val properties = Json.encodeToJsonElement(ObjectPropertyDefinition.serializer(), SpawnTerminalParametersSchema)
            .jsonObject.getValue("properties").jsonObject
        val cmdDescription = assertIs<JsonPrimitive>(properties.getValue("cmd").jsonObject["description"]).content
        val shellDescription = assertIs<JsonPrimitive>(properties.getValue("shell").jsonObject["description"]).content
        assertContains(cmdDescription, "interpreted directly by the selected `shell`")
        assertContains(cmdDescription, "Python source directly")
        assertContains(shellDescription, "<shells>")
        assertContains(shellDescription, "kodex shell list")
        assertContains(shellDescription, "derived or non-POSIX shells")
    }
}

private fun terminalOutput(terminalId: EnvironmentTerminalRef?): SpawnTerminalOutput =
    SpawnTerminalOutput(
        chunkId = "first",
        wallTimeSeconds = 0.25,
        originalTokenCount = 1L,
        output = "ok",
        terminalId = terminalId,
    )
