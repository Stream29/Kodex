package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RequestResult
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertContains
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult as SdkCallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Tool as SdkTool

val mcpRouteAdmissionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("environment admission runs for new stdio bindings and rebindings only") {
        val old = McpServerConfiguration.Stdio("offline", "dev")
        val changed = mutableListOf<String>()
        validateMcpConfigurationUpdate(
            mapOf("metadata" to old, "rebound" to old, "deleted" to old),
            mapOf(
                "metadata" to old.copy(description = "new", enabled = false, command = "other"),
                "rebound" to old.copy(environmentId = "new-dev"),
                "added" to old,
            ),
        ) { changed += it }
        assertEquals(listOf("new-dev", "dev"), changed)
    }

    test("an MCP transport execution failure becomes an error CallToolResult") {
        withOfflineOwners(listOf("server" to listOf("echo"))) { owners, catalogs, transports ->
            owners.single().reconnect()
            val tool = catalogs.getValue("server").listTools().single()
            var attempts = 0
            transports.getValue("server").single().beforeToolCall = {
                attempts++
                error("offline fixture failure")
            }
            val result = tool.call(JsonObject(emptyMap()))
            assertEquals(true, result.isError)
            assertContains(result.content.toString(), "IllegalStateException")
            assertContains(result.content.toString(), "offline fixture failure")
            assertEquals(1, attempts)
        }
    }

    test("tool call preserves provider JSON-RPC error message and data but not credential values") {
        withOfflineOwners(listOf("server" to listOf("echo"))) { owners, catalogs, transports ->
            owners.single().reconnect()
            transports.getValue("server").single().toolError = RPCError(
                code = RPCError.ErrorCode.INTERNAL_ERROR,
                message = "provider quota denied",
                data = buildJsonObject {
                    put("retry_after", 15)
                    put("access_token", "fixture-private-token")
                },
            )
            val result = catalogs.getValue("server").listTools().single().call(JsonObject(emptyMap()))
            val detail = result.content.single().jsonObject.getValue("text").jsonPrimitive.content
            assertEquals(true, result.isError)
            assertContains(detail, "provider quota denied")
            assertContains(detail, "retry_after")
            assertContains(detail, "15")
            assertFalse("fixture-private-token" in detail)
            assertEquals(McpClientState.Healthy, owners.single().state.value)
        }
    }

    test("auth-blocked client returns authentication error without calling transport") {
        withOfflineOwners(listOf("server" to listOf("echo"))) { owners, catalogs, transports ->
            owners.single().reconnect()
            val tool = catalogs.getValue("server").listTools().single()
            val blocked = McpAuthenticationBlockedClient("server", listOf(tool)).listTools().single()
            val result = blocked.call(JsonObject(emptyMap()))
            assertEquals(true, result.isError)
            assertTrue(result.content.toString().contains("requires authentication"))
            assertTrue(transports.getValue("server").single().calledNames.isEmpty())
        }
    }

    test("servers a-b and a_b coexist while newly added reserved CLI domain names are rejected") {
        withOfflineOwners(listOf("a-b" to listOf("echo"), "a_b" to listOf("echo"))) { owners, catalogs, _ ->
            owners.forEach { it.reconnect() }
            val tools = catalogs.values.flatMap { it.listTools() }
            assertEquals(listOf("a-b", "a_b"), tools.map { it.serverName }.sorted())
            val configurations = owners.associate { it.serverName to it.configuration }
            validateMcpConfigurationUpdate(emptyMap(), configurations)

            val reservedUpdate = configurations + ("terminal" to McpServerConfiguration.Stdio("offline", "dev"))
            assertFailsWith<IllegalArgumentException> {
                validateMcpConfigurationUpdate(configurations, reservedUpdate)
            }
            // Existing persisted reserved server remains editable (e.g. disable) and deletable.
            validateMcpConfigurationUpdate(
                reservedUpdate,
                reservedUpdate + ("terminal" to McpServerConfiguration.Stdio("offline", "dev", enabled = false)),
            )
            validateMcpConfigurationUpdate(reservedUpdate, configurations)
        }
    }

    test("blank server name fails service creation before spawning children") {
        val beforeChildren = currentCoroutineContext().job.children.toList()
        assertFailsWith<IllegalArgumentException> {
            CoroutineScope(currentCoroutineContext()).McpServiceImpl(
                MutableStateFlow(offlineSettings(mapOf(" " to McpServerConfiguration.Stdio("offline", "dev")))),
            )
        }
        assertEquals(beforeChildren, currentCoroutineContext().job.children.toList())
    }

    test("duplicate or blank tool names in SDK catalog fail ToolCatalog without publishing") {
        withOfflineOwners(listOf("bad" to listOf("dup", "dup"), "healthy" to listOf("x.y"))) { owners, catalogs, transports ->
            owners.forEach { it.reconnect() }
            val bad = owners.first()
            val failed = assertIs<McpClientState.Failed>(bad.state.value)
            assertEquals(McpClientFailureReason.ToolCatalog, failed.reason)
            assertContains(checkNotNull(failed.diagnostic), "MCP tool names must be unique")
            assertFalse("bad" in catalogs)
            assertTrue(transports.getValue("bad").single().closed)

            val healthyTool = catalogs.getValue("healthy").listTools().single()
            assertEquals("healthy", healthyTool.serverName)
            assertEquals("x.y", healthyTool.toolName)
            val result = healthyTool.call(JsonObject(emptyMap()))
            assertFalse(result.isError == true)
            assertEquals(listOf("x.y"), transports.getValue("healthy").single().calledNames)
        }
    }

    test("invalid catalog on reconnect retains previous catalog and reports ToolCatalog") {
        withOfflineOwners(listOf("server" to listOf("echo"))) { owners, catalogs, transports ->
            val owner = owners.single()
            owner.reconnect()
            val previous = catalogs.getValue("server")
            transports.getValue("server").single().toolNames = listOf("dup", "dup")
            owner.reconnect()
            assertSame(previous, catalogs.getValue("server"))
            assertEquals(McpClientFailureReason.ToolCatalog, assertIs<McpClientState.Failed>(owner.state.value).reason)
            assertTrue(transports.getValue("server").last().closed)
            val unavailable = previous.listTools().single().call(JsonObject(emptyMap()))
            assertTrue(unavailable.isError == true)
            assertContains(unavailable.content.toString(), "MCP tool names must be unique")
            assertTrue(transports.getValue("server").last().calledNames.isEmpty())
            transports.getValue("server").last().toolNames = listOf("echo")
            owner.reconnect()
            assertEquals(McpClientState.Healthy, owner.state.value)
            assertNotSame(previous, catalogs.getValue("server"))
        }
    }

    test("tools/list_changed hot-refreshes catalog without reconnecting, coalesces bursts, and ignores failures or stale clients") {
        withTimeout(10.seconds) {
            val scope = CoroutineScope(currentCoroutineContext()).supervisorChildScope()
            val transports = mutableListOf<OfflineSdkTransport>()
            val published = MutableStateFlow<McpClient?>(null)
            val owner = McpClientOwner(
                scope = scope,
                serverName = "server",
                initialConfiguration = McpServerConfiguration.Stdio("offline-not-a-process", "dev"),
                openTransport = {
                    OfflineSdkTransport(listOf("alpha")).also { transports += it }
                },
                publishCatalog = { currentOwner, catalog ->
                    currentOwner.publishIfCurrent(catalog) {
                        published.value = currentOwner.client(catalog)
                    }
                },
            )
            try {
                owner.reconnect()
                val initialClient = published.first { it != null }!!
                assertEquals(listOf("alpha"), initialClient.listTools().map { it.toolName })
                val firstTransport = transports.single()
                assertEquals(1, firstTransport.toolsListRequests)

                // 1. Hot refresh without reconnecting
                firstTransport.toolNames = listOf("alpha", "beta")
                firstTransport.emitToolsListChanged()
                val updated = published.first { it?.listTools()?.map { t -> t.toolName } == listOf("alpha", "beta") }!!
                assertEquals(1, transports.size)
                assertEquals(2, firstTransport.toolsListRequests)
                val callResult = updated.listTools().single { it.toolName == "beta" }.call(JsonObject(emptyMap()))
                assertFalse(callResult.isError == true)
                assertEquals(listOf("beta"), firstTransport.calledNames)

                // 2. Burst notifications while refresh is in flight coalesce into one follow-up fetch
                val refreshEntered = CompletableDeferred<Unit>()
                val releaseRefresh = CompletableDeferred<Unit>()
                firstTransport.toolNames = listOf("v2")
                firstTransport.beforeToolsResponse = {
                    if (refreshEntered.complete(Unit)) {
                        releaseRefresh.await()
                    }
                }
                firstTransport.emitToolsListChanged()
                refreshEntered.await()
                firstTransport.toolNames = listOf("v3")
                repeat(4) { firstTransport.emitToolsListChanged() }
                releaseRefresh.complete(Unit)
                published.first { it?.listTools()?.map { t -> t.toolName } == listOf("v3") }
                firstTransport.beforeToolsResponse = {}
                // 1 initial + 1 first refresh + 1 in-flight refresh + 1 coalesced follow-up = 4 total
                assertEquals(4, firstTransport.toolsListRequests)

                // 3. Invalid refreshed catalog keeps healthy connection and retains previous tools
                val invalidAttempted = CompletableDeferred<Unit>()
                firstTransport.toolNames = listOf("dup", "dup")
                firstTransport.beforeToolsResponse = { invalidAttempted.complete(Unit) }
                firstTransport.emitToolsListChanged()
                invalidAttempted.await()
                delay(50)
                assertEquals(McpClientState.Healthy, owner.state.value)
                assertEquals(listOf("v3"), published.value!!.listTools().map { it.toolName })

                // 4. Stale client notification after reconnect is ignored
                owner.reconnect()
                assertEquals(2, transports.size)
                published.first { it?.listTools()?.map { t -> t.toolName } == listOf("alpha") }
                firstTransport.toolNames = listOf("stale-tool")
                firstTransport.beforeToolsResponse = {}
                val staleListCountBefore = firstTransport.toolsListRequests
                firstTransport.emitToolsListChanged()
                delay(50)
                assertEquals(staleListCountBefore, firstTransport.toolsListRequests)
                assertEquals(listOf("alpha"), published.value!!.listTools().map { it.toolName })
            } finally {
                owner.close()
                scope.cancelAndJoin()
            }
        }
    }
}

