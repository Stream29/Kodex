package io.github.stream29.kodex.app.cloudbackend

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val StdioServer = "remote-stdio"
private const val HttpServerName = "local-http"
private const val FixtureCommandMarker = "fixture-inline-command-marker"
private val EnvironmentA = EnvironmentId("mcp-env-a")
private val EnvironmentB = EnvironmentId("mcp-env-b")
private val Caller = AgentId(101)
private val Pixel = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jh1sAAAAASUVORK5CYII=",
)

val cloudRemoteStdioMcpEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("AgentCli on A routes stdio to B and HTTP to cloud across cancellation, disconnect and reconnect") {
        withMcpFixture(adminPool(), sharedRedis()) { fixture ->
            val cli = fixture.cli
            fixture.mcpState.awaitMcpState(StdioServer, StdioEnvironmentOffline)
            fixture.mcpState.awaitMcpState(HttpServerName, McpClientState.Healthy)
            val httpCatalog = cli.mcpStatus(HttpServerName).tools.single()
            val firstGeneration = fixture.withEnvironmentB { wire, generation ->
                val catalog = cli.mcpStatus(StdioServer).tools
                assertEquals(setOf("probe", "wait"), catalog.map { it.toolName }.toSet())
                val probe = cli.callMcpTool(StdioServer, "probe", arguments("rpc"))
                assertEquals("environment-b:rpc", probe.content.first().jsonObject.getValue("text").jsonPrimitive.content)
                val probeImage = probe.content.last().jsonObject
                assertEquals("image_file", probeImage.getValue("type").jsonPrimitive.content)
                val probeSaved = File(probeImage.getValue("path").jsonPrimitive.content).canonicalFile
                try {
                    assertContentEquals(Pixel, probeSaved.readBytes())
                    assertFalse(fixture.bHome.resolve("media").exists())
                } finally {
                    probeSaved.delete()
                }
                assertHttpProbe(cli, "healthy")

                coroutineScope {
                    val call = async { cli.callMcpTool(StdioServer, "wait", arguments("cancel")) }
                    val dispatch = withTimeout(10.seconds) { wire.calls.receive() }
                    val requestId = fixture.awaitStdioStart("cancel")
                    call.cancelAndJoin()
                    val cancel = withTimeout(10.seconds) { wire.cancels.receive() }
                    assertEquals(dispatch.callId, cancel.callId)
                    assertEquals(generation, cancel.generation)
                    val marker = fixture.bHome.resolve("cancelled.json")
                    val cancelled = awaitMarker { marker.takeIf(File::isFile)?.readText()?.takeIf(String::isNotBlank) }
                    assertEquals(requestId, Json.parseToJsonElement(cancelled).jsonObject.getValue("id"))
                    val result = withTimeout(10.seconds) {
                        var match: EnvironmentControlFrame.CallResult? = null
                        while (match == null) {
                            val candidate = wire.results.receive()
                            if (candidate.callId == dispatch.callId) match = candidate
                        }
                        match
                    }
                    assertEquals(generation, result.generation)
                    assertIs<EnvironmentCallOutcome.Cancelled>(result.outcome)
                }

                coroutineScope {
                    val call = async { cli.callMcpTool(StdioServer, "wait", arguments("disconnect")) }
                    val dispatch = withTimeout(10.seconds) { wire.calls.receive() }
                    assertEquals(generation, dispatch.generation)
                    fixture.awaitStdioStart("disconnect")
                    wire.drop.complete(Unit) // Close the control socket without an AgentDraining frame.
                    val result = withTimeout(10.seconds) { call.await() }
                    assertEquals(true, result.isError)
                    assertTrue(result.content.toString().contains("FAILED_DISCONNECTED_UNKNOWN_OUTCOME"))
                    assertTrue(result.content.toString().contains("outcome is unknown; do not retry automatically"))
                }
                fixture.mcpState.awaitMcpState(StdioServer, StdioEnvironmentOffline)
                assertEquals(catalog, cli.mcpStatus(StdioServer).tools)
                assertHttpProbe(cli, "stdio-offline")
                generation
            }
            fixture.withEnvironmentB { _, generation ->
                assertNotEquals(firstGeneration, generation)
                val reconnected = cli.callMcpTool(StdioServer, "probe", arguments("reconnected"))
                try {
                    assertEquals(
                        "environment-b:reconnected",
                        reconnected.content.first().jsonObject.getValue("text").jsonPrimitive.content,
                    )
                } finally {
                    reconnected.content.last().jsonObject["path"]?.jsonPrimitive?.content?.let { File(it).delete() }
                }
                assertEquals(listOf("cancel", "disconnect"), fixture.stdioStarts().map { it.getValue("label").jsonPrimitive.content })
                assertEquals(httpCatalog, cli.mcpStatus(HttpServerName).tools.single())
            }
        }
    }

    test("a separate backend reads the live stdio directory and relays tools, cancellation and disconnect") {
        withMcpFixture(adminPool(), sharedRedis()) { fixture ->
            val owner = fixture.handle.environmentHub
            val settings = MutableStateFlow(fixture.settings)
            SharedRedisClient.open(owner.redis.config).use { redis ->
                val replicaId = UUID.randomUUID().toString()
                val remote = EnvironmentConnectionHub(
                    tokenStore = PostgresDeviceTokenStore(fixture.database),
                    agentCliRegistry = AgentCliCredentialRegistry(redis, owner.namespace, replicaId),
                    redis = redis,
                    bus = redis.bus,
                    namespace = owner.namespace,
                    replicaId = replicaId,
                )
                val scope = supervisorChildScope()
                val clients = RemoteStdioProxyClients(scope, settings, CloudEnvironmentRuntimeBridge(initialHub = remote))
                suspend fun healthy() = awaitMarker {
                    clients.clients.value[StdioServer]?.takeIf { it.state.value == McpClientState.Healthy }
                }
                try {
                    val first = fixture.withEnvironmentB { wire, generation ->
                        val client = healthy()
                        assertTrue(remote.liveSessions.isEmpty())
                        assertEquals(generation, client.catalog?.generation)
                        assertEquals(setOf("probe", "wait"), client.listTools().map { it.toolName }.toSet())
                        val key = StdioMcpDirectory(remote).key(EnvironmentB, generation)
                        val stored = checkNotNull(redis.connectStrings().async().get(key).awaitRedisCancellable())
                        assertFalse(FixtureCommandMarker in stored)
                        val result = client.call("probe", arguments("remote"))
                        assertEquals("environment-b:remote", result.content.first().jsonObject.getValue("text").jsonPrimitive.content)
                        coroutineScope {
                            val call = async { client.call("wait", arguments("remote-cancel")) }
                            val dispatch = withTimeout(10.seconds) { wire.calls.receive() }
                            fixture.awaitStdioStart("remote-cancel")
                            call.cancelAndJoin()
                            val cancel = withTimeout(10.seconds) { wire.cancels.receive() }
                            assertEquals(dispatch.callId, cancel.callId)
                            assertEquals(generation, cancel.generation)
                        }
                        coroutineScope {
                            val call = async { client.call("wait", arguments("remote-disconnect")) }
                            fixture.awaitStdioStart("remote-disconnect")
                            wire.drop.complete(Unit)
                            val failed = withTimeout(10.seconds) { call.await() }
                            assertEquals(true, failed.isError)
                            assertTrue("FAILED_DISCONNECTED_UNKNOWN_OUTCOME" in failed.content.toString())
                        }
                        withTimeout(10.seconds) { client.state.first { it == StdioEnvironmentOffline } }
                        assertEquals(2, client.listTools().size)
                        client
                    }
                    fixture.withEnvironmentB { _, generation ->
                        val replacement = healthy()
                        assertEquals(generation, replacement.catalog?.generation)
                        assertNotEquals(first.catalog?.generation, generation)
                        assertEquals(true, first.call("probe", arguments("stale")).isError)
                        val result = replacement.call("probe", arguments("new-generation"))
                        assertEquals("environment-b:new-generation", result.content.first().jsonObject.getValue("text").jsonPrimitive.content)
                        assertEquals(listOf("remote-cancel", "remote-disconnect"), fixture.stdioStarts().map {
                            it.getValue("label").jsonPrimitive.content
                        })
                    }
                } finally {
                    withContext(NonCancellable) {
                        scope.coroutineContext.job.cancelAndJoin()
                        clients.close()
                    }
                }
                assertEquals(0, redis.bus.activeSubscriberCount)
            }
        }
    }

    test("native AgentCli invoked by A materializes B's image under the caller's Home") {
        // :app-cli is a Native executable, not on the backend's JVM test classpath.
        val cliBinary = requireCloudTestCli()
        val executable = File(cliBinary).canonicalFile
        check(executable.canExecute()) { "KODEX_TEST_CLOUD_CLI must point to a built native kodex executable" }
        withMcpFixture(adminPool(), sharedRedis()) { fixture ->
            fixture.withEnvironmentB { _, _ ->
                val terminalOps = CloudTerminalOperations(
                    fixture.handle.environmentHub,
                    checkNotNull(fixture.handle.environmentHub.terminalStore),
                    fixture.database,
                )
                val callerHost = AgentCliHostKey(
                    agentId = checkNotNull(fixture.gateway.agentId),
                    invocationId = fixture.gateway.invocationId.orEmpty(),
                    environmentId = EnvironmentA,
                )
                suspend fun runCli(args: String): String {
                    val output = terminalOps.spawn(
                        host = callerHost,
                        body = io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest(
                            environmentName = EnvironmentA.value,
                            // The CLI reads non-TTY stdin to EOF. These invocations have no stdin input.
                            command = "unset KODEX_LAUNCHER_BIN; KODEX_HOME=\"\$PWD\" exec ${shellQuote(executable.path)} $args </dev/null",
                            cwd = fixture.aHome.absolutePath,
                            timeoutSeconds = 10L,
                            tty = false,
                            login = false,
                        ),
                    )
                    assertEquals(io.github.stream29.kodex.rpc.models.TerminalLifecycle.Exited(0), output.lifecycle, "Native CLI did not exit: ${output.output}")
                    return output.output.trim()
                }
                for (args in listOf("mcp list", "mcp status $StdioServer")) {
                    val summary = runCli(args)
                    assertTrue(StdioServer in summary && EnvironmentB.value in summary)
                    assertTrue(FixtureCommandMarker in summary)
                }
                val result = Json.decodeFromString<CallToolResult>(
                    runCli("$StdioServer probe --json ${shellQuote(arguments("native-cli").toString())}"),
                )
                assertEquals("environment-b:native-cli", result.content.first().jsonObject.getValue("text").jsonPrimitive.content)
                val image = result.content.last().jsonObject
                assertEquals("image_file", image.getValue("type").jsonPrimitive.content)
                assertEquals("image/png", image.getValue("mimeType").jsonPrimitive.content)
                assertFalse(image.containsKey("data"))
                val saved = File(image.getValue("path").jsonPrimitive.content).canonicalFile
                val expectedKodexHome = synchronized(fixture.handle.environmentHub.stateLock) {
                    checkNotNull(fixture.handle.environmentHub.liveSessions[EnvironmentA]).kodexHome
                }
                try {
                    assertEquals(File(expectedKodexHome, "media/mcp/$StdioServer").canonicalFile, saved.parentFile)
                    assertContentEquals(Pixel, saved.readBytes())
                    assertFalse(fixture.bHome.resolve("media").exists())
                } finally {
                    saved.delete()
                }
            }
        }
    }
}

