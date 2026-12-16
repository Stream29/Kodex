package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpV1Bridge
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.decodeAcpBinaryFrame
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.decompressBlock
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val processAgent = AgentId(73)
private const val Invocation = "replica-prompt"

private fun replicaHub(store: PostgresDeviceTokenStore, redis: SharedRedisClient, namespace: String, role: String) =
    EnvironmentConnectionHub(
        store, redis = redis, bus = redis.bus, namespace = namespace, replicaId = role,
        backendUrlProvider = { "https://backend.invalid" },
        agentCliRegistry = AgentCliCredentialRegistry(redis, namespace, role),
    )

/** The parent owns the schema and Redis namespace. Neither child borrows a second test slot. */
internal object EnvironmentReplicaProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val (role, schema, namespace, ready) = args
        val pg = requireCloudTestPostgres()
        val config = pg.config.copy(
            schema = schema, appPool = PostgresPoolConfig("replica-$role", maximumPoolSize = 2, minimumIdle = 0),
        )
        runBlocking {
            PostgresDatabase.open(config, pg.credentials).use { database ->
                openCloudSharedRedis().use { fixture ->
                    fixture.withBorrowedRedis { redis ->
                        val store = PostgresDeviceTokenStore(database)
                        val hub = replicaHub(store, redis, namespace, role)
                        val server = embeddedServer(
                            Jetty, configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
                        ) {
                            if (role == "ws") {
                                install(ServerWebSockets)
                                routing {
                                    webSocket(AgentConnectWebSocketPath) {
                                        val raw = checkNotNull(call.request.headers[HttpHeaders.Authorization]).removePrefix("Bearer ")
                                        val auth = withContext(database.ioDispatcher) { checkNotNull(store.verifyTokenContext(raw)) }
                                        hub.handleAgentWebSocket(this, auth)
                                    }
                                }
                            } else {
                                workspaceAgentAuth()
                                routing { installCloudAgentFileTransferRoutes(hub.fileTransfers) }
                            }
                        }
                        try {
                            server.start(wait = false)
                            val port = server.engine.resolvedConnectors().single().port
                            File(ready).writeText("$port\n")
                            // EOF follows parent death too. Only the WS owner may initiate remote close.
                            while (withContext(Dispatchers.IO) { System.`in`.read() } != -1) {
                                check(role == "ws")
                                val generation = checkNotNull(hub.activeGeneration(workspaceTestAlpha)).value
                                val env = workspaceTestAlpha.value
                                assertTrue(hub.acp.hasLiveBridge(processAgent, Invocation, env, generation))
                                assertFalse(hub.acp.hasLiveBridge(processAgent, "stale", env, generation))
                                hub.acp.closeAgent(processAgent)
                            }
                        } finally {
                            server.stop(0, 1_000)
                            hub.closeAll()
                        }
                    }
                }
            }
        }
    }
}

private suspend fun IsolatedCloudStorageLease.withReplica(role: String, block: suspend (Int, Process) -> Unit) {
    val ready = tempDir.resolve("$role.port")
    val child = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").absolutePath, "-XX:ActiveProcessorCount=2", "-Xmx192m",
        "-cp", checkNotNull(System.getProperty("kodex.test.backend-classpath")),
        EnvironmentReplicaProcess::class.java.name, role, schema, turnKeyPrefix, ready.absolutePath,
    ).redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val port = withTimeout(30.seconds) {
            while (!ready.exists() || !ready.readText().endsWith('\n')) {
                check(child.isAlive) { "$role replica exited before readiness: ${child.exitValue()}" }
                delay(20)
            }
            ready.readText().trim().toInt()
        }
        block(port, child)
    } finally {
        child.outputStream.close()
        if (!child.waitFor(10, TimeUnit.SECONDS)) {
            child.destroyForcibly()
            check(child.waitFor(5, TimeUnit.SECONDS)) { "$role replica did not terminate" }
            error("$role replica did not shut down on EOF")
        }
    }
    assertEquals(0, child.exitValue(), "$role replica failed")
}

val environmentReplicaProcessTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("independent WS, worker and HTTP JVMs relay VFS, commands and ACP across Redis windows") {
        withIsolatedCloudStorage(prefix = "replicas") { lease ->
            withContext(Dispatchers.IO) {
                lease.withReplica("ws") { wsPort, owner ->
                    lease.withReplica("http") { httpPort, http ->
                        assertEquals(3, setOf(ProcessHandle.current().pid(), owner.pid(), http.pid()).size)
                        val store = PostgresDeviceTokenStore(lease.database)
                        val token = store.createToken("replica-daemon", TokenRole.EnvironmentAgent, workspaceTestAlpha)
                        val worker = replicaHub(store, lease.redis, lease.turnKeyPrefix, "worker")
                        try {
                            HttpClient(CIO) {
                                install(ClientWebSockets)
                                defaultRequest { url("http://127.0.0.1:$httpPort") }
                            }.use { client ->
                                withTimeout(90.seconds) {
                                    client.webSocket(
                                        "ws://127.0.0.1:$wsPort$AgentConnectWebSocketPath",
                                        { bearerAuth(token.plaintextToken) },
                                    ) {
                                        val id = workspaceTestAlpha
                                        sendControl(EnvironmentControlFrame.AgentHello(
                                            TestBusinessProtocolVersion, worker.backendInstanceId, id, id.value,
                                            OsPlatform.Linux, id.value, FixtureKodexHome,
                                        ))
                                        val generation = assertIs<EnvironmentControlFrame.BackendWelcome>(receiveControl()).connectionGeneration
                                        while (worker.activeGeneration(id) != generation) delay(10)
                                        worker.refreshEnvironments()
                                        val remote = worker.listEnvironments().single { it.environmentId == id }
                                        assertEquals(EnvironmentStatus.Online, remote.status)
                                        assertEquals(generation, remote.connectionGeneration)
                                        assertEquals(FixtureKodexHome, worker.kodexHome(id))
                                        assertTrue(worker.liveSessions.isEmpty())
                                        relayCommands(worker, generation)
                                        relayFiles(worker, client, lease.tempDir)
                                        relayAcp(worker, generation, owner)
                                    }
                                }
                            }
                        } finally {
                            worker.closeAll()
                        }
                    }
                }
            }
        }
    }
}

private suspend fun DefaultClientWebSocketSession.nextReplicaFrame(): Frame {
    for (frame in incoming) {
        if (frame is Frame.Text) {
            when (val message = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(frame.readText())) {
                is EnvironmentControlFrame.Heartbeat -> sendControl(message)
                is EnvironmentControlFrame.McpStdioConfigSync -> Unit
                else -> return frame
            }
        } else return frame
    }
    error("Daemon socket closed before the expected frame")
}

private suspend inline fun <reified T : EnvironmentControlFrame> DefaultClientWebSocketSession.controlFromOwner(): T =
    assertIs<T>(EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(assertIs<Frame.Text>(nextReplicaFrame()).readText()))

private suspend fun DefaultClientWebSocketSession.relayCommands(worker: EnvironmentConnectionHub, generation: ConnectionGeneration) =
    coroutineScope {
        val id = workspaceTestAlpha
        val kill = EnvironmentOperation.KillTerminal(EnvironmentTerminalRef.random())
        val pending = async { worker.dispatchCall(id, kill) }
        val dispatched = dispatch(kill)
        assertEquals(generation, dispatched.generation)
        reply(dispatched, EnvironmentOperationResult.KillTerminalAccepted)
        assertEquals(RemoteCallState.Succeeded(EnvironmentOperationResult.KillTerminalAccepted), pending.await())

        val probe = async { worker.dispatchCall(id, EnvironmentOperation.ProbeShells) }
        val received = dispatch(EnvironmentOperation.ProbeShells)
        probe.cancelAndJoin()
        val cancelled = controlFromOwner<EnvironmentControlFrame.CancelCall>()
        assertEquals(received.callId, cancelled.callId)
        assertEquals(generation, cancelled.generation)
        sendControl(EnvironmentControlFrame.CallResult(cancelled.callId, generation, EnvironmentCallOutcome.Cancelled()))
    }

