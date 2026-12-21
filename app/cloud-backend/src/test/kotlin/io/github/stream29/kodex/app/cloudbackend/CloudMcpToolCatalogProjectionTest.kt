package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.openai.CallToolResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CloudMcpToolCatalogProjectionTest {
    private class FixtureMcpTool(
        override val serverName: String,
        override val serverInstructions: String,
        override val toolName: String,
        override val description: String,
        override val inputSchema: ObjectPropertyDefinition,
        override val outputSchema: ObjectPropertyDefinition? = null,
    ) : McpTool {
        override suspend fun call(arguments: JsonObject): CallToolResult =
            error("Unexpected tool invocation for $serverName/$toolName")
    }

    private class RecordingMcpClient(
        override val serverName: String,
        initialState: McpClientState = McpClientState.Healthy,
        private val tools: List<McpTool> = emptyList(),
        private val failOnListTools: Boolean = false,
    ) : McpClient {
        override val state: StateFlow<McpClientState> = MutableStateFlow(initialState)
        var listToolsCalls: Int = 0
            private set

        override fun listTools(): List<McpTool> {
            listToolsCalls += 1
            if (failOnListTools) {
                error("Unexpected listTools() call on unrelated client '$serverName'")
            }
            return tools
        }

        override suspend fun reconnect(): Unit = error("Unexpected reconnect() on '$serverName'")
    }

    private fun schema(rawJson: String): ObjectPropertyDefinition =
        Json.decodeFromString(ObjectPropertyDefinition.serializer(), rawJson)

    @Test
    fun projectsOnlyTargetServerPreservingOrderAndAllSixFields() {
        val zInput = schema("""{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}""")
        val zOutput = schema("""{"type":"object","properties":{"count":{"type":"integer"}},"required":["count"]}""")
        val aInput = schema("""{"type":"object","properties":{"limit":{"type":"integer"}}}""")

        val toolZ = FixtureMcpTool(
            serverName = "alpha",
            serverInstructions = "Alpha primary instructions",
            toolName = "z",
            description = "Search records",
            inputSchema = zInput,
            outputSchema = zOutput,
        )
        val toolA = FixtureMcpTool(
            serverName = "alpha",
            serverInstructions = "Alpha secondary instructions",
            toolName = "a",
            description = "Aggregate metrics",
            inputSchema = aInput,
            outputSchema = null,
        )

        val alpha = RecordingMcpClient(serverName = "alpha", tools = listOf(toolZ, toolA))
        val beta = RecordingMcpClient(serverName = "beta", failOnListTools = true)
        val clients = linkedMapOf<String, McpClient>("beta" to beta, "alpha" to alpha)

        val projected = projectMcpCatalogTools(clients, "alpha")

        assertEquals(1, alpha.listToolsCalls)
        assertEquals(0, beta.listToolsCalls)
        assertEquals(
            listOf(
                McpCatalogTool(
                    serverName = "alpha",
                    serverInstructions = "Alpha primary instructions",
                    toolName = "z",
                    description = "Search records",
                    inputSchema = zInput,
                    outputSchema = zOutput,
                ),
                McpCatalogTool(
                    serverName = "alpha",
                    serverInstructions = "Alpha secondary instructions",
                    toolName = "a",
                    description = "Aggregate metrics",
                    inputSchema = aInput,
                    outputSchema = null,
                ),
            ),
            projected,
        )
    }

    @Test
    fun isolatesDuplicateToolNamesAndHandlesMissingOrEmptyTargetWithoutTouchingOthers() {
        val alphaInput = schema("""{"type":"object","properties":{"alphaKey":{"type":"string"}}}""")
        val betaInput = schema("""{"type":"object","properties":{"betaKey":{"type":"string"}}}""")

        val alpha = RecordingMcpClient(
            serverName = "alpha",
            tools = listOf(
                FixtureMcpTool(
                    serverName = "alpha",
                    serverInstructions = "From alpha",
                    toolName = "shared",
                    description = "Alpha implementation",
                    inputSchema = alphaInput,
                ),
            ),
        )
        val beta = RecordingMcpClient(
            serverName = "beta",
            tools = listOf(
                FixtureMcpTool(
                    serverName = "beta",
                    serverInstructions = "From beta",
                    toolName = "shared",
                    description = "Beta implementation",
                    inputSchema = betaInput,
                ),
            ),
            failOnListTools = true,
        )
        val emptyTarget = RecordingMcpClient(serverName = "empty", tools = emptyList())
        val clients = mapOf<String, McpClient>(
            "alpha" to alpha,
            "beta" to beta,
            "empty" to emptyTarget,
        )

        val onlyAlpha = projectMcpCatalogTools(clients, "alpha")
        assertEquals(1, onlyAlpha.size)
        assertEquals("alpha", onlyAlpha.single().serverName)
        assertEquals("From alpha", onlyAlpha.single().serverInstructions)
        assertEquals("shared", onlyAlpha.single().toolName)
        assertEquals("Alpha implementation", onlyAlpha.single().description)
        assertEquals(alphaInput, onlyAlpha.single().inputSchema)
        assertEquals(1, alpha.listToolsCalls)
        assertEquals(0, beta.listToolsCalls)
        assertEquals(0, emptyTarget.listToolsCalls)

        val missing = projectMcpCatalogTools(clients, "removed-server")
        assertTrue(missing.isEmpty())
        assertEquals(1, alpha.listToolsCalls)
        assertEquals(0, beta.listToolsCalls)
        assertEquals(0, emptyTarget.listToolsCalls)

        val emptyProjected = projectMcpCatalogTools(clients, "empty")
        assertTrue(emptyProjected.isEmpty())
        assertEquals(1, emptyTarget.listToolsCalls)
        assertEquals(0, beta.listToolsCalls)
    }

    @Test
    fun projectsRetainedCatalogForUnhealthyClientsWithoutTouchingOtherServers() {
        val input = schema("""{"type":"object","properties":{"id":{"type":"string"}},"required":["id"]}""")
        val output = schema("""{"type":"object","properties":{"ok":{"type":"boolean"}}}""")
        val unhealthyStates = listOf(
            "failed" to McpClientState.Failed(McpClientFailureReason.ConnectionLost, "connection dropped"),
            "auth-blocked" to McpClientState.AuthenticationBlocked,
            "closed" to McpClientState.Closed,
        )
        val untouched = RecordingMcpClient(serverName = "untouched", failOnListTools = true)
        val clients = buildMap<String, McpClient> {
            put("untouched", untouched)
            for ((name, state) in unhealthyStates) {
                put(
                    name,
                    RecordingMcpClient(
                        serverName = name,
                        initialState = state,
                        tools = listOf(
                            FixtureMcpTool(
                                serverName = name,
                                serverInstructions = "Retained for $name",
                                toolName = "z",
                                description = "Retained tool z",
                                inputSchema = input,
                                outputSchema = output,
                            ),
                            FixtureMcpTool(
                                serverName = name,
                                serverInstructions = "Retained for $name",
                                toolName = "a",
                                description = "Retained tool a",
                                inputSchema = input,
                                outputSchema = null,
                            ),
                        ),
                    ),
                )
            }
        }

        for ((name, _) in unhealthyStates) {
            val projected = projectMcpCatalogTools(clients, name)
            assertEquals(listOf("z", "a"), projected.map { it.toolName })
            assertEquals(listOf(name, name), projected.map { it.serverName })
            assertEquals("Retained for $name", projected.first().serverInstructions)
            assertEquals(output, projected.first().outputSchema)
            assertEquals(null, projected.last().outputSchema)
        }
        assertEquals(0, untouched.listToolsCalls)
    }
}
