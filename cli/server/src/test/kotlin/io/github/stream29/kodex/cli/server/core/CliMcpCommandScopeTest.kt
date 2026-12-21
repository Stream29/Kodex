package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.openai.CallToolResult
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class CliMcpCommandScopeTest {
    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private fun context(vararg args: String): CliContext {
        val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
        return CliContext(
            identity = CallerIdentity.OperatorBearer(credential),
            request = CliInvocation.Command(args.toList(), cwd = "/repo"),
        )
    }

    private fun schema(rawJson: String): ObjectPropertyDefinition =
        Json.decodeFromString(ObjectPropertyDefinition.serializer(), rawJson)

    private fun serverState(
        name: String,
        enabled: Boolean = true,
        connection: McpClientState? = McpClientState.Healthy,
        toolCount: Int = 2,
        transport: McpTransportKind = McpTransportKind.StreamableHttp,
        stdioEnvironmentId: String? = null,
    ): McpManagedServerState = McpManagedServerState(
        serverName = name,
        transport = transport,
        enabled = enabled,
        authentication = McpAuthenticationState.NotConfigured,
        connection = connection,
        toolCount = toolCount,
        stdioEnvironmentId = stdioEnvironmentId,
    )

    private fun sampleAlphaTools(): List<McpCatalogTool> = listOf(
        McpCatalogTool(
            serverName = "alpha",
            serverInstructions = "Primary instructions from z",
            toolName = "z",
            description = "Zeta tool description",
            inputSchema = schema("""{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""),
            outputSchema = schema("""{"type":"object","properties":{"ok":{"type":"boolean"}}}"""),
        ),
        McpCatalogTool(
            serverName = "alpha",
            serverInstructions = "Secondary instructions from a",
            toolName = "a",
            description = "Alpha tool description",
            inputSchema = schema("""{"type":"object","properties":{"limit":{"type":"integer"}}}"""),
            outputSchema = null,
        ),
    )

    @Test
    fun dynamicHelpAndExecuteQueryTargetServerEvenWhenToolCountIsZero() = runBlocking {
        val queriedServers = mutableListOf<String>()
        val toolCalls = mutableListOf<Triple<String, String, JsonObject>>()
        val alphaTools = sampleAlphaTools()
        val engine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override val mcpConnectTimeout: Duration = 5.seconds

                override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                    serverState("alpha", enabled = true, connection = McpClientState.Healthy, toolCount = 0),
                    serverState("beta", enabled = true, connection = McpClientState.Healthy, toolCount = 1000),
                )

                override suspend fun listMcpTools(serverName: String): List<McpCatalogTool> {
                    queriedServers += serverName
                    assertEquals("alpha", serverName)
                    return alphaTools
                }

                override suspend fun callMcpTool(
                    serverName: String,
                    toolName: String,
                    arguments: JsonObject,
                ): CallToolResult {
                    toolCalls += Triple(serverName, toolName, arguments)
                    return CallToolResult(
                        content = listOf(
                            buildJsonObject {
                                put("type", JsonPrimitive("text"))
                                put("text", JsonPrimitive("ran z"))
                            },
                        ),
                    )
                }
            },
        )

        val serverHelp = assertIs<CliResult.Text>(engine.execute(context("alpha", "--help")))
        assertEquals(0, serverHelp.exitCode, serverHelp.body)
        assertTrue("Primary instructions from z" in serverHelp.body, serverHelp.body)
        assertFalse("Secondary instructions from a" in serverHelp.body, serverHelp.body)
        val commandsSection = serverHelp.body.substringAfter("Commands:")
        val aLine = commandsSection.lineSequence().indexOfFirst { it.trimStart().startsWith("a ") }
        val zLine = commandsSection.lineSequence().indexOfFirst { it.trimStart().startsWith("z ") }
        assertTrue(aLine >= 0 && zLine > aLine, "Expected tool 'a' sorted before 'z' in:\n${serverHelp.body}")

        val toolHelp = assertIs<CliResult.Text>(engine.execute(context("alpha", "z", "--help")))
        assertEquals(0, toolHelp.exitCode, toolHelp.body)
        assertTrue("Zeta tool description" in toolHelp.body, toolHelp.body)
        assertTrue("Input JSON Schema:" in toolHelp.body, toolHelp.body)
        assertTrue("\"query\"" in toolHelp.body, toolHelp.body)

        val executed = assertIs<CliResult.Text>(engine.execute(context("alpha", "z", "--json", "{}")))
        assertEquals(0, executed.exitCode, executed.body)
        assertTrue("ran z" in executed.body, executed.body)
        assertEquals(listOf(Triple("alpha", "z", JsonObject(emptyMap()))), toolCalls)
        assertEquals(listOf("alpha", "alpha", "alpha"), queriedServers)
    }

    @Test
    fun dynamicEntryReturnsEmptyCatalogDiagnosticWithExitCodeOne() = runBlocking {
        val queriedServers = mutableListOf<String>()
        val engine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override val mcpConnectTimeout: Duration = 5.seconds

                override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                    serverState("alpha", enabled = true, connection = McpClientState.Healthy, toolCount = 2),
                )

                override suspend fun listMcpTools(serverName: String): List<McpCatalogTool> {
                    queriedServers += serverName
                    return emptyList()
                }
            },
        )

        val helpResult = assertIs<CliResult.Text>(engine.execute(context("alpha", "--help")))
        assertEquals(1, helpResult.exitCode, helpResult.body)
        assertEquals("MCP server 'alpha' is connected but publishes no tools.\n", helpResult.body)

        val execResult = assertIs<CliResult.Text>(engine.execute(context("alpha", "z", "--json", "{}")))
        assertEquals(1, execResult.exitCode, execResult.body)
        assertEquals("MCP server 'alpha' is connected but publishes no tools.\n", execResult.body)

        assertEquals(listOf("alpha", "alpha"), queriedServers)
    }

    @Test
    fun dynamicEntryPreservesStartingWaitAndDisabledOrUnhealthyDiagnostics() = runBlocking {
        val queriedServers = mutableListOf<String>()
        var observedCalls = 0
        val alphaTools = sampleAlphaTools()

        val startingToHealthyEngine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override val mcpConnectTimeout: Duration = 5.seconds

                override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                    serverState("alpha", enabled = true, connection = McpClientState.Connecting, toolCount = 0),
                )

                override fun observeMcpServers(): Flow<List<McpManagedServerState>> {
                    observedCalls += 1
                    return flowOf(
                        listOf(serverState("alpha", enabled = true, connection = McpClientState.Connecting, toolCount = 0)),
                        listOf(serverState("alpha", enabled = true, connection = McpClientState.Healthy, toolCount = 0)),
                    )
                }

                override suspend fun listMcpTools(serverName: String): List<McpCatalogTool> {
                    queriedServers += serverName
                    return alphaTools
                }
            },
        )

        val readyHelp = assertIs<CliResult.Text>(startingToHealthyEngine.execute(context("alpha", "--help")))
        assertEquals(0, readyHelp.exitCode, readyHelp.body)
        assertEquals(1, observedCalls)
        assertEquals(listOf("alpha"), queriedServers)
        assertTrue("Primary instructions from z" in readyHelp.body, readyHelp.body)

        val stillStartingEngine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override val mcpConnectTimeout: Duration = 5.seconds

                override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                    serverState(
                        name = "alpha",
                        enabled = true,
                        connection = McpClientState.Initializing,
                        toolCount = 0,
                        transport = McpTransportKind.Stdio,
                        stdioEnvironmentId = "env-1",
                    ),
                )

                override fun observeMcpServers(): Flow<List<McpManagedServerState>> = flowOf(
                    listOf(
                        serverState(
                            name = "alpha",
                            enabled = true,
                            connection = McpClientState.Initializing,
                            toolCount = 0,
                            transport = McpTransportKind.Stdio,
                            stdioEnvironmentId = "env-1",
                        ),
                    ),
                )
            },
        )
        val stillStarting = assertIs<CliResult.Text>(stillStartingEngine.execute(context("alpha", "--help")))
        assertEquals(1, stillStarting.exitCode, stillStarting.body)
        assertTrue("still initializing on stdio environment 'env-1'" in stillStarting.body, stillStarting.body)

        val disabledEngine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override val mcpConnectTimeout: Duration = 5.seconds

                override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                    serverState("alpha", enabled = false, connection = McpClientState.Closed, toolCount = 2),
                )
            },
        )
        val disabled = assertIs<CliResult.Text>(disabledEngine.execute(context("alpha", "--help")))
        assertEquals(1, disabled.exitCode, disabled.body)
        assertTrue("MCP server 'alpha' is disabled." in disabled.body, disabled.body)

        val failedEngine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override val mcpConnectTimeout: Duration = 5.seconds

                override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                    serverState(
                        name = "alpha",
                        enabled = true,
                        connection = McpClientState.Failed(McpClientFailureReason.ConnectionLost),
                        toolCount = 2,
                    ),
                )
            },
        )
        val failed = assertIs<CliResult.Text>(failedEngine.execute(context("alpha", "--help")))
        assertEquals(1, failed.exitCode, failed.body)
        assertTrue("MCP server 'alpha' failed to connect (ConnectionLost)." in failed.body, failed.body)
    }

    @Test
    fun mcpStatusTrimsNamePreservesOrderDisplaysUnhealthyRetainedCatalogAndHandlesEmptyOrMissing() = runBlocking {
        val queriedServers = mutableListOf<String>()
        val alphaTools = sampleAlphaTools()
        var currentServers = listOf(
            serverState("alpha", enabled = true, connection = McpClientState.Healthy, toolCount = 2),
            serverState("beta", enabled = true, connection = McpClientState.Healthy, toolCount = 1000),
        )
        var nextTools = alphaTools

        // observeMcpServers() is intentionally not overridden so any wait for health fails immediately.
        val engine = createCliCoreEngine(
            backend = object : CliCoreBackend by unusedPorts {
                override suspend fun getMcpServers(): List<McpManagedServerState> = currentServers

                override suspend fun listMcpTools(serverName: String): List<McpCatalogTool> {
                    queriedServers += serverName
                    return nextTools
                }
            },
        )

        val trimmedStatus = assertIs<CliResult.Text>(engine.execute(context("mcp", "status", "  alpha  ")))
        assertEquals(0, trimmedStatus.exitCode, trimmedStatus.body)
        val trimmedDetail = CliJson.decodeFromString(CliMcpServerDetail.serializer(), trimmedStatus.body)
        assertEquals("alpha", trimmedDetail.state.serverName)
        assertFalse(trimmedDetail.reservedNameConflict)
        assertEquals(alphaTools, trimmedDetail.tools)
        assertEquals(listOf("z", "a"), trimmedDetail.tools.map { it.toolName })

        currentServers = listOf(
            serverState(
                name = "alpha",
                enabled = true,
                connection = McpClientState.Failed(McpClientFailureReason.ConnectionLost, "dropped"),
                toolCount = 0,
            ),
        )
        val unhealthyStatus = assertIs<CliResult.Text>(engine.execute(context("mcp", "status", "alpha")))
        assertEquals(0, unhealthyStatus.exitCode, unhealthyStatus.body)
        val unhealthyDetail = CliJson.decodeFromString(CliMcpServerDetail.serializer(), unhealthyStatus.body)
        assertEquals(
            McpClientState.Failed(McpClientFailureReason.ConnectionLost, "dropped"),
            unhealthyDetail.state.connection,
        )
        assertEquals(listOf("z", "a"), unhealthyDetail.tools.map { it.toolName })

        currentServers = listOf(
            serverState(
                name = "alpha",
                enabled = true,
                connection = McpClientState.Connecting,
                toolCount = 0,
            ),
        )
        val connectingStatus = assertIs<CliResult.Text>(engine.execute(context("mcp", "status", "alpha")))
        assertEquals(0, connectingStatus.exitCode, connectingStatus.body)
        val connectingDetail = CliJson.decodeFromString(CliMcpServerDetail.serializer(), connectingStatus.body)
        assertEquals(McpClientState.Connecting, connectingDetail.state.connection)
        assertEquals(listOf("z", "a"), connectingDetail.tools.map { it.toolName })

        nextTools = emptyList()
        val emptyStatus = assertIs<CliResult.Text>(engine.execute(context("mcp", "status", "alpha")))
        assertEquals(0, emptyStatus.exitCode, emptyStatus.body)
        val emptyJson = Json.parseToJsonElement(emptyStatus.body).jsonObject
        assertTrue(emptyJson.getValue("tools").jsonArray.isEmpty(), emptyStatus.body)

        val missingStatus = assertIs<CliResult.Text>(engine.execute(context("mcp", "status", "missing")))
        assertEquals(1, missingStatus.exitCode, missingStatus.body)
        assertEquals(HttpStatusCode.fromValue(BusinessErrorCode.MCP_SERVER_NOT_FOUND.status), missingStatus.status)
        assertTrue(missingStatus.body.startsWith(BusinessErrorCode.MCP_SERVER_NOT_FOUND.name), missingStatus.body)

        assertEquals(listOf("alpha", "alpha", "alpha", "alpha"), queriedServers)
    }
}