private fun arguments(label: String) = buildJsonObject { put("label", label) }

private fun shellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"

private suspend fun GlobalBusiness.awaitMcpState(server: String, state: McpClientState) =
    withTimeout(10.seconds) {
        getMcpServersFlow().first { snapshot -> snapshot.any { it.serverName == server && it.connection == state } }
    }.single { it.serverName == server }

private suspend fun assertHttpProbe(cli: TestCloudCliCommands, label: String) {
    val result = cli.callMcpTool(HttpServerName, "probe", arguments(label))
    assertNotEquals(true, result.isError)
    assertEquals("cloud-http:$label", result.content.single().jsonObject.getValue("text").jsonPrimitive.content)
}

private suspend fun <T : Any> awaitMarker(read: () -> T?): T = withTimeout(10.seconds) {
    var value = read()
    while (value == null) {
        delay(20)
        value = read()
    }
    value
}

private class McpFixture(
    val database: io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase,
    val handle: CloudBackendHandle,
    val gateway: RemoteEnvironmentExecutionGateway,
    val mcpState: GlobalBusiness,
    val settings: BackendSettings,
    val cli: TestCloudCliCommands,
    val aHome: File,
    val bHome: File,
    private val bToken: String,
    private val httpClient: HttpClient,
    private val baseWs: String,
) {
    fun stdioStarts(): List<JsonObject> = bHome.resolve("started.jsonl").takeIf(File::isFile)?.readLines().orEmpty()
        .mapNotNull { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }

    suspend fun awaitStdioStart(label: String) =
        awaitMarker { stdioStarts().singleOrNull { it.getValue("label").jsonPrimitive.content == label } }
            .getValue("id")

    suspend fun <T> withEnvironmentB(
        block: suspend (StdioControlWire, ConnectionGeneration) -> T,
    ): T = coroutineScope {
        val wire = StdioControlWire()
        val relay = wire.start(httpClient, baseWs, bToken)
        try {
            val backendUrl = "http://127.0.0.1:${relay.engine.resolvedConnectors().single().port}"
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl, bToken, EnvironmentB, "Environment B",
                    allowInsecureLoopback = true,
                ),
                httpClient = httpClient,
                protocolVersion = TestBusinessProtocolVersion,
            )
            try {
                daemon.start()
                val state = assertIs<ClientAgentSessionState.Connected>(
                    daemon.state.first { it is ClientAgentSessionState.Connected },
                )
                val sync = withTimeout(10.seconds) { wire.sync.await() }
                val firstPush = withTimeout(10.seconds) { wire.firstPush.await() }
                assertEquals(state.generation, sync.generation)
                assertEquals(setOf(StdioServer), sync.servers.keys)
                assertEquals(state.generation, firstPush.generation)
                assertEquals(sync.revision, firstPush.revision)
                assertEquals(setOf(StdioServer), firstPush.servers.keys)
                val projection = mcpState.awaitMcpState(StdioServer, McpClientState.Initializing)
                assertEquals("Fixture on B", projection.description)
                assertEquals(EnvironmentB.value, projection.stdioEnvironmentId)
                assertTrue(FixtureCommandMarker in (projection.stdioCommand ?: ""))
                assertFalse(FixtureCommandMarker in sync.toString())
                wire.publish.complete(Unit)
                mcpState.awaitMcpState(StdioServer, McpClientState.Healthy)
                block(wire, state.generation)
            } finally {
                withContext(NonCancellable) { daemon.shutdown("MCP E2E cleanup") }
            }
        } finally {
            relay.stop(0, 1_000)
        }
    }
}

