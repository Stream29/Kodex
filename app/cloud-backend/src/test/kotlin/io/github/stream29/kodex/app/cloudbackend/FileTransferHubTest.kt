package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds

private suspend fun withFileReplicas(
    block: suspend DefaultClientWebSocketSession.(RemoteEnvironmentExecutionGateway, HttpClient) -> Unit,
) {
    withWorkspaceHttp { ws ->
        createClient { install(ClientWebSockets) }.workspacePeer(ws, workspaceTestAlpha) {
            SharedRedisClient.open(ws.redis.config).use { businessRedis ->
                val business = workspaceHub(businessRedis, ws.namespace, "business", ws.tokenStore)
                try {
                    assertEquals(FixtureKodexHome, business.kodexHome(workspaceTestAlpha))
                    SharedRedisClient.open(ws.redis.config).use { httpRedis ->
                        val transfers = FileTransferHub(
                            RedisBoundedByteStream(httpRedis, httpRedis.bus, ws.namespace, "http"),
                            EnvironmentOwnerDirectory(httpRedis, ws.namespace, ws.config.deadTimeoutMillis),
                        )
                        val server = embeddedServer(
                            Jetty, configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } },
                        ) {
                            workspaceAgentAuth()
                            routing { installCloudAgentFileTransferRoutes(transfers) }
                        }
                        try {
                            server.start(wait = false)
                            val port = server.engine.resolvedConnectors().single().port
                            HttpClient(CIO) { defaultRequest { url("http://127.0.0.1:$port") } }.use { http ->
                                block(RemoteEnvironmentExecutionGateway(business, workspaceTestAlpha), http)
                            }
                        } finally {
                            server.stop(0, 1_000)
                        }
                    }
                } finally {
                    business.closeAll()
                }
            }
        }
    }
}

val fileTransferHubTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("short-lived transfer expires even if the daemon never opens HTTP") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.workspacePeer(hub, id) {
                val transfers = FileTransferHub(
                    RedisBoundedByteStream(hub.redis, hub.bus, hub.namespace, hub.replicaId), hub.owners, 200.milliseconds,
                )
                lateinit var transferId: String
                val result = transfers.openReadStream(id, null, dispatch = {
                    transferId = it.transferId
                    awaitCancellation()
                }) { _, _ -> error("No body expected") }
                assertIs<RemoteExecutionResult.Failure>(result)
                assertEquals(RedisBoundedByteStream.Claim.Gone, hub.fileTransfers.claim(transferId, id, FileTransferDirection.AgentPush))
            }
        }
    }

    test("empty, text and above-WS-limit bytes round-trip over PUT and GET; auth and replay do not consume another slot") {
        withFileReplicas { gateway, client ->
            val id = workspaceTestAlpha
            val bodies = listOf(byteArrayOf(), "streaming hello".encodeToByteArray(), ByteArray(17 * 1024 * 1024) { (it * 31).toByte() })
            for (bytes in bodies) {
                coroutineScope {
                    val sha = fixtureSha256(bytes)
                    val stat = fixtureFileStat("/x", bytes.size.toLong())
                    val read = async { gateway.readFileBytes("/x", bytes.size.toLong()) }
                    val readCall = nextDispatch()
                    val readOp = assertIs<EnvironmentOperation.ReadFile>(readCall.operation)
                    assertEquals(HttpStatusCode.MethodNotAllowed, client.get("$AgentFileTransferPathPrefix/${readOp.transferId}") {
                        bearerAuth(id.value)
                    }.status)
                    assertEquals(HttpStatusCode.Forbidden, client.pushFileBytes(workspaceTestBeta, readOp.transferId, byteArrayOf()).status)
                    val push = client.pushFileBytes(id, readOp.transferId, bytes)
                    assertEquals(HttpStatusCode.NoContent, push.status)
                    assertEquals("no-store", push.headers[HttpHeaders.CacheControl])
                    assertEquals(HttpStatusCode.Gone, client.pushFileBytes(id, readOp.transferId, byteArrayOf()).status)
                    assertFalse(read.isCompleted)
                    reply(readCall, FileReadOutcome.Completed(stat, bytes.size.toLong(), sha))
                    assertContentEquals(bytes, assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(read.await()).value.bytes)

                    val write = async { gateway.writeFileBytes("/x", bytes, FileWriteCondition.Overwrite) }
                    val writeCall = nextDispatch()
                    val writeOp = assertIs<EnvironmentOperation.WriteFile>(writeCall.operation)
                    val uri = "$AgentFileTransferPathPrefix/${writeOp.transferId}"
                    val wrong = client.get(uri) { bearerAuth(workspaceTestBeta.value) }
                    assertEquals(HttpStatusCode.Forbidden, wrong.status)
                    val pulled = client.get(uri) { bearerAuth(id.value) }
                    assertEquals(HttpStatusCode.OK, pulled.status)
                    assertEquals(bytes.size.toString(), pulled.headers[HttpHeaders.ContentLength])
                    assertEquals("no-store", pulled.headers[HttpHeaders.CacheControl])
                    assertContentEquals(bytes, pulled.bodyAsBytes())
                    assertEquals(HttpStatusCode.Gone, client.get(uri) { bearerAuth(id.value) }.status)
                    reply(writeCall, FileWriteOutcome.Written(stat, bytes.size.toLong(), sha))
                    assertEquals(
                        FileWriteOutcome.Written(stat, bytes.size.toLong(), sha),
                        assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(write.await()).value,
                    )
                }
            }
        }
    }

    test("range reads and a late IfMatch conflict keep their VFS semantics across replicas") {
        withFileReplicas { gateway, client ->
            coroutineScope {
                val bytes = "cde".encodeToByteArray()
                val stat = fixtureFileStat("/x", 8)
                val read = async { gateway.readFileBytes("/x", 8, offset = 2, length = 3) }
                val command = nextDispatch()
                val op = assertIs<EnvironmentOperation.ReadFile>(command.operation)
                assertEquals(2L, op.offset)
                assertEquals(3L, op.length)
                assertEquals(HttpStatusCode.NoContent, client.pushFileBytes(workspaceTestAlpha, op.transferId, bytes).status)
                reply(command, FileReadOutcome.Completed(stat, 3, fixtureSha256(bytes)))
                assertContentEquals(bytes, assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(read.await()).value.bytes)

                val condition = FileWriteCondition.IfMatch(fixtureSha256(bytes))
                val write = async { gateway.writeFileBytes("/x", bytes, condition, maxBytes = 100) }
                val request = nextDispatch()
                val writeOp = assertIs<EnvironmentOperation.WriteFile>(request.operation)
                assertEquals(condition, writeOp.condition)
                val response = client.get("$AgentFileTransferPathPrefix/${writeOp.transferId}") {
                    bearerAuth(workspaceTestAlpha.value)
                }
                assertEquals("3", response.headers[HttpHeaders.ContentLength])
                assertContentEquals(bytes, response.bodyAsBytes())
                val conflict = FileWriteOutcome.Conflict(FileWriteConflictReason.RevisionMismatch, stat)
                reply(request, conflict)
                assertEquals(conflict, assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(write.await()).value)
            }
        }
    }

    test("Jetty GET aborts a committed response on source failure instead of sending a clean EOF") {
        withFileReplicas { gateway, client ->
            coroutineScope {
                val source = ByteChannel(autoFlush = true)
                val first = ByteArray(64 * 1024) { it.toByte() }
                val write = async { gateway.writeFileStream("/x", FileWriteCondition.Overwrite) { source } }
                val command = nextDispatch()
                val op = assertIs<EnvironmentOperation.WriteFile>(command.operation)
                val sending = async { source.writeFully(first) }
                client.prepareGet("$AgentFileTransferPathPrefix/${op.transferId}") {
                    bearerAuth(workspaceTestAlpha.value)
                }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertNull(response.headers[HttpHeaders.ContentLength])
                    val input = response.bodyAsChannel()
                    val received = ByteArray(first.size)
                    input.readFully(received)
                    assertContentEquals(first, received)
                    sending.await()
                    source.cancel(IOException("Source disappeared"))
                    val end = runCatching { input.awaitContent() }
                    assertTrue(end.isFailure || input.closedCause != null, "Client observed a clean EOF")
                }
                assertIs<RemoteExecutionResult.Failure>(write.await())
                val cancel = assertIs<EnvironmentControlFrame.CancelCall>(receiveControl())
                assertEquals(command.callId, cancel.callId)
                sendControl(EnvironmentControlFrame.CallResult(command.callId, command.generation, EnvironmentCallOutcome.Cancelled()))
            }
        }
    }

    test("read_media accepts 33 MiB and rejects files above 64 MiB across replicas") {
        withFileReplicas { gateway, client ->
            coroutineScope {
                val tool = createRemoteReadMediaTool({ RemoteWorkspaceTarget(workspaceTestAlpha, "/", gateway) })
                try {
                    suspend fun read(id: String) = assertIs<StableReadMedia>(
                        tool.handle(PendingReadMedia(id, arguments = ReadMediaToolArguments("image.png"))),
                    ).result
                    val limit = 64L * 1024 * 1024
                    val large = async { read("large") }
                    val request = nextDispatch()
                    val op = assertIs<EnvironmentOperation.ReadFile>(request.operation)
                    assertEquals(limit, op.maxBytes)
                    val bytes = Base64.decode(
                        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aEioAAAAASUVORK5CYII=",
                    ).copyOf(33 * 1024 * 1024)
                    val size = bytes.size.toLong()
                    assertEquals(HttpStatusCode.NoContent, client.pushFileBytes(workspaceTestAlpha, op.transferId, bytes).status)
                    reply(request, FileReadOutcome.Completed(fixtureFileStat("/image.png", size), size, fixtureSha256(bytes)))
                    assertIs<StableReadMediaResult.Success>(large.await())

                    val oversized = async { read("oversized") }
                    val rejected = nextDispatch()
                    assertEquals(limit, assertIs<EnvironmentOperation.ReadFile>(rejected.operation).maxBytes)
                    reply(rejected, FileReadOutcome.TooLarge(fixtureFileStat("/image.png", limit + 1)))
                    assertTrue(assertIs<StableReadMediaResult.Failure>(oversized.await()).message.contains("$limit-byte"))
                } finally {
                    tool.close()
                }
            }
        }
    }

    test("WS Completed is provisional; interrupted HTTP and digest mismatch never become successful reads") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.workspacePeer(hub, id) {
                coroutineScope {
                    val gateway = RemoteEnvironmentExecutionGateway(hub, id)
                    val bytes = "partial bytes".encodeToByteArray()
                    val sawPartialBody = CompletableDeferred<Unit>()
                    val read = async {
                        gateway.readFileStream("/x", maxBytes = 1024) { _, _ -> sawPartialBody.complete(Unit) }
                    }
                    val call = nextDispatch()
                    val operation = assertIs<EnvironmentOperation.ReadFile>(call.operation)
                    reply(call, FileReadOutcome.Completed(fixtureFileStat("/x", 512), 512, fixtureSha256(ByteArray(512))))
                    assertNull(withTimeoutOrNull(100.milliseconds) { read.await() })
                    val body = ByteChannel(autoFlush = true)
                    val cut = async {
                        runCatching {
                            client.put("$AgentFileTransferPathPrefix/${operation.transferId}") {
                                bearerAuth(id.value)
                                setBody(object : OutgoingContent.ReadChannelContent() {
                                    override val contentType = ContentType.Application.OctetStream
                                    override val contentLength = 512L
                                    override fun readFrom() = body
                                })
                            }
                        }
                    }
                    try {
                        body.writeFully(bytes)
                        sawPartialBody.await()
                    } finally {
                        body.cancel(IOException("Simulated network interruption"))
                    }
                    assertIs<RemoteExecutionResult.Failure>(read.await())
                    cut.await()

                    val corrupt = async { gateway.readFileBytes("/x", 1024) }
                    val corruptCall = nextDispatch()
                    val corruptOp = assertIs<EnvironmentOperation.ReadFile>(corruptCall.operation)
                    assertEquals(HttpStatusCode.NoContent, client.pushFileBytes(id, corruptOp.transferId, bytes).status)
                    reply(corruptCall, FileReadOutcome.Completed(
                        fixtureFileStat("/x", bytes.size.toLong()), bytes.size.toLong(), fixtureSha256(ByteArray(bytes.size)),
                    ))
                    val failure = assertIs<RemoteExecutionResult.Failure>(corrupt.await())
                    assertTrue(failure.agentFacingMessage.contains("SHA-256"))
                }
            }
        }
    }

    test("consumer cancellation sends a WS CancelCall and invalidates the data plane") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.workspacePeer(hub, id) {
                coroutineScope {
                    val gateway = RemoteEnvironmentExecutionGateway(hub, id)
                    val received = CompletableDeferred<Unit>()
                    val reading = async {
                        gateway.readFileStream("/x") { _, _ ->
                            received.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    val command = nextDispatch()
                    val operation = assertIs<EnvironmentOperation.ReadFile>(command.operation)
                    val pushing = async {
                        runCatching {
                            client.pushFileBytes(id, operation.transferId, ByteArray(RedisBoundedByteStream.WindowBytes * 2)).status
                        }
                    }
                    received.await()
                    assertFalse(pushing.isCompleted)
                    reading.cancelAndJoin()
                    val cancel = assertIs<EnvironmentControlFrame.CancelCall>(receiveControl())
                    assertEquals(command.callId, cancel.callId)
                    sendControl(EnvironmentControlFrame.CallResult(
                        command.callId, command.generation, EnvironmentCallOutcome.Cancelled(),
                    ))
                    pushing.cancelAndJoin()
                    assertEquals(HttpStatusCode.Gone, client.pushFileBytes(id, operation.transferId, byteArrayOf()).status)
                }
            }
        }
    }

    test("HTTP failure cancels the still-pending WebSocket call") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.workspacePeer(hub, id) {
                coroutineScope {
                    val gateway = RemoteEnvironmentExecutionGateway(hub, id)
                    val reading = async { gateway.readFileBytes("/x", 1) }
                    val command = nextDispatch()
                    val operation = assertIs<EnvironmentOperation.ReadFile>(command.operation)
                    assertEquals(HttpStatusCode.PayloadTooLarge, client.pushFileBytes(id, operation.transferId, byteArrayOf(1, 2)).status)
                    assertIs<RemoteExecutionResult.Failure>(reading.await())
                    val cancel = assertIs<EnvironmentControlFrame.CancelCall>(receiveControl())
                    assertEquals(command.callId, cancel.callId)
                    sendControl(EnvironmentControlFrame.CallResult(
                        command.callId, command.generation, EnvironmentCallOutcome.Cancelled(),
                    ))
                }
            }
        }
    }

    test("read and write preflight failures never require a data connection") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.workspacePeer(hub, id) {
                coroutineScope {
                    val gateway = RemoteEnvironmentExecutionGateway(hub, id)
                    val stat = fixtureFileStat("/x", 16)
                    val read = async { gateway.readFileBytes("/x", 0) }
                    val command = nextDispatch()
                    val readOp = assertIs<EnvironmentOperation.ReadFile>(command.operation)
                    reply(command, FileReadOutcome.TooLarge(stat))
                    val result = assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(read.await()).value
                    assertEquals(FileReadOutcome.TooLarge(stat), result.outcome)
                    assertNull(result.bytes)
                    assertEquals(HttpStatusCode.Gone, client.pushFileBytes(id, readOp.transferId, byteArrayOf()).status)

                    val write = async {
                        gateway.writeFileStream("/x", FileWriteCondition.CreateNew) { error("Do not open source before preflight") }
                    }
                    val writeCall = nextDispatch()
                    val writeOp = assertIs<EnvironmentOperation.WriteFile>(writeCall.operation)
                    assertEquals(FileWriteCondition.CreateNew, writeOp.condition)
                    val conflict = FileWriteOutcome.Conflict(FileWriteConflictReason.AlreadyExists, stat)
                    reply(writeCall, conflict)
                    assertEquals(conflict, assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(write.await()).value)
                }
            }
        }
    }

    test("old integer v5 hello is rejected as unsupported before the new hello decoder") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.webSocket("ws://localhost/workspace-daemon/${id.value}") {
                send(Frame.Text(
                    """{"frame_type":"agent_hello","protocolVersion":5,"expectedBackendInstanceId":"${hub.backendInstanceId.value}","environmentId":"${id.value}","displayName":"Legacy","osPlatform":"Linux","hostname":"legacy","capabilities":{}}""",
                ))
                val rejected = assertIs<EnvironmentControlFrame.HandshakeRejected>(receiveControl())
                assertEquals(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, rejected.code)
                assertTrue(CloudBackendBuildInfo.version in rejected.message)
            }
        }
    }

    test("legacy string-version hello with removed capabilities field returns UNSUPPORTED_PROTOCOL before strict decode") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            val legacyVersion = "${CloudBackendBuildInfo.version}-legacy"
            val wsClient = createClient { install(ClientWebSockets) }
            wsClient.webSocket("ws://localhost/workspace-daemon/${id.value}") {
                send(Frame.Text(
                    """{"frame_type":"agent_hello","protocolVersion":"$legacyVersion","expectedBackendInstanceId":"${hub.backendInstanceId.value}","environmentId":"${id.value}","displayName":"Legacy","osPlatform":"Linux","hostname":"legacy","capabilities":{"maxFrameBytes":16777216,"maxConcurrentCalls":32,"mcpStdio":true},"kodexHome":"/tmp/.kodex"}""",
                ))
                val rejected = assertIs<EnvironmentControlFrame.HandshakeRejected>(receiveControl())
                assertEquals(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, rejected.code)
                assertTrue(CloudBackendBuildInfo.version in rejected.message)
                assertTrue(legacyVersion in rejected.message)
            }
            wsClient.webSocket("ws://localhost/workspace-daemon/${id.value}") {
                send(Frame.Text(
                    """{"frame_type":"agent_hello","protocolVersion":"$TestBusinessProtocolVersion","expectedBackendInstanceId":"${hub.backendInstanceId.value}","environmentId":"${id.value}","displayName":"Current","osPlatform":"Linux","hostname":"current","capabilities":{"maxConcurrentCalls":32},"kodexHome":"/tmp/.kodex"}""",
                ))
                val rejected = assertIs<EnvironmentControlFrame.HandshakeRejected>(receiveControl())
                assertEquals(HandshakeErrorCode.INVALID_HELLO, rejected.code)
            }
        }
    }
}