private suspend fun DefaultClientWebSocketSession.relayFiles(worker: EnvironmentConnectionHub, client: HttpClient, dir: File) =
    coroutineScope {
        val id = workspaceTestAlpha
        val gateway = RemoteEnvironmentExecutionGateway(worker, id)
        val redis = worker.redis.connectStrings().async()
        val bytes = Random(73).nextBytes(8 * 1024 * 1024 + 17)
        val length = bytes.size.toLong()
        val sha = fixtureSha256(bytes)
        val stat = fixtureFileStat("/data", length)
        val file = dir.resolve("received")
        val resume = CompletableDeferred<Unit>()
        val read = async {
            file.outputStream().use { sink ->
                gateway.readFileStream("/data", maxBytes = length) { chunk, count ->
                    resume.await()
                    sink.write(chunk, 0, count)
                }
            }
        }
        val request = nextDispatch()
        val transfer = assertIs<EnvironmentOperation.ReadFile>(request.operation).transferId
        val push = async { client.pushFileBytes(id, transfer, bytes) }
        val stream = "${worker.namespace}:chunks:file:$transfer"
        while (redis.xlen(stream).awaitRedisCancellable() < RedisBoundedByteStream.MaxChunks) {
            check(!push.isCompleted && !read.isCompleted) { "Transfer ended before the blocked sink filled a window" }
            delay(5)
        }
        assertEquals(RedisBoundedByteStream.MaxChunks.toLong(), redis.xlen(stream).awaitRedisCancellable())
        val queued = redis.hget("${worker.namespace}:bytes:file:$transfer", "bytes").awaitRedisCancellable()
        assertTrue(queued.toInt() in 1..4 * 1024 * 1024)
        assertFalse(push.isCompleted)
        resume.complete(Unit)
        assertEquals(HttpStatusCode.NoContent, push.await().status)
        assertEquals(HttpStatusCode.Gone, client.pushFileBytes(id, transfer, byteArrayOf()).status)
        val completed = FileReadOutcome.Completed(stat, length, sha)
        reply(request, completed)
        assertEquals(completed, assertIs<RemoteExecutionResult.Success<FileReadOutcome>>(read.await()).value)
        assertContentEquals(bytes, file.readBytes())

        val write = async {
            gateway.writeFileStream("/data", FileWriteCondition.Overwrite, contentLength = length) {
                file.inputStream().toByteReadChannel()
            }
        }
        val pull = nextDispatch()
        val uri = "$AgentFileTransferPathPrefix/${assertIs<EnvironmentOperation.WriteFile>(pull.operation).transferId}"
        val response = client.get(uri) { bearerAuth(id.value) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(length.toString(), response.headers[HttpHeaders.ContentLength])
        assertContentEquals(bytes, response.bodyAsBytes())
        assertEquals(HttpStatusCode.Gone, client.get(uri) { bearerAuth(id.value) }.status)
        val written = FileWriteOutcome.Written(stat, length, sha)
        reply(pull, written)
        assertEquals(written, assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(write.await()).value)
    }

private suspend fun DefaultClientWebSocketSession.relayAcp(
    worker: EnvironmentConnectionHub, generation: ConnectionGeneration, owner: Process,
) = coroutineScope {
    val env = workspaceTestAlpha.value
    val provider = HubAcpEnvironmentBridgeProvider(CloudEnvironmentRuntimeBridge(initialHub = worker))
    val opening = async { provider.openTransport(env, "fixture", emptyList(), processAgent, Invocation) }
    val open = controlFromOwner<EnvironmentControlFrame.AcpBridgeOpen>()
    val bridge = open.bridgeId
    sendControl(EnvironmentControlFrame.AcpBridgeStatePush(generation, bridge, AcpBridgeState.Ready))
    val transport = assertIs<RedisAcpTransport>(opening.await().second)
    assertEquals(bridge, transport.bridgeId)
    val redis = worker.redis.connectStrings().async()
    val inbound = "acp:$bridge:d2c"
    var sent = 0
    suspend fun chunk(data: ByteArray) {
        send(Frame.Binary(true, encodeAcpBinaryFrame(generation, bridge, AcpBinaryEncoding.Identity, data)))
        sent++
        // Pace the synthetic daemon by actual acceptance, including before the first newline.
        if (sent % 32 == 0) {
            while (true) {
                assertTrue(transport.isOpen, "Bridge closed after $sent chunks")
                val counters = redis.hmget("${worker.namespace}:bytes:$inbound", "seq", "bytes").awaitRedisCancellable()
                assertTrue(counters[1].value.toInt() in 0..4 * 1024 * 1024)
                if (counters[0].value.toInt() >= sent) break
                delay(1)
            }
        }
    }
    suspend fun rpc(method: String): String {
        val frame = assertIs<Frame.Binary>(nextReplicaFrame())
        val decoded = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(frame.data)).frame
        assertEquals(bridge, decoded.bridgeId)
        assertEquals(generation, decoded.generation)
        val payload = when (decoded.encoding) {
            AcpBinaryEncoding.Identity -> decoded.payload
            AcpBinaryEncoding.Zlib -> decompressBlock(decoded.payload, ZlibFormat.Zlib, AcpStreamMaxChunkBytes)
        }
        val request = Json.parseToJsonElement(payload.decodeToString()).jsonObject
        assertEquals(method, request["method"]?.jsonPrimitive?.content)
        return request["id"].toString()
    }
    suspend fun result(id: String, json: String) {
        chunk("{\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":$json}\n".encodeToByteArray())
    }
    AcpV1Bridge(this, transport).use { protocol ->
        val session = async {
            protocol.ensureInitialized()
            protocol.newSession("/fixture")
        }
        result(rpc("initialize"), """{"protocolVersion":1}""")
        result(rpc("session/new"), """{"sessionId":"s"}""")
        assertEquals("s", session.await().externalSessionId)
        val first = async { protocol.compactNative("s") }
        val prompt = rpc("session/prompt")
        val prefix = "{\"jsonrpc\":\"2.0\",\"id\":$prompt,\"result\":{\"padding\":\"".encodeToByteArray()
        val suffix = "\",\"stopReason\":\"end_turn\"}}".encodeToByteArray()
        val fill = ByteArray(AcpStreamMaxChunkBytes) { 'x'.code.toByte() }
        assertEquals(32 * 1024 * 1024, AcpStreamMaxLineBytes)
        chunk(fill.copyOf().also { prefix.copyInto(it) })
        repeat(AcpStreamMaxLineBytes / fill.size - 2) { chunk(fill) }
        chunk(fill.copyOf().also { suffix.copyInto(it, it.size - suffix.size) })
        chunk(byteArrayOf(10))
        assertEquals("end_turn", first.await().stopReason)
        val next = async { protocol.compactNative("s") }
        val pending = rpc("session/prompt")
        transport.sendLine("""{"jsonrpc":"2.0","method":"session/cancel","params":{"sessionId":"s"}}""")
        rpc("session/cancel")
        result(pending, """{"stopReason":"cancelled"}""")
        assertEquals("cancelled", next.await().stopReason)
        while (redis.xlen("${worker.namespace}:chunks:$inbound").awaitRedisCancellable() > 0) delay(1)
        owner.outputStream.apply { write(1); flush() }
        assertEquals(bridge, controlFromOwner<EnvironmentControlFrame.AcpBridgeClose>().bridgeId)
        transport.closed.await()
        assertFalse(provider.hasLiveBridge(processAgent, Invocation, env, generation.value))
    }
}
