package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.ktor.server.websocket.DefaultWebSocketServerSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

val cloudMcpServiceTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("cloud service publishes offline stdio proxies and delegates HTTP OAuth to the local client") {
        val remote = McpServerConfiguration.Stdio("not-a-cloud-command", "remote-a")
        val http = McpServerConfiguration.StreamableHttp(
            url = "https://invalid.example/mcp",
            oauth = McpOAuthConfiguration.Uninitialized(
                client = McpOAuthClient(redirectUri = "https://cloud.example/callback"),
            ),
        )
        val settings = MutableStateFlow(
            defaultBackendSettings().copy(mcpServers = mapOf(
                "stdio" to remote, "http" to http, "disabled" to remote.copy(enabled = false),
            )),
        )
        val configurationStore = object : McpConfigurationStore {
            override val configurations = MutableStateFlow(settings.value.mcpServers)
            override suspend fun update(
                transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
            ): Map<String, McpServerConfiguration> = error("No credential updates expected")
        }
        CoroutineScope(currentCoroutineContext()).cloudMcpService(
            settings, configurationStore, McpOAuthTokenRefresher { error("No refresh expected") },
            CloudEnvironmentRuntimeBridge(),
        ).use { service ->
            val clients = withTimeout(5_000) { service.clients.first { it.keys == setOf("stdio", "http") } }
            assertIs<RemoteStdioMcpClient>(clients.getValue("stdio"))
            assertEquals(StdioEnvironmentOffline, clients.getValue("stdio").state.value)
            assertEquals(McpClientState.AuthenticationBlocked, clients.getValue("http").state.value)
            val auth = withTimeout(5_000) {
                service.authentication.first { it["http"] == McpAuthenticationState.LoginRequired }
            }
            assertEquals(McpAuthenticationState.NotConfigured, auth["stdio"])
            settings.value = settings.value.copy(mcpServers = mapOf("stdio" to remote.copy(enabled = false)))
            withTimeout(5_000) { service.clients.first { it.isEmpty() } }
        }
    }

    test("cloud HTTP MCP creates runnable HTTP clients without instantiating ProcessClient") {
        val runnableHttp = McpServerConfiguration.StreamableHttp(url = "http://127.0.0.1:1/mcp")
        val remoteStdio = McpServerConfiguration.Stdio("not-a-cloud-command", "remote-a")
        val settings = MutableStateFlow(
            defaultBackendSettings().copy(mcpServers = mapOf("http" to runnableHttp, "stdio" to remoteStdio)),
        )
        val configurationStore = object : McpConfigurationStore {
            override val configurations = MutableStateFlow(settings.value.mcpServers)
            override suspend fun update(
                transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
            ): Map<String, McpServerConfiguration> = error("No credential updates expected")
        }
        CoroutineScope(currentCoroutineContext()).cloudMcpService(
            settings, configurationStore, McpOAuthTokenRefresher { error("No refresh expected") },
            CloudEnvironmentRuntimeBridge(),
        ).use { service ->
            val clients = withTimeout(5_000) { service.clients.first { it.keys == setOf("http", "stdio") } }
            val httpClient = clients.getValue("http")
            val failed = assertIs<McpClientState.Failed>(
                withTimeout(5_000) { httpClient.state.first { it is McpClientState.Failed } },
            )
            assertFalse("ProcessClient" in failed.diagnostic.orEmpty())
            assertEquals(StdioEnvironmentOffline, clients.getValue("stdio").state.value)
        }
    }

    test("only the current socket and exact desired revision reconcile an environment") {
        val control = StdioControlTestRig()
        val envA = control.connect("a", 1)
        val envC = control.connect("c", 1)
        assertTrue(envA.nextSync().servers.isEmpty())
        assertTrue(envC.nextSync().servers.isEmpty())

        val target = StdioMcpTarget("a", StdioMcpSpec(
            command = "cd '/fixture path' && SECRET=example mcp-server --test",
        ))
        control.update(mapOf("one" to target, "two" to target.copy(environmentId = "b")))
        val sync = envA.nextSync()
        assertEquals(mapOf("one" to target.spec), sync.servers)
        assertEquals(envA.generation, sync.generation)
        assertTrue(sync.revision > 1)
        assertEquals(McpClientState.Initializing, control.runtime("one").state)
        assertEquals(StdioEnvironmentOffline, control.runtime("two").state)
        assertTrue(envC.outgoing.pollControlForTest() == null)

        val tool = catalogTool("one")
        val healthy = RemoteStdioMcpState(McpClientState.Healthy, 1, listOf(tool))
        val push = EnvironmentControlFrame.McpStdioStatePush(sync.generation, sync.revision, mapOf("one" to healthy))
        control.stdio.accept(envA, push.copy(generation = ConnectionGeneration(2)))
        control.stdio.accept(envA, push.copy(revision = sync.revision - 1))
        control.stdio.accept(envA, push.copy(revision = sync.revision + 1))
        control.stdio.accept(envC, push)
        assertEquals(McpClientState.Initializing, control.runtime("one").state)

        control.stdio.accept(envA, push.copy(servers = push.servers + ("two" to healthy)))
        assertEquals(McpClientState.Healthy, control.runtime("one").state)
        assertEquals(StdioEnvironmentOffline, control.runtime("two").state)
        assertEquals(listOf(tool), control.runtime("one").catalog?.tools)
        val catalog = checkNotNull(control.runtime("one").catalog)
        val serialized = Json.encodeToString(
            StdioMcpDispatchAdmission("one", target.commandHash, catalog.generation, catalog.remoteGeneration),
        )
        assertFalse("SECRET=example" in serialized)
        val admitted = Json.decodeFromString<StdioMcpDispatchAdmission>(serialized)
        assertTrue(control.admits(envA, admitted))
        assertFalse(control.admits(envC, admitted))
        assertFalse(control.admits(envA, admitted.copy(commandHash = sha256Hex("other"))))
        assertFalse(control.admits(envA, admitted.copy(remoteGeneration = 2)))
        assertFalse(control.admits(envA, admitted.copy(serverName = "two")))

        // Editing another server on the same environment invalidates the revision, not the old catalog.
        control.update(mapOf("one" to target, "three" to target))
        val nextSync = envA.nextSync()
        assertTrue(nextSync.revision > sync.revision)
        assertEquals(setOf("one", "three"), nextSync.servers.keys)
        control.stdio.accept(envA, push)
        assertEquals(McpClientState.Initializing, control.runtime("one").state)
        assertSame(catalog, control.runtime("one").catalog)
        assertFalse(control.admits(envA, admitted))
        control.stdio.accept(envA, push.copy(revision = nextSync.revision))
        assertTrue(control.admits(envA, admitted))
        assertSame(catalog, control.runtime("one").catalog)

        control.disconnect(envA)
        assertEquals(StdioEnvironmentOffline, control.runtime("one").state)
        assertSame(catalog, control.runtime("one").catalog)
        val replacement = control.connect("a", 2)
        val replacementSync = replacement.nextSync()
        assertEquals(nextSync.servers, replacementSync.servers)
        val newPush = push.copy(generation = replacement.generation, revision = replacementSync.revision)
        control.stdio.accept(envA, newPush)
        assertEquals(McpClientState.Initializing, control.runtime("one").state)
        control.stdio.accept(replacement, newPush)
        assertNotSame(catalog, control.runtime("one").catalog)
        assertFalse(control.admits(replacement, admitted))

        control.update(mapOf("one" to target.copy(environmentId = "c")))
        assertTrue(replacement.nextSync().servers.isEmpty())
        assertEquals(mapOf("one" to target.spec), envC.nextSync().servers)
        assertEquals(null, control.runtime("one").catalog)
        assertEquals(McpClientState.Initializing, control.runtime("one").state)
    }

    test("detaching stdio targets clears runtimes without syncing connected or new sessions") {
        val control = StdioControlTestRig()
        val target = StdioMcpTarget("a", StdioMcpSpec("mcp-server"))
        control.update(mapOf("one" to target))
        val live = control.connect("a", 1)
        val sync = live.nextSync()
        assertEquals(mapOf("one" to target.spec), sync.servers)
        val healthy = RemoteStdioMcpState(McpClientState.Healthy, 1, listOf(catalogTool("one")))
        control.stdio.accept(
            live,
            EnvironmentControlFrame.McpStdioStatePush(sync.generation, sync.revision, mapOf("one" to healthy)),
        )
        assertEquals(McpClientState.Healthy, control.runtime("one").state)

        control.stdio.bindTargets(null)
        assertTrue(control.stdio.runtimes.value.isEmpty())
        assertTrue(live.outgoing.pollControlForTest() == null, "Detach must not sync the live session")

        control.stdio.refreshTargets()
        val joinedWhileDetached = control.connect("b", 1)
        assertTrue(joinedWhileDetached.outgoing.pollControlForTest() == null, "Connect while detached must not sync")
        assertTrue(live.outgoing.pollControlForTest() == null, "Refresh and connect must not sync existing sessions while detached")
        assertTrue(control.stdio.runtimes.value.isEmpty())

        control.stdio.bindTargets { emptyMap() }
        assertTrue(live.nextSync().servers.isEmpty())
        assertTrue(joinedWhileDetached.nextSync().servers.isEmpty())

        control.update(mapOf("one" to target.copy(environmentId = "b")))
        assertEquals(mapOf("one" to target.spec), joinedWhileDetached.nextSync().servers)
        assertEquals(McpClientState.Initializing, control.runtime("one").state)

        control.disconnect(joinedWhileDetached)
        val reconnected = control.connect("b", 2)
        assertEquals(mapOf("one" to target.spec), reconnected.nextSync().servers)
    }

    test("binding explicitly empty stdio settings still syncs the live session") {
        val control = StdioControlTestRig()
        val target = StdioMcpTarget("a", StdioMcpSpec("mcp-server"))
        control.update(mapOf("one" to target))
        val live = control.connect("a", 1)
        val configured = live.nextSync()
        assertEquals(mapOf("one" to target.spec), configured.servers)

        control.stdio.bindTargets { emptyMap() }

        val cleared = live.nextSync()
        assertEquals(live.generation, cleared.generation)
        assertTrue(cleared.revision > configured.revision)
        assertTrue(cleared.servers.isEmpty())
        assertTrue(control.stdio.runtimes.value.isEmpty())
    }

    test("proxy forwards operation arguments and maps all five terminal call states") {
        val environmentId = EnvironmentId("a")
        val generation = ConnectionGeneration(1)
        val target = StdioMcpTarget(environmentId.value, StdioMcpSpec("mcp-server"))
        val tool = catalogTool("one")
        val arguments = buildJsonObject { put("value", "test") }
        val expected = CallToolResult(structuredContent = arguments, isError = false, content = emptyList())
        var outcome: RemoteCallState = RemoteCallState.Succeeded(EnvironmentOperationResult.McpCallToolOutput(expected))
        val operations = mutableListOf<EnvironmentOperation>()
        val client = RemoteStdioMcpClient("one", target, StdioMcpCatalog(generation, 1, listOf(tool)), McpClientState.Healthy) {
            _, operation ->
            operations += operation
            outcome
        }
        val proxyTool = client.listTools().single()
        assertEquals(tool.description, proxyTool.description)
        assertSame(expected, proxyTool.call(arguments))
        assertEquals(EnvironmentOperation.McpCallTool("one", tool.toolName, arguments), operations.single())

        outcome = RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, "environment offline")
        assertTrue(proxyTool.call(arguments).errorMessage().contains("safe to retry"))
        outcome = RemoteCallState.FailedToolError("remote failed", "MCP_TOOL")
        assertTrue(proxyTool.call(arguments).errorMessage().contains("[MCP_TOOL]: remote failed"))
        outcome = RemoteCallState.CancelledByBackend("cancelled")
        assertEquals("cancelled", assertFailsWith<CancellationException> { proxyTool.call(arguments) }.message)
        outcome = RemoteCallState.FailedDisconnectedUnknownOutcome(generation, DisconnectReason.SocketClosed, "lost")
        assertTrue(proxyTool.call(arguments).errorMessage().contains("outcome is unknown; do not retry automatically"))
        assertEquals(5, operations.size)

        outcome = RemoteCallState.Succeeded(EnvironmentOperationResult.McpReconnectOutput)
        client.publish(StdioEnvironmentOffline)
        client.reconnect()
        assertEquals(EnvironmentOperation.McpReconnect("one"), operations.last())
        assertTrue(proxyTool.call(arguments).errorMessage().contains("not executed"))
        assertEquals(6, operations.size)
    }

    test("remote tool success preserves results at the 10 MiB per-image boundary and rejects oversized images") {
        fun image(size: Int) = buildJsonObject {
            put("type", "image")
            put("data", "A".repeat(size))
        }
        fun success(result: CallToolResult) = RemoteCallState.Succeeded(EnvironmentOperationResult.McpCallToolOutput(result))
        val env = EnvironmentId("a")
        val valid = CallToolResult(content = listOf(image(MaxMediaPayloadBytes), image(1)))
        assertSame(valid, success(valid).toMcpToolResult(env))
        val invalid = CallToolResult(content = listOf(image(MaxMediaPayloadBytes + 1)))
        assertTrue(assertFailsWith<IllegalArgumentException> {
            success(invalid).toMcpToolResult(env)
        }.message.orEmpty().contains("10 MiB"))
    }

    test("config sync supersedes unsent earlier sync without killing session under full control budget and preserves sync->call order") {
        val control = StdioControlTestRig()
        val live = control.connect("a", 1, controlMaxBytes = 1024L)
        assertTrue(live.nextSync().servers.isEmpty())

        // Saturate controlOutgoing budget with an existing dispatch frame (estimated 1285 B > 1024 B).
        val filler = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("filler"),
            generation = live.generation,
            operation = EnvironmentOperation.ApplyPatch(workingDirectory = "/work", patch = "x".repeat(1024)),
        )
        assertEquals(ControlEnqueueResult.Enqueued, live.outgoing.tryEnqueueControl(filler))
        val toolCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("mcp-call-1"),
            generation = live.generation,
            operation = EnvironmentOperation.McpCallTool("one", "echo", buildJsonObject {}),
        )
        assertEquals(ControlEnqueueResult.NeedSpace, live.outgoing.tryEnqueueControl(toolCall))

        // Two rapid config updates while budget is saturated must never kill the session and must coalesce to the latest sync.
        control.update(mapOf("one" to StdioMcpTarget("a", StdioMcpSpec("mcp-v1"))))
        control.update(mapOf("one" to StdioMcpTarget("a", StdioMcpSpec("mcp-v2"))))
        assertFalse(live.closed)

        // Drain the filler dispatch, then enqueue the subsequent McpCallTool dispatch.
        assertEquals(filler, live.outgoing.pollControlForTest())
        assertEquals(ControlEnqueueResult.Enqueued, live.outgoing.tryEnqueueControl(toolCall))

        // Only the latest McpStdioConfigSync remains, strictly ordered before McpCallTool.
        val latestSync = live.nextSync()
        assertEquals("mcp-v2", latestSync.servers.getValue("one").command)
        assertEquals(toolCall, live.outgoing.pollControlForTest())
        assertTrue(live.outgoing.pollControlForTest() == null)
    }
}