private suspend fun withMcpFixture(
    adminPool: CloudPostgresAdminPool,
    sharedRedis: CloudSharedRedisFixture,
    block: suspend CoroutineScope.(McpFixture) -> Unit,
) = withTimeout(75.seconds) {
    val root = Files.createTempDirectory("kodex-remote-stdio-e2e-").toFile()
    val httpMcp = startHttpMcp()
    try {
        val aHome = root.resolve("environment-a").apply { mkdir() }
        val bHome = root.resolve("environment-b").apply { mkdir() }
        bHome.resolve("host.txt").writeText("environment-b")
        bHome.resolve("pixel.png").writeBytes(Pixel)
        val script = bHome.resolve("remote-stdio-mcp.py")
        checkNotNull(McpFixture::class.java.getResourceAsStream("/remote-stdio-mcp.py")).use { input ->
            script.outputStream().use { input.copyTo(it) }
        }
        withStage404LiveServer(
            env = adminPool.postgres,
            protocolVersion = TestBusinessProtocolVersion,
            adminPool = adminPool,
            sharedRedis = sharedRedis,
            enableReadOnlyPool = false,
        ) { database, tokens, services, handle, httpClient, baseHttp, baseWs ->
            val aToken = tokens.createToken("MCP caller node", TokenRole.EnvironmentAgent, EnvironmentA)
            val bToken = tokens.createToken("MCP stdio node", TokenRole.EnvironmentAgent, EnvironmentB)
            tokens.upsertEnvironment(EnvironmentB, "Environment B", OsPlatform.Linux, "env-b")
            val global = services.global
            val settings = global.getSettings()
            assertTrue(global.compareAndSetSettings(settings, settings.copy(mcpServers = mapOf(
                StdioServer to McpServerConfiguration.Stdio(
                    command = "cd ${shellQuote(bHome.absolutePath)} && export MCP_FIXTURE_TOKEN='$FixtureCommandMarker' && exec python3 ${shellQuote(script.name)}",
                    environmentId = EnvironmentB.value,
                    description = "Fixture on B",
                ),
                HttpServerName to McpServerConfiguration.StreamableHttp(
                    url = "http://127.0.0.1:${httpMcp.address.port}/mcp",
                ),
            ))))
            val configured = global.getSettings()
            val persisted = assertIs<McpServerConfiguration.Stdio>(configured.mcpServers.getValue(StdioServer))
            assertTrue(FixtureCommandMarker in persisted.command)
            assertTrue(FixtureCommandMarker in Json.encodeToString(global.getMcpServers()))
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(baseHttp, aToken.plaintextToken, EnvironmentA, "Environment A", allowInsecureLoopback = true),
                httpClient = httpClient,
                protocolVersion = TestBusinessProtocolVersion,
            )
            try {
                daemon.start()
                val connected = assertIs<ClientAgentSessionState.Connected>(
                    daemon.state.first { it is ClientAgentSessionState.Connected },
                )
                val caller = cloudResponsesSettings(EnvironmentA.value, aHome.absolutePath)
                val callerAgentId = services.sessionRepository.create(caller.cwd, caller.runner.providerConfig)
                val callerOwner = checkNotNull(services.sessionRepository.openAgent(callerAgentId))
                val registry = checkNotNull(handle.agentCliRegistry)
                val key = AgentCliHostKey(callerAgentId, callerOwner.runtime.invocationId, EnvironmentA, connected.generation)
                val bearer = registry.issue(key)
                val turns = services.sessionRepository.turnStore
                val lease = TurnLeaseId("mcp-fixture-host")
                turns.startTurn(callerAgentId, lease)
                val heartbeat = launch {
                    while (true) {
                        delay(1.seconds)
                        turns.heartbeatTurn(callerAgentId, lease)
                    }
                }
                try {
                    withTestBearerBusiness(baseHttp, bearer.plaintextToken, protocolVersion = TestBusinessProtocolVersion) { ports ->
                        val gateway = RemoteEnvironmentExecutionGateway(
                            hub = handle.environmentHub,
                            environmentId = EnvironmentA,
                            agentId = callerAgentId,
                            invocationId = callerOwner.runtime.invocationId,
                        )
                        val cli = TestCloudCliCommands(httpClient, baseHttp, bearer.plaintextToken, TestBusinessProtocolVersion)
                        block(McpFixture(
                            database, handle, gateway, ports.global, configured, cli, aHome, bHome,
                            bToken.plaintextToken, httpClient, baseWs,
                        ))
                    }
                } finally {
                    withContext(NonCancellable) {
                        heartbeat.cancelAndJoin()
                        turns.releaseAndWake(callerAgentId, lease)
                    }
                }
            } finally {
                // Disconnecting A also revokes the bearer scoped to this generation.
                withContext(NonCancellable) { daemon.shutdown("MCP E2E cleanup") }
            }
        }
    } finally {
        httpMcp.stop(0)
        root.deleteRecursively()
    }
}

