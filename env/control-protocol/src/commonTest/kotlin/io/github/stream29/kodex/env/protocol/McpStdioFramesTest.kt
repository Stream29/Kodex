package io.github.stream29.kodex.env.protocol

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.PlatformPath
import io.github.stream29.kodex.openai.CallToolResult
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val mcpStdioFramesTest by testSuite {
    val json = EnvironmentControlJson
    val generation = ConnectionGeneration(3)
    val callId = ExecutionCallId("mcp-1")
    val arguments = JsonObject(mapOf("query" to JsonPrimitive("docs")))

    test("stdio hosting is opt-in and legacy capability payloads still decode") {
        val legacy = """{"maxFrameBytes":16384,"maxConcurrentCalls":4}"""
        val defaults = json.decodeFromString<EnvironmentCapabilities>(legacy)
        assertFalse(defaults.mcpStdio)
        assertFalse("mcpStdio" in json.encodeToString(defaults))
        val supported = defaults.copy(mcpStdio = true)
        assertTrue(json.decodeFromString<EnvironmentCapabilities>(json.encodeToString(supported)).mcpStdio)
    }

    test("config sync uses an opaque path and redacts secrets from diagnostics, not from the wire") {
        val path = """C:\Workspace\docs"""
        val frame = EnvironmentControlFrame.McpStdioConfigSync(
            generation, 8, mapOf(
                "docs" to StdioMcpSpec(
                    "fixture-mcp", listOf("--stdio"), mapOf("TOKEN" to McpSecret("fixture-secret")), PlatformPath(path),
                ),
            ),
        )
        val wire = roundTripMcpFrame(frame)
        assertEquals(JsonPrimitive("mcp_stdio_config_sync"), wire["frame_type"])
        val spec = wire.getValue("servers").jsonObject.getValue("docs").jsonObject
        assertEquals(setOf("command", "args", "environment", "workingDirectory"), spec.keys)
        assertEquals(JsonPrimitive(path), spec["workingDirectory"])
        assertEquals(JsonPrimitive("fixture-secret"), spec.getValue("environment").jsonObject["TOKEN"])
        assertFalse("fixture-secret" in frame.toString())
    }

    test("state push round trips the reconciled revision and catalog; OAuth blocked is invalid") {
        val schema = ObjectPropertyDefinition(properties = mapOf("query" to StringPropertyDefinition()))
        val state = RemoteStdioMcpState(
            McpClientState.Healthy, 12,
            listOf(McpCatalogTool("docs", toolName = "lookup", inputSchema = schema, outputSchema = schema)),
        )
        val frame = EnvironmentControlFrame.McpStdioStatePush(generation, 8, mapOf("docs" to state))
        assertEquals(JsonPrimitive("mcp_stdio_state_push"), roundTripMcpFrame(frame)["frame_type"])
        assertFailsWith<IllegalArgumentException> { state.copy(state = McpClientState.AuthenticationBlocked) }
        val blocked = json.encodeToString<McpClientState>(McpClientState.AuthenticationBlocked)
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromString<RemoteStdioMcpState>("""{"state":$blocked,"catalogGeneration":0,"tools":[]}""")
        }
    }

    test("MCP operations and outputs round trip in the existing dispatch/result envelopes") {
        val operations = listOf(
            "mcp_call_tool" to EnvironmentOperation.McpCallTool("docs", "lookup", arguments),
            "mcp_reconnect" to EnvironmentOperation.McpReconnect("docs"),
        )
        for ((tag, operation) in operations) {
            val wire = roundTripMcpFrame(EnvironmentControlFrame.DispatchCall(callId, generation, operation = operation))
            assertEquals(JsonPrimitive(tag), wire.getValue("operation").jsonObject["frame_type"])
        }
        val result = CallToolResult(
            content = listOf(json.parseToJsonElement("""{"type":"image","data":"aGk=","mimeType":"image/png"}""")),
            structuredContent = arguments, isError = false, meta = JsonObject(emptyMap()),
        )
        val outputs = listOf(
            "mcp_call_tool_output" to EnvironmentOperationResult.McpCallToolOutput(result),
            "mcp_reconnect_output" to EnvironmentOperationResult.McpReconnectOutput,
        )
        for ((tag, output) in outputs) {
            val wire = roundTripMcpFrame(
                EnvironmentControlFrame.CallResult(callId, generation, EnvironmentCallOutcome.Succeeded(output)),
            )
            assertEquals(JsonPrimitive(tag), wire.getValue("outcome").jsonObject.getValue("result").jsonObject["frame_type"])
        }
    }
}

private fun roundTripMcpFrame(frame: EnvironmentControlFrame): JsonObject {
    val json = EnvironmentControlJson
    val serializer = EnvironmentControlFrame.serializer()
    val wire = json.encodeToJsonElement(serializer, frame)
    assertEquals(frame, json.decodeFromJsonElement(serializer, wire))
    return wire.jsonObject
}