private fun offlineSettings(configurations: Map<String, McpServerConfiguration>): McpSettings =
    object : McpSettings { override val mcpServers = configurations }

internal suspend fun withOfflineOwners(
    servers: List<Pair<String, List<String>>>,
    block: suspend CoroutineScope.(
        List<McpClientOwner>, MutableMap<String, McpClient>, MutableMap<String, MutableList<OfflineSdkTransport>>,
    ) -> Unit,
) = withTimeout(10.seconds) {
    val scope = CoroutineScope(currentCoroutineContext()).supervisorChildScope()
    val catalogs = mutableMapOf<String, McpClient>()
    val transports = mutableMapOf<String, MutableList<OfflineSdkTransport>>()
    val owners = servers.map { (name, tools) ->
        McpClientOwner(
            scope, name, McpServerConfiguration.Stdio("offline-not-a-process", "dev"),
            openTransport = {
                OfflineSdkTransport(transports[name]?.lastOrNull()?.toolNames ?: tools)
                    .also { transports.getOrPut(name) { mutableListOf() } += it }
            },
            publishCatalog = { owner, catalog ->
                catalogs[owner.serverName] = owner.client(catalog)
                true
            },
        )
    }
    try {
        scope.block(owners, catalogs, transports)
    } finally {
        owners.forEach { it.close() }
        scope.cancelAndJoin()
    }
}