private class StdioControlTestRig {
    private val lock = Any()
    private val sessions = mutableMapOf<EnvironmentId, LiveAgentSession>()
    val stdio = EnvironmentStdioMcpControl(lock, sessions)

    fun connect(
        id: String,
        generation: Long,
        controlMaxBytes: Long = DefaultControlOutgoingMaxBytes,
    ): LiveAgentSession =
        LiveAgentSession(
            environmentId = EnvironmentId(id),
            tokenId = "unused",
            generation = ConnectionGeneration(generation),
            kodexHome = FixtureKodexHome,
            wsSession = Proxy.newProxyInstance(
                DefaultWebSocketServerSession::class.java.classLoader,
                arrayOf(DefaultWebSocketServerSession::class.java),
            ) { _, _, _ -> error("Socket I/O is not needed to exercise the ordered outgoing mailbox") }
                as DefaultWebSocketServerSession,
            outgoing = AgentSessionOutgoing(ConnectionGeneration(generation), controlMaxBytes = controlMaxBytes),
            lastActivityEpochMillis = 0,
        ).also { live ->
            synchronized(lock) {
                sessions[live.environmentId] = live
                stdio.connectedLocked(live)
            }
        }

    fun disconnect(live: LiveAgentSession) = synchronized(lock) {
        sessions.remove(live.environmentId)
        live.closed = true
        stdio.disconnectedLocked()
    }

    fun update(targets: Map<String, StdioMcpTarget>) = stdio.bindTargets { targets }
    fun runtime(name: String) = stdio.runtimes.value.getValue(name)
    fun admits(live: LiveAgentSession, admission: StdioMcpDispatchAdmission) =
        synchronized(lock) {
            stdio.admitsLocked(live, admission, EnvironmentOperation.McpCallTool("one", "echo", buildJsonObject {}))
        }
}

private fun LiveAgentSession.nextSync(): EnvironmentControlFrame.McpStdioConfigSync =
    assertIs<EnvironmentControlFrame.McpStdioConfigSync>(outgoing.pollControlForTest())

private fun catalogTool(server: String) = McpCatalogTool(
    serverName = server, toolName = "echo", description = "Echo", inputSchema = ObjectPropertyDefinition(),
)

private fun CallToolResult.errorMessage(): String {
    assertEquals(true, isError)
    return content.single().jsonObject.getValue("text").jsonPrimitive.content
}