/** Only delays B's first push, so Initializing is observable without racing the real daemon. */
private class StdioControlWire {
    val sync = CompletableDeferred<EnvironmentControlFrame.McpStdioConfigSync>()
    val firstPush = CompletableDeferred<EnvironmentControlFrame.McpStdioStatePush>()
    val publish = CompletableDeferred<Unit>()
    val drop = CompletableDeferred<Unit>()
    val calls = Channel<EnvironmentControlFrame.DispatchCall>(Channel.UNLIMITED)
    val cancels = Channel<EnvironmentControlFrame.CancelCall>(Channel.UNLIMITED)
    val results = Channel<EnvironmentControlFrame.CallResult>(Channel.UNLIMITED)

    fun start(httpClient: HttpClient, baseWs: String, token: String) =
        embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                webSocket(AgentConnectWebSocketPath) {
                    if (drop.isCompleted) return@webSocket
                    val peer = this
                    val upstream = httpClient.webSocketSession("$baseWs$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    try {
                        coroutineScope {
                            val toCloud = launch {
                                for (frame in peer.incoming) {
                                    when (val control = frame.controlFrame()) {
                                        is EnvironmentControlFrame.McpStdioStatePush -> {
                                            if (firstPush.complete(control)) publish.await()
                                        }
                                        is EnvironmentControlFrame.CallResult -> results.send(control)
                                        else -> Unit
                                    }
                                    upstream.send(frame)
                                }
                            }
                            val cut = launch { drop.await(); upstream.cancel() }
                            try {
                                for (frame in upstream.incoming) {
                                    when (val control = frame.controlFrame()) {
                                        is EnvironmentControlFrame.McpStdioConfigSync -> sync.complete(control)
                                        is EnvironmentControlFrame.DispatchCall -> {
                                            if ((control.operation as? EnvironmentOperation.McpCallTool)?.toolName == "wait") {
                                                calls.send(control)
                                            }
                                        }
                                        is EnvironmentControlFrame.CancelCall -> cancels.send(control)
                                        else -> Unit
                                    }
                                    peer.send(frame)
                                }
                            } finally {
                                toCloud.cancel()
                                cut.cancel()
                            }
                        }
                    } finally {
                        upstream.cancel()
                    }
                }
            }
        }.start(wait = false)

    private fun Frame.controlFrame(): EnvironmentControlFrame? = (this as? Frame.Text)?.let {
        EnvironmentControlJson.decodeFromString(EnvironmentControlFrame.serializer(), it.readText())
    }
}

