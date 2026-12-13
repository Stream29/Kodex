package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val fileTransferHubTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("one-shot slot is environment and direction bound; blocked producer cannot exceed the transfer window") {
        coroutineScope {
            val hub = FileTransferHub(Clock.System)
            val id = workspaceTestAlpha
            withTimeout(5.seconds) {
                hub.withTransfer(id, FileTransferDirection.AgentPush, null, timeout = { error("Unexpected expiry") }) { slot ->
                    assertEquals(FileTransferHub.Claim.Forbidden, hub.claim(slot.transferId, workspaceTestBeta, slot.direction))
                    assertEquals(FileTransferHub.Claim.WrongDirection, hub.claim(slot.transferId, id, FileTransferDirection.AgentPull))
                    assertEquals(FileTransferHub.Claim.Accepted(slot), hub.claim(slot.transferId, id, slot.direction))
                    assertEquals(FileTransferHub.Claim.Gone, hub.claim(slot.transferId, id, slot.direction))
                    val input = ByteReadChannel(ByteArray(FileTransferWindowBytes + 1))
                    val queued = async(start = CoroutineStart.UNDISPATCHED) { slot.copyFrom(input) }
                    assertFalse(queued.isCompleted)
                    assertTrue(input.awaitContent())
                    slot.abort(IOException("Cancelled the producer"))
                    queued.cancelAndJoin()
                    input.cancel(null)
                }
            }
        }
    }

    test("short-lived slot expires even if the daemon never opens HTTP") {
        val hub = FileTransferHub(Clock.System, 50.milliseconds)
        val id = workspaceTestAlpha
        lateinit var transferId: String
        assertEquals("expired", hub.withTransfer(id, FileTransferDirection.AgentPush, null, timeout = { "expired" }) {
            transferId = it.transferId
            awaitCancellation()
        })
        assertEquals(FileTransferHub.Claim.Gone, hub.claim(transferId, id, FileTransferDirection.AgentPush))
    }

    test("empty, text and above-WS-limit bytes round-trip over PUT and GET; auth and replay do not consume another slot") {
        withWorkspaceHttp { hub ->
            val id = workspaceTestAlpha
            createClient { install(ClientWebSockets) }.workspacePeer(hub, id) {
                coroutineScope {
                    val gateway = RemoteEnvironmentExecutionGateway(hub, id)
                    for (bytes in listOf(byteArrayOf(), "streaming hello".encodeToByteArray(), ByteArray(17 * 1024 * 1024) { (it * 31).toByte() })) {
                        val sha = fixtureSha256(bytes)
                        val stat = fixtureFileStat("/x", bytes.size.toLong())
                        val read = async { gateway.readFileBytes("/x", bytes.size.toLong()) }
                        val readCall = nextDispatch()
                        val readOp = assertIs<EnvironmentOperation.ReadFile>(readCall.operation)
                        assertEquals(HttpStatusCode.Forbidden, client.pushFileBytes(workspaceTestBeta, readOp.transferId, bytes).status)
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
                        assertEquals("no-store", pulled.headers[HttpHeaders.CacheControl])
                        assertContentEquals(bytes, pulled.bodyAsBytes())
                        reply(writeCall, FileWriteOutcome.Written(stat, bytes.size.toLong(), sha))
                        assertEquals(
                            FileWriteOutcome.Written(stat, bytes.size.toLong(), sha),
                            assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(write.await()).value,
                        )
                    }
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
                            client.pushFileBytes(id, operation.transferId, ByteArray(FileTransferWindowBytes * 2)).status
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
                    """{"frame_type":"agent_hello","protocolVersion":"${CloudBackendBuildInfo.version}","expectedBackendInstanceId":"${hub.backendInstanceId.value}","environmentId":"${id.value}","displayName":"Current","osPlatform":"Linux","hostname":"current","capabilities":{"maxConcurrentCalls":32},"kodexHome":"/tmp/.kodex"}""",
                ))
                val rejected = assertIs<EnvironmentControlFrame.HandshakeRejected>(receiveControl())
                assertEquals(HandshakeErrorCode.INVALID_HELLO, rejected.code)
            }
        }
    }
}
