package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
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

/** Overrides are raw JSON values for the model-facing `spawn_script` key set. */
private fun spawnScriptCallJson(vararg overrides: Pair<String, String?>): String =
    (mapOf("script" to "\"$Command\"", "name" to "\"$Intent\"", "timeout" to "0") + overrides)
        .entries.mapNotNull { (field, value) -> value?.let { "\"$field\":$it" } }
        .joinToString(prefix = "{", postfix = "}")

private val jsonWithDefaults = Json { encodeDefaults = true }

val spawnTerminalContractTest by testSuite {
    test("completed terminal calls are paired Work.CompletedTool rows") {
        val call = StableSpawnTerminal("spawn", arguments = SpawnTerminalArguments(cmd = Command, name = Intent, timeout = 0),
            result = StableSpawnTerminalResult.Failure("not started"))
        assertEquals(CommitType.WorkCompletedTool, call.commitType)
        assertEquals(call, call.commitType.decodePayloadJson(call.encodePayloadJson()))
        assertEquals(2, call.toResponseHistoryItems().size)
    }

    test("constructor defaults to notification with no directory or shell override") {
        val arguments = SpawnTerminalArguments(cmd = Command, name = Intent, timeout = 0L)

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
        assertFailsWith<IllegalArgumentException> { arguments.copy(timeout = -1L) }
        for (budget in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException>("output budget: $budget") {
                arguments.copy(maxOutputTokens = budget)
            }
        }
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
        for ((field, value) in listOf(
            "extra" to "true",
            "yield_time_ms" to "1000",
            "script" to "\"$Command\"",
            "interpreter" to "\"bash\"",
        )) {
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

    test("new result JSON round trips statuses and only emits timed_out when true") {
        val base = terminalOutput(ScriptRunRef(TerminalId)).copy(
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
        assertEquals(terminalOutput(ScriptRunRef(TerminalId)), running)
        assertEquals(legacyRunning, Json.encodeToJsonElement(SpawnTerminalOutput.serializer(), running))
        assertEquals(
            JsonObject(legacyRunning + ("exit_code" to JsonNull)),
            jsonWithDefaults.encodeToJsonElement(SpawnTerminalOutput.serializer(), running),
        )
    }

    test("spawn_script codec round trips new keys with optional interpreter and preserves overrides") {
        val defaultArguments = SpawnTerminalArguments(cmd = Command, name = Intent, timeout = 0L)
        assertEquals(defaultArguments, decodeSpawnScriptArguments(spawnScriptCallJson()))
        assertEquals(
            defaultArguments,
            decodeSpawnScriptArguments(spawnScriptCallJson("workdir" to "null", "interpreter" to "null")),
        )
        assertEquals(
            Json.parseToJsonElement(spawnScriptCallJson()),
            Json.parseToJsonElement(encodeSpawnScriptArguments(defaultArguments)),
        )
        val json = spawnScriptCallJson(
            "timeout" to "2147483648",
            "notify_on_exit" to "false",
            "workdir" to "\"relative/path\"",
            "interpreter" to "\" bash \"",
            "max_output_tokens" to "1",
        )
        val expected = SpawnTerminalArguments(
            cmd = Command,
            name = Intent,
            timeout = 2_147_483_648L,
            notifyOnExit = false,
            workdir = "relative/path",
            shell = " bash ",
            maxOutputTokens = 1L,
        )
        assertEquals(expected, decodeSpawnScriptArguments(json))
        val encoded = encodeSpawnScriptArguments(expected)
        assertEquals(Json.parseToJsonElement(json), Json.parseToJsonElement(encoded))
        assertEquals(expected, decodeSpawnScriptArguments(encoded))
    }

    test("spawn_script codec rejects old keys, mixed keys, unknown keys, missing required fields, and invalid types or values") {
        for (input in listOf(
            "null",
            "[]",
            "\"command\"",
            "42",
            spawnCallJson(),
            spawnCallJson("shell" to "\"bash\""),
            spawnScriptCallJson("script" to null),
            spawnScriptCallJson("name" to null),
            spawnScriptCallJson("timeout" to null),
            spawnScriptCallJson("cmd" to "\"$Command\""),
            spawnScriptCallJson("shell" to "\"bash\""),
            spawnScriptCallJson("interpreter" to "\"zsh\"", "shell" to "\"bash\""),
            spawnScriptCallJson("cmd" to "\"$Command\"", "shell" to "\"bash\""),
            spawnScriptCallJson("extra" to "true"),
            spawnScriptCallJson("yield_time_ms" to "1000"),
            spawnScriptCallJson("script" to "\" \""),
            spawnScriptCallJson("script" to "null"),
            spawnScriptCallJson("name" to "\"first\\nsecond\""),
            spawnScriptCallJson("name" to "null"),
            spawnScriptCallJson("timeout" to "-1"),
            spawnScriptCallJson("max_output_tokens" to "0"),
            spawnScriptCallJson("max_output_tokens" to "-1"),
        )) {
            assertFailsWith<IllegalArgumentException>(input) { decodeSpawnScriptArguments(input) }
        }
        for (field in listOf("timeout", "max_output_tokens")) {
            for (value in listOf("\"1\"", "1.0", "1.5", "1e-1", "9223372036854775808", "true", "null")) {
                assertFailsWith<IllegalArgumentException>("$field = $value") {
                    decodeSpawnScriptArguments(spawnScriptCallJson(field to value))
                }
            }
        }
        for (value in listOf("\"true\"", "\"false\"", "1", "null")) {
            assertFailsWith<IllegalArgumentException>("notify_on_exit = $value") {
                decodeSpawnScriptArguments(spawnScriptCallJson("notify_on_exit" to value))
            }
        }
        for (field in listOf("script", "name", "workdir", "interpreter")) {
            for (value in listOf("123", "true", "[]", "{}")) {
                assertFailsWith<IllegalArgumentException>("$field = $value") {
                    decodeSpawnScriptArguments(spawnScriptCallJson(field to value))
                }
            }
        }
    }

    test("schema is a closed object with exactly seven fields and integer minima") {
        assertEquals("spawn_script", SpawnTerminalTools.Name)
        assertEquals("spawn_script", SpawnTerminalTools.spec.name)
        val schema = Json.encodeToJsonElement(ObjectPropertyDefinition.serializer(), SpawnTerminalParametersSchema).jsonObject
        assertEquals(JsonPrimitive("object"), schema["type"])
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        val required = assertIs<JsonArray>(schema["required"])
        assertEquals(
            setOf(JsonPrimitive("script"), JsonPrimitive("name"), JsonPrimitive("timeout")),
            required.toSet(),
        )
        assertEquals(3, required.size)
        val properties = schema.getValue("properties").jsonObject
        assertEquals(
            mapOf(
                "script" to JsonPrimitive("string"),
                "name" to JsonPrimitive("string"),
                "timeout" to JsonPrimitive("integer"),
                "notify_on_exit" to JsonPrimitive("boolean"),
                "workdir" to JsonPrimitive("string"),
                "interpreter" to JsonPrimitive("string"),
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

}

private fun terminalOutput(terminalId: ScriptRunRef?): SpawnTerminalOutput =
    SpawnTerminalOutput(
        chunkId = "first",
        wallTimeSeconds = 0.25,
        originalTokenCount = 1L,
        output = "ok",
        terminalId = terminalId,
    )