/** Stateless Streamable HTTP MCP peer, deliberately sharing the tool name with stdio. */
internal fun startHttpMcp(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
    createContext("/mcp") { exchange ->
        exchange.use {
            if (it.requestMethod != "POST") {
                it.sendResponseHeaders(405, -1)
                return@createContext
            }
            val request = Json.parseToJsonElement(it.requestBody.bufferedReader().readText()).jsonObject
            val id = request["id"]
            if (id == null) {
                it.sendResponseHeaders(202, -1)
                return@createContext
            }
            val result = when (request.getValue("method").jsonPrimitive.content) {
                "initialize" -> {
                    val version = request.getValue("params").jsonObject.getValue("protocolVersion")
                    """{"protocolVersion":$version,"capabilities":{"tools":{}},"serverInfo":{"name":"http-fixture","version":"1"}}"""
                }
                "tools/list" -> """{"tools":[{"name":"probe","inputSchema":{"type":"object"}}]}"""
                "tools/call" -> {
                    val label = request.getValue("params").jsonObject.getValue("arguments").jsonObject.getValue("label")
                    val text = buildJsonObject { put("type", "text"); put("text", "cloud-http:${label.jsonPrimitive.content}") }
                    """{"content":[$text]}"""
                }
                else -> error("Unexpected HTTP MCP request: $request")
            }
            val bytes = """{"jsonrpc":"2.0","id":$id,"result":$result}""".encodeToByteArray()
            it.responseHeaders.set("Content-Type", "application/json")
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.write(bytes)
        }
    }
    start()
}