/** Typed protocol responses consumed by the real SDK Client; no sockets or child processes. */
internal class OfflineSdkTransport(var toolNames: List<String>) : Transport {
    val calledNames = mutableListOf<String>()
    var toolsListRequests: Int = 0
        private set
    var closed = false
        private set
    var beforeToolsResponse: suspend () -> Unit = {}
    var beforeToolCall: suspend () -> Unit = {}
    var toolError: RPCError? = null
    private var receive: suspend (JSONRPCMessage) -> Unit = {}
    private var closedCallback: () -> Unit = {}

    suspend fun emitToolsListChanged() {
        receive(JSONRPCNotification(method = Method.Defined.NotificationsToolsListChanged.value))
    }

    override suspend fun start(): Unit = Unit
    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        if (message !is JSONRPCRequest) return
        val response: RequestResult = when (message.method) {
            "initialize" -> InitializeResult(
                protocolVersion = "2025-11-25",
                capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true)),
                serverInfo = Implementation("offline-sdk-fixture", "1.0"),
            )
            "tools/list" -> {
                toolsListRequests += 1
                val result = ListToolsResult(toolNames.map { SdkTool(it, ObjectPropertyDefinition()) })
                beforeToolsResponse()
                result
            }
            "tools/call" -> {
                beforeToolCall()
                calledNames += requireNotNull(message.params).jsonObject.getValue("name").jsonPrimitive.content
                toolError?.let {
                    receive(JSONRPCError(id = message.id, error = it))
                    return
                }
                SdkCallToolResult(content = emptyList(), isError = false)
            }
            else -> error("Unexpected offline MCP request: ${message.method}")
        }
        receive(JSONRPCResponse(message.id, response))
    }
    override suspend fun close() {
        if (closed) return
        closed = true
        closedCallback()
    }
    override fun onClose(block: () -> Unit) { closedCallback = block }
    override fun onError(block: (Throwable) -> Unit): Unit = Unit
    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) { receive = block }
}
