@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.AppenderBase
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.BoundedByteStream
import io.github.stream29.kodex.environment.host.BoundedByteStreamFactory
import io.github.stream29.kodex.environment.host.CommandRoute
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentCommandStore
import io.github.stream29.kodex.environment.host.EnvironmentDiagnostics
import io.github.stream29.kodex.environment.host.EnvironmentEnvInjector
import io.github.stream29.kodex.environment.host.EnvironmentHubConfig
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.EnvironmentOwnerDirectory
import io.github.stream29.kodex.environment.host.EnvironmentStore
import io.github.stream29.kodex.environment.host.FileTransferDirection
import io.github.stream29.kodex.environment.host.FileTransferLimitExceeded
import io.github.stream29.kodex.environment.host.InjectedEnvironment
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.OnShellsDiscovered
import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import io.github.stream29.kodex.environment.host.StoredEnvironmentEnrollment
import io.github.stream29.kodex.environment.host.sendFile
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.routing
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.cio.ChannelReadException
import io.ktor.util.cio.ChannelWriteException
import io.ktor.util.pipeline.PipelinePhase
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.InternalAPI
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.LongSupplier
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.Source
import org.eclipse.jetty.http.HttpFields
import org.eclipse.jetty.http.HttpURI
import org.eclipse.jetty.http.HttpVersion
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.http2.hpack.HpackDecoder
import org.eclipse.jetty.http2.hpack.HpackEncoder
import org.eclipse.jetty.io.EofException
import org.eclipse.jetty.server.HttpStream
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.util.Callback
import org.slf4j.LoggerFactory

private val FileTransferH2EnvPrimary = EnvironmentId("env-ft-h2-primary")
private val FileTransferH2EnvForeign = EnvironmentId("env-ft-h2-foreign")
private const val FileTransferH2TokenPrimary = "ft-h2-token-primary"
private const val FileTransferH2TokenForeign = "ft-h2-token-foreign"
private const val FileTransferH2Generation = 7L

val cloudAgentFileTransferH2DisconnectTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("PUT normal upload returns 204 with no-store and verified sha256 receipt; rejections return 403/410/405/413/400; sendFile mapper stays narrow") {
        // Direct unit check for FileTransferHub.sendFile narrow read-exception mapping.
        run {
            val defaultPassthroughCause = IOException("raw channel read error")
            val endpoint1 = FileTransferH2FakeEndpoint(generation = FileTransferH2Generation, metadata = "1024")
            val failingInput1 = FileTransferH2FailingReadChannel(failWith = { throw defaultPassthroughCause })
            val thrown1 = assertFailsWith<IOException> {
                endpoint1.sendFile(failingInput1, maxBytes = 1024L, contentLength = 10L)
            }
            assertSame(defaultPassthroughCause, thrown1)

            val mapped = IOException("mapped read error")
            val endpoint2 = FileTransferH2FakeEndpoint(generation = FileTransferH2Generation, metadata = "1024")
            val closedCauseInput = FileTransferH2ClosedCauseReadChannel(IOException("closed cause"))
            val thrown2 = assertFailsWith<IOException> {
                endpoint2.sendFile(closedCauseInput, maxBytes = 1024L, contentLength = 10L) { mapped }
            }
            assertSame(mapped, thrown2)

            // sendFile must NEVER map send(), finish(), FileTransferLimitExceeded, short-body EOF, or CancellationException.
            val mapperCalls = AtomicInteger(0)
            val redisSendFailure = IOException("redis send failed")
            val endpoint3 = FileTransferH2FakeEndpoint(
                generation = FileTransferH2Generation,
                metadata = "1024",
                onSend = { throw redisSendFailure },
            )
            val thrown3 = assertFailsWith<IOException> {
                endpoint3.sendFile(ByteReadChannel("hello".encodeToByteArray()), maxBytes = 1024L, contentLength = 5L) {
                    mapperCalls.incrementAndGet()
                    mapped
                }
            }
            assertSame(redisSendFailure, thrown3)
            assertEquals(0, mapperCalls.get())

            val endpoint4 = FileTransferH2FakeEndpoint(generation = FileTransferH2Generation, metadata = "1024")
            val cancelCause = CancellationException("caller cancel")
            val thrown4 = assertFailsWith<CancellationException> {
                endpoint4.sendFile(FileTransferH2FailingReadChannel(failWith = { throw cancelCause }), 1024L, 5L) {
                    mapperCalls.incrementAndGet()
                    mapped
                }
            }
            assertSame(cancelCause, thrown4)
            assertEquals(0, mapperCalls.get())

            val endpoint5 = FileTransferH2FakeEndpoint(generation = FileTransferH2Generation, metadata = "1024")
            val shortBodyFailure = assertFailsWith<IOException> {
                endpoint5.sendFile(ByteReadChannel("abc".encodeToByteArray()), maxBytes = 1024L, contentLength = 10L) {
                    mapperCalls.incrementAndGet()
                    mapped
                }
            }
            assertTrue("before the declared Content-Length" in shortBodyFailure.message.orEmpty())
            assertEquals(0, mapperCalls.get())
        }

        val payload = ByteArray(100_000) { idx -> ((idx * 31) and 0xFF).toByte() }
        val expectedReceipt = fileTransferH2Receipt(payload)
        val emptyReceipt = fileTransferH2Receipt(ByteArray(0))

        val shortReqId = "req-ft-put-400-short"
        val overlongReqId = "req-ft-put-400-overlong"
        withFileTransferH2Server(
            onReceiveChannel = { call, channel ->
                when (call.callId) {
                    // Valid HTTP/2 framing on the wire, clean EOF / extra bytes from the channel so sendFile exercises 400 mapping.
                    shortReqId -> ByteReadChannel("short".encodeToByteArray())
                    overlongReqId -> ByteReadChannel("0123456789abcdef".encodeToByteArray())
                    else -> channel
                }
            },
        ) { harness ->
            FileTransferH2cClient.connect(harness.port).use { client ->
                // 1) Normal non-empty PUT -> 204 + no-store + verified bytes & sha256.
                val epOk = harness.registerPush("t-put-ok", maxBytes = 200_000L)
                val okReqId = "req-ft-put-ok"
                val okResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-ok",
                    body = payload,
                    headers = fileTransferH2AuthHeaders(okReqId, contentLength = payload.size.toLong()),
                )
                assertEquals(204, okResp.status)
                assertEquals("no-store", okResp.firstHeader(HttpHeaders.CacheControl))
                val okTrace = harness.awaitRequest(okReqId)
                assertEquals("h2", okTrace.protocol)
                assertNull(okTrace.escapedThrowable)
                assertEquals(1, epOk.finishCalls.get())
                assertEquals(expectedReceipt, epOk.finishedReceipt.get())
                assertContentEquals(payload, epOk.receivedBytes())
                assertEquals(0, epOk.cancelCalls.get())

                // 2) Normal empty PUT -> 204 + no-store + verified empty receipt.
                val epEmpty = harness.registerPush("t-put-empty", maxBytes = 1024L)
                val emptyReqId = "req-ft-put-empty"
                val emptyResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-empty",
                    body = ByteArray(0),
                    headers = fileTransferH2AuthHeaders(emptyReqId, contentLength = 0L),
                )
                assertEquals(204, emptyResp.status)
                assertEquals("no-store", emptyResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(emptyReqId)
                assertEquals(1, epEmpty.finishCalls.get())
                assertEquals(emptyReceipt, epEmpty.finishedReceipt.get())
                assertEquals(0, epEmpty.cancelCalls.get())

                // 3) 403 Forbidden (foreign environment).
                harness.registerPush("t-put-forbidden", maxBytes = 1024L)
                val forbiddenReqId = "req-ft-put-403"
                val forbiddenResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-forbidden",
                    body = "x".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(forbiddenReqId, token = FileTransferH2TokenForeign, contentLength = 1L),
                )
                assertEquals(403, forbiddenResp.status)
                assertEquals("no-store", forbiddenResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(forbiddenReqId)

                // 4) 410 Gone (unclaimed/missing transfer & stale generation).
                val goneReqId = "req-ft-put-410"
                val goneResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-missing",
                    body = "x".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(goneReqId, contentLength = 1L),
                )
                assertEquals(410, goneResp.status)
                assertEquals("no-store", goneResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(goneReqId)

                val staleEp = harness.registerPush("t-put-stale-gen", maxBytes = 1024L, generation = FileTransferH2Generation - 1)
                val staleReqId = "req-ft-put-410-stale"
                val staleResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-stale-gen",
                    body = "x".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(staleReqId, contentLength = 1L),
                )
                assertEquals(410, staleResp.status)
                assertEquals("no-store", staleResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(staleReqId)
                assertEquals(1, staleEp.cancelCalls.get())

                // 5) 405 WrongDirection (PUT against AgentPull transfer).
                harness.registerPull("t-pull-wrong-dir", chunks = listOf("abc".encodeToByteArray()))
                val wrongDirReqId = "req-ft-put-405"
                val wrongDirResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-pull-wrong-dir",
                    body = "x".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(wrongDirReqId, contentLength = 1L),
                )
                assertEquals(405, wrongDirResp.status)
                assertEquals("no-store", wrongDirResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(wrongDirReqId)

                // 6) 413 PayloadTooLarge (exceeding maxBytes via header and via streaming body without Content-Length).
                val epLimitHeader = harness.registerPush("t-put-limit-hdr", maxBytes = 8L)
                val limitHdrReqId = "req-ft-put-413-hdr"
                val limitHdrResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-limit-hdr",
                    body = "0123456789".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(limitHdrReqId, contentLength = 10L),
                )
                assertEquals(413, limitHdrResp.status)
                assertEquals("no-store", limitHdrResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(limitHdrReqId)
                assertEquals(0, epLimitHeader.finishCalls.get())
                assertEquals(1, epLimitHeader.cancelCalls.get())

                val epLimitStream = harness.registerPush("t-put-limit-stream", maxBytes = 8L)
                val limitStreamReqId = "req-ft-put-413-stream"
                val limitStreamResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-limit-stream",
                    body = "0123456789".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(limitStreamReqId, contentLength = null),
                )
                assertEquals(413, limitStreamResp.status)
                assertEquals("no-store", limitStreamResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(limitStreamReqId)
                assertEquals(0, epLimitStream.finishCalls.get())
                assertEquals(1, epLimitStream.cancelCalls.get())

                // 7) 400 BadRequest for ordinary short body EOF and overlong body (no disconnect evidence).
                val epShort = harness.registerPush("t-put-short-body", maxBytes = 1024L)
                val shortResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-short-body",
                    body = ByteArray(50) { 0x61 },
                    headers = fileTransferH2AuthHeaders(shortReqId, contentLength = 50L),
                )
                assertEquals(400, shortResp.status)
                assertEquals("no-store", shortResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(shortReqId)
                assertEquals(0, epShort.finishCalls.get())
                assertEquals(1, epShort.cancelCalls.get())

                val epOverlong = harness.registerPush("t-put-overlong-body", maxBytes = 1024L)
                val overlongResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-overlong-body",
                    body = "01234".encodeToByteArray(),
                    headers = fileTransferH2AuthHeaders(overlongReqId, contentLength = 5L),
                )
                assertEquals(400, overlongResp.status)
                assertEquals("no-store", overlongResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(overlongReqId)
                assertEquals(0, epOverlong.finishCalls.get())
                assertEquals(1, epOverlong.cancelCalls.get())
            }
            assertEquals(0, harness.unhandledErrors().size)
            assertEquals(0, harness.fileTransferDisconnectLogs().size)
        }
    }

    test("PUT mid-body HTTP/2 RST_STREAM, early reset, and receiveChannel disconnect exit cleanly via dedicated ChannelIOException and isolate sibling streams") {
        val midBodyReqId = "req-ft-put-midbody-rst"
        val earlyResetReqId = "req-ft-put-early-rst"
        val receiveChannelReqId = "req-ft-put-receive-channel-rst"
        val firstChunkReceived = CompletableDeferred<Unit>()
        val earlyEnteredBeforeTrack = CompletableDeferred<Unit>()
        val releaseEarly = CompletableDeferred<Unit>()
        val receiveChannelGate = CompletableDeferred<Unit>()
        val releaseReceiveChannel = CompletableDeferred<Unit>()
        val receiveChannelCancelled = AtomicBoolean(false)

        withFileTransferH2Server(
            beforeRouting = { call ->
                if (call.callId == earlyResetReqId) {
                    earlyEnteredBeforeTrack.complete(Unit)
                    withTimeout(5.seconds) { releaseEarly.await() }
                }
            },
            beforeReceive = { call ->
                if (call.callId == receiveChannelReqId) {
                    fileTransferH2AwaitPeerClosed(call)
                    throw ChannelReadException("receiveChannel peer reset", IOException("reset"))
                }
            },
            onReceiveChannel = { call, channel ->
                when (call.callId) {
                    midBodyReqId -> FileTransferH2ObservingReadChannel(channel) {
                        receiveChannelCancelled.set(true)
                    }
                    else -> channel
                }
            },
        ) { harness ->
            val epMidBody = harness.registerPush(
                transferId = "t-put-midbody",
                maxBytes = 1024 * 1024L,
                onSend = { firstChunkReceived.complete(Unit) },
            )
            val epEarly = harness.registerPush("t-put-early", maxBytes = 1024 * 1024L)
            val epRecv = harness.registerPush(
                transferId = "t-put-recv",
                maxBytes = 1024 * 1024L,
                onClaim = {
                    // Gate after trackBusinessDisconnect() and before receiveChannel() registers Jetty's demand callback.
                    receiveChannelGate.complete(Unit)
                    withTimeout(5.seconds) { releaseReceiveChannel.await() }
                },
            )
            val siblingPayload = "healthy sibling payload over same h2 connection".encodeToByteArray()
            val epSibling = harness.registerPush("t-put-sibling", maxBytes = 1024 * 1024L)

            FileTransferH2cClient.connect(harness.port).use { client ->
                // 1) Real HTTP/2 RST_STREAM mid-body while server is reading subsequent DATA.
                val midStream = client.openRequest(
                    method = "PUT",
                    path = "$AgentFileTransferPathPrefix/t-put-midbody",
                    headers = fileTransferH2AuthHeaders(midBodyReqId, contentLength = 100_000L),
                    endStream = false,
                )
                client.sendData(midStream.streamId, ByteArray(4096) { 0x41 }, endStream = false)
                withTimeout(5.seconds) { firstChunkReceived.await() }
                client.sendReset(midStream.streamId)

                val midTrace = harness.awaitRequest(midBodyReqId)
                assertEquals("h2", midTrace.protocol)
                val midEscaped = assertIs<FileTransferRequestReadDisconnectException>(midTrace.escapedThrowable)
                assertIs<ChannelIOException>(midEscaped)
                assertFalse(midEscaped.isPureResponseWriteDisconnect())
                assertTrue(receiveChannelCancelled.get(), "Unfinished request ByteReadChannel must be cancelled")
                assertEquals(0, epMidBody.finishCalls.get())
                assertEquals(1, epMidBody.cancelCalls.get())
                assertTrue(midTrace.respondedStatuses.isEmpty())
                assertTrue(midTrace.jettySendStatuses.isEmpty())
                assertEquals(0, harness.unhandledErrors(midBodyReqId).size)
                val midLogs = harness.fileTransferDisconnectLogs(midBodyReqId)
                assertEquals(1, midLogs.size)
                assertEquals(Level.INFO, midLogs.single().level)
                assertTrue("direction=AgentPush" in midLogs.single().formattedMessage)
                assertTrue("stage=request_read" in midLogs.single().formattedMessage)
                assertTrue("committed=false" in midLogs.single().formattedMessage)
                assertTrue("requestId=$midBodyReqId" in midLogs.single().formattedMessage)

                // 2) RST_STREAM arriving BEFORE trackBusinessDisconnect() still classifies via narrow Jetty EofException check.
                val earlyStream = client.openRequest(
                    method = "PUT",
                    path = "$AgentFileTransferPathPrefix/t-put-early",
                    headers = fileTransferH2AuthHeaders(earlyResetReqId, contentLength = 65_536L),
                    endStream = false,
                )
                withTimeout(5.seconds) { earlyEnteredBeforeTrack.await() }
                client.sendReset(earlyStream.streamId)
                harness.awaitPeerReset(earlyResetReqId)
                releaseEarly.complete(Unit)

                val earlyTrace = harness.awaitRequest(earlyResetReqId)
                val earlyEscaped = assertIs<FileTransferRequestReadDisconnectException>(earlyTrace.escapedThrowable)
                assertFalse(earlyEscaped.isPureResponseWriteDisconnect())
                assertEquals(0, epEarly.finishCalls.get())
                assertEquals(1, epEarly.cancelCalls.get())
                assertTrue(earlyTrace.respondedStatuses.isEmpty())
                assertTrue(earlyTrace.jettySendStatuses.isEmpty())
                assertEquals(0, harness.unhandledErrors(earlyResetReqId).size)
                val earlyLogs = harness.fileTransferDisconnectLogs(earlyResetReqId)
                assertEquals(1, earlyLogs.size)
                assertEquals(Level.INFO, earlyLogs.single().level)
                assertTrue("stage=request_read" in earlyLogs.single().formattedMessage)

                // 3) receiveChannel() confirmed read disconnect.
                val recvStream = client.openRequest(
                    method = "PUT",
                    path = "$AgentFileTransferPathPrefix/t-put-recv",
                    headers = fileTransferH2AuthHeaders(receiveChannelReqId, contentLength = 1024L),
                    endStream = false,
                )
                withTimeout(5.seconds) { receiveChannelGate.await() }
                client.sendReset(recvStream.streamId)
                harness.awaitPeerClosed(receiveChannelReqId)
                releaseReceiveChannel.complete(Unit)

                val recvTrace = harness.awaitRequest(receiveChannelReqId)
                val recvEscaped = assertIs<FileTransferRequestReadDisconnectException>(recvTrace.escapedThrowable)
                assertFalse(recvEscaped.isPureResponseWriteDisconnect())
                assertEquals(0, epRecv.finishCalls.get())
                assertEquals(1, epRecv.cancelCalls.get())
                assertTrue(recvTrace.respondedStatuses.isEmpty())
                assertEquals(0, harness.unhandledErrors(receiveChannelReqId).size)
                assertEquals(1, harness.fileTransferDisconnectLogs(receiveChannelReqId).size)

                // 4) Sibling PUT stream on the SAME HTTP/2 connection still completes with 204.
                val siblingReqId = "req-ft-put-sibling-ok"
                val siblingResp = client.put(
                    path = "$AgentFileTransferPathPrefix/t-put-sibling",
                    body = siblingPayload,
                    headers = fileTransferH2AuthHeaders(siblingReqId, contentLength = siblingPayload.size.toLong()),
                )
                assertEquals(204, siblingResp.status)
                assertEquals("no-store", siblingResp.firstHeader(HttpHeaders.CacheControl))
                harness.awaitRequest(siblingReqId)
                assertEquals(1, epSibling.finishCalls.get())
                assertEquals(fileTransferH2Receipt(siblingPayload), epSibling.finishedReceipt.get())
                assertEquals(0, epSibling.cancelCalls.get())
                assertFalse(client.goAwayReceived.get())
                assertEquals(0, harness.unhandledErrors(siblingReqId).size)
                assertEquals(0, harness.fileTransferDisconnectLogs(siblingReqId).size)
            }
        }
    }

    test("PUT post-finish 204 write disconnects (pre-commit, cancelSend, async callback) and 403/410/405/413/400 status write disconnects clean up without 400/500 or ERROR") {
        val body = "upload-body-for-204-disconnect".encodeToByteArray()

        // 1) PUT 204 pre-commit reset (peerClosed already true after finish() returns, before 204 commits).
        run {
            val reqId = "req-ft-put-204-precommit"
            val finishEntered = CompletableDeferred<Unit>()
            val releaseFinish = CountDownLatch(1)
            val shortReqId = "req-ft-put-400-short"
        val overlongReqId = "req-ft-put-400-overlong"
        withFileTransferH2Server(
            onReceiveChannel = { call, channel ->
                when (call.callId) {
                    // Valid HTTP/2 framing on the wire, clean EOF / extra bytes from the channel so sendFile exercises 400 mapping.
                    shortReqId -> ByteReadChannel("short".encodeToByteArray())
                    overlongReqId -> ByteReadChannel("0123456789abcdef".encodeToByteArray())
                    else -> channel
                }
            },
        ) { harness ->
                val ep = harness.registerPush(
                    transferId = "t-204-precommit",
                    maxBytes = 1024L,
                    onFinish = {
                        finishEntered.complete(Unit)
                        withContext(Dispatchers.IO) {
                            assertTrue(releaseFinish.await(5, TimeUnit.SECONDS))
                        }
                    },
                )
                FileTransferH2cClient.connect(harness.port).use { client ->
                    val stream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-204-precommit",
                        headers = fileTransferH2AuthHeaders(reqId, contentLength = body.size.toLong()),
                        endStream = false,
                    )
                    client.sendData(stream.streamId, body, endStream = true)
                    withTimeout(5.seconds) { finishEntered.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerClosed(reqId)
                    releaseFinish.countDown()

                    val trace = harness.awaitRequest(reqId)
                    val escaped = assertIs<ChannelWriteException>(trace.escapedThrowable)
                    assertTrue(escaped.isPureResponseWriteDisconnect())
                    assertEquals(1, ep.finishCalls.get(), "Must not replay sendFile/finish")
                    assertEquals(1, ep.cancelCalls.get(), "Unsettled endpoint must be cleaned up on 204 pre-commit write disconnect")
                    assertFalse(500 in trace.respondedStatuses)
                    assertFalse(400 in trace.respondedStatuses)
                    assertTrue(trace.jettySendStatuses.isEmpty())
                    assertEquals(0, harness.unhandledErrors(reqId).size)
                    val logs = harness.fileTransferDisconnectLogs(reqId)
                    assertEquals(1, logs.size)
                    assertEquals(Level.INFO, logs.single().level)
                    assertTrue("stage=complete_response" in logs.single().formattedMessage)
                    assertTrue("status=204" in logs.single().formattedMessage)
                    assertTrue("committed=false" in logs.single().formattedMessage)
                }
            }
        }

        // 2) PUT 204 post-commit reset via Jetty cancelSend AND via async HttpStream.send callback on unrelated thread.
        run {
            val cancelReqId = "req-ft-put-204-cancelsend"
            val asyncReqId = "req-ft-put-204-async"
            val cancelSendIntercepted = CompletableDeferred<Pair<Boolean, Int?>>()
            val asyncCallbackFired = CompletableDeferred<Unit>()

            withFileTransferH2Server(
                wrapJettyStream = { call, stream ->
                    when (call.callId) {
                        cancelReqId -> object : HttpStream by stream {
                            private val held = AtomicBoolean(false)
                            private val committed = AtomicBoolean(false)
                            private val pendingCallback = AtomicReference<Callback?>(null)

                            override fun isCommitted(): Boolean = committed.get() || stream.isCommitted()

                            override fun succeeded() = stream.succeeded()

                            override fun failed(x: Throwable) = stream.failed(x)

                            override fun send(
                                request: MetaData.Request?,
                                response: MetaData.Response?,
                                last: Boolean,
                                content: ByteBuffer?,
                                callback: Callback,
                            ) {
                                if (!held.compareAndSet(false, true)) {
                                    callback.failed(EofException("stream already reset"))
                                    return
                                }
                                if (response != null) committed.set(true)
                                pendingCallback.set(callback)
                                cancelSendIntercepted.complete(call.response.isCommitted to response?.status)
                            }

                            override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable {
                                val inner = stream.cancelSend(cause, appCallback)
                                return Runnable {
                                    pendingCallback.getAndSet(null)?.failed(cause)
                                    inner?.run()
                                }
                            }
                        }

                        asyncReqId -> object : HttpStream by stream {
                            private val failedOnce = AtomicBoolean(false)
                            private val committed = AtomicBoolean(false)

                            override fun isCommitted(): Boolean = committed.get() || stream.isCommitted()

                            override fun succeeded() = stream.succeeded()

                            override fun failed(x: Throwable) = stream.failed(x)

                            override fun send(
                                request: MetaData.Request?,
                                response: MetaData.Response?,
                                last: Boolean,
                                content: ByteBuffer?,
                                callback: Callback,
                            ) {
                                if (!failedOnce.compareAndSet(false, true)) {
                                    callback.failed(EofException("async reset"))
                                    return
                                }
                                if (response != null) committed.set(true)
                                thread(name = "ft-put-204-async-fail", isDaemon = true) {
                                    asyncCallbackFired.complete(Unit)
                                    callback.failed(EofException("async reset"))
                                }
                            }

                            override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable? =
                                stream.cancelSend(cause, appCallback)
                        }

                        else -> stream
                    }
                },
            ) { harness ->
                val epCancel = harness.registerPush("t-204-cancelsend", maxBytes = 1024L)
                val epAsync = harness.registerPush("t-204-async", maxBytes = 1024L)
                val epHealthy = harness.registerPush("t-204-healthy", maxBytes = 1024L)

                FileTransferH2cClient.connect(harness.port).use { client ->
                    // 2a) cancelSend post-commit reset on 204.
                    val cancelStream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-204-cancelsend",
                        headers = fileTransferH2AuthHeaders(cancelReqId, contentLength = body.size.toLong()),
                        endStream = false,
                    )
                    client.sendData(cancelStream.streamId, body, endStream = true)
                    val (committedAtSend, sendStatus) = withTimeout(5.seconds) { cancelSendIntercepted.await() }
                    assertTrue(committedAtSend)
                    assertEquals(204, sendStatus)
                    client.sendReset(cancelStream.streamId)

                    val cancelTrace = harness.awaitRequest(cancelReqId)
                    assertNull(cancelTrace.escapedThrowable)
                    assertEquals(1, epCancel.finishCalls.get())
                    assertEquals(1, epCancel.cancelCalls.get(), "Post-commit 204 disconnect must clean up unsettled endpoint")
                    assertFalse(400 in cancelTrace.respondedStatuses)
                    assertFalse(500 in cancelTrace.respondedStatuses)
                    assertFalse(500 in cancelTrace.jettySendStatuses)
                    assertEquals(0, harness.unhandledErrors(cancelReqId).size)
                    val cancelLogs = harness.fileTransferDisconnectLogs(cancelReqId)
                    assertEquals(1, cancelLogs.size)
                    assertEquals(Level.INFO, cancelLogs.single().level)
                    assertTrue("status=204" in cancelLogs.single().formattedMessage)
                    assertTrue("committed=true" in cancelLogs.single().formattedMessage)

                    // 2b) Async Jetty HttpStream.send callback failure on 204 (unrelated thread without MDC).
                    val asyncStream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-204-async",
                        headers = fileTransferH2AuthHeaders(asyncReqId, contentLength = body.size.toLong()),
                        endStream = false,
                    )
                    client.sendData(asyncStream.streamId, body, endStream = true)
                    withTimeout(5.seconds) { asyncCallbackFired.await() }

                    val asyncTrace = harness.awaitRequest(asyncReqId)
                    assertNull(asyncTrace.escapedThrowable)
                    assertEquals(1, epAsync.finishCalls.get())
                    assertEquals(1, epAsync.cancelCalls.get(), "Async 204 write callback failure must clean up unsettled endpoint")
                    assertFalse(400 in asyncTrace.respondedStatuses)
                    assertFalse(500 in asyncTrace.respondedStatuses)
                    assertEquals(0, harness.unhandledErrors(asyncReqId).size)
                    val asyncLogs = harness.fileTransferDisconnectLogs(asyncReqId)
                    assertEquals(1, asyncLogs.size)
                    assertEquals(Level.INFO, asyncLogs.single().level)
                    assertTrue("requestId=$asyncReqId" in asyncLogs.single().formattedMessage)
                    assertTrue("status=204" in asyncLogs.single().formattedMessage)

                    // 2c) Same HTTP/2 connection stays healthy for sibling stream.
                    val healthyReqId = "req-ft-put-204-healthy"
                    val healthyResp = client.put(
                        path = "$AgentFileTransferPathPrefix/t-204-healthy",
                        body = body,
                        headers = fileTransferH2AuthHeaders(healthyReqId, contentLength = body.size.toLong()),
                    )
                    assertEquals(204, healthyResp.status)
                    harness.awaitRequest(healthyReqId)
                    assertEquals(1, epHealthy.finishCalls.get())
                    assertEquals(0, epHealthy.cancelCalls.get())
                    assertFalse(client.goAwayReceived.get())
                }
            }
        }

        // 3) 403/410/405/413/400 status write disconnects (pre-commit and post-commit cancelSend).
        data class StatusWriteCase(
            val label: String,
            val expectedStatus: Int,
            val expectedStage: String,
            val token: String,
            val transferId: String,
            val bodyBytes: ByteArray,
            val declaredLength: Long,
        )

        val cases = listOf(
            StatusWriteCase("403", 403, "claim_reject", FileTransferH2TokenForeign, "t-status-403", "x".encodeToByteArray(), 1L),
            StatusWriteCase("410", 410, "claim_reject", FileTransferH2TokenPrimary, "t-status-410-missing", "x".encodeToByteArray(), 1L),
            StatusWriteCase("405", 405, "claim_reject", FileTransferH2TokenPrimary, "t-status-405", "x".encodeToByteArray(), 1L),
            StatusWriteCase("413", 413, "error_response", FileTransferH2TokenPrimary, "t-status-413", "0123456789".encodeToByteArray(), 10L),
            StatusWriteCase("400", 400, "error_response", FileTransferH2TokenPrimary, "t-status-400", "valid".encodeToByteArray(), 5L),
        )

        for (case in cases) {
            // 3a) Post-commit cancelSend on status response.
            val postReqId = "req-ft-status-post-${case.label}"
            val sendIntercepted = CompletableDeferred<Int?>()
            withFileTransferH2Server(
                wrapJettyStream = { call, stream ->
                    if (call.callId != postReqId) stream
                    else object : HttpStream by stream {
                        private val held = AtomicBoolean(false)
                        private val committed = AtomicBoolean(false)
                        private val pendingCallback = AtomicReference<Callback?>(null)

                        override fun isCommitted(): Boolean = committed.get() || stream.isCommitted()

                        override fun succeeded() = stream.succeeded()

                        override fun failed(x: Throwable) = stream.failed(x)

                        override fun send(
                            request: MetaData.Request?,
                            response: MetaData.Response?,
                            last: Boolean,
                            content: ByteBuffer?,
                            callback: Callback,
                        ) {
                            if (!held.compareAndSet(false, true)) {
                                callback.failed(EofException("stream reset"))
                                return
                            }
                            if (response != null) committed.set(true)
                            pendingCallback.set(callback)
                            sendIntercepted.complete(response?.status)
                        }

                        override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable {
                            val inner = stream.cancelSend(cause, appCallback)
                            return Runnable {
                                pendingCallback.getAndSet(null)?.failed(cause)
                                inner?.run()
                            }
                        }
                    }
                },
            ) { harness ->
                harness.registerPush("t-status-403", maxBytes = 1024L)
                harness.registerPull("t-status-405", chunks = listOf("a".encodeToByteArray()))
                val ep413 = harness.registerPush("t-status-413", maxBytes = 4L)
                val ep400 = harness.registerPush("t-status-400", maxBytes = 1024L, onSend = { throw IOException("simulated transfer failure") })

                FileTransferH2cClient.connect(harness.port).use { client ->
                    val stream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/${case.transferId}",
                        headers = fileTransferH2AuthHeaders(postReqId, token = case.token, contentLength = case.declaredLength),
                        endStream = false,
                    )
                    client.sendData(stream.streamId, case.bodyBytes, endStream = true)
                    assertEquals(case.expectedStatus, withTimeout(5.seconds) { sendIntercepted.await() })
                    client.sendReset(stream.streamId)

                    val trace = harness.awaitRequest(postReqId)
                    assertNull(trace.escapedThrowable)
                    assertEquals(listOf(case.expectedStatus), trace.respondedStatuses.toList())
                    assertFalse(500 in trace.respondedStatuses)
                    assertFalse(500 in trace.jettySendStatuses)
                    if (case.expectedStatus == 413) assertEquals(1, ep413.cancelCalls.get())
                    if (case.expectedStatus == 400) assertEquals(1, ep400.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(postReqId).size)
                    val logs = harness.fileTransferDisconnectLogs(postReqId)
                    assertEquals(1, logs.size)
                    assertEquals(Level.INFO, logs.single().level)
                    assertTrue("stage=${case.expectedStage}" in logs.single().formattedMessage)
                    assertTrue("status=${case.expectedStatus}" in logs.single().formattedMessage)
                }
            }

            // 3b) Pre-commit ChannelWriteException after confirmed peerClosed().
            val preReqId = "req-ft-status-pre-${case.label}"
            val enteredPreEngine = CompletableDeferred<Unit>()
            val releasePreEngine = CompletableDeferred<Unit>()
            val injected = AtomicBoolean(false)
            withFileTransferH2Server(
                beforeEngine = { call ->
                    if (call.callId == preReqId && injected.compareAndSet(false, true)) {
                        assertFalse(call.response.isCommitted)
                        enteredPreEngine.complete(Unit)
                        withTimeout(5.seconds) { releasePreEngine.await() }
                        fileTransferH2AwaitPeerClosed(call)
                        throw ChannelWriteException("pre-commit status reset", IOException("reset"))
                    }
                },
            ) { harness ->
                harness.registerPush("t-status-403", maxBytes = 1024L)
                harness.registerPull("t-status-405", chunks = listOf("a".encodeToByteArray()))
                val ep413 = harness.registerPush("t-status-413", maxBytes = 4L)
                val ep400 = harness.registerPush("t-status-400", maxBytes = 1024L, onSend = { throw IOException("simulated transfer failure") })

                FileTransferH2cClient.connect(harness.port).use { client ->
                    val stream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/${case.transferId}",
                        headers = fileTransferH2AuthHeaders(preReqId, token = case.token, contentLength = case.declaredLength),
                        endStream = false,
                    )
                    client.sendData(stream.streamId, case.bodyBytes, endStream = true)
                    withTimeout(5.seconds) { enteredPreEngine.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerClosed(preReqId)
                    releasePreEngine.complete(Unit)

                    val trace = harness.awaitRequest(preReqId)
                    val escaped = assertIs<ChannelWriteException>(trace.escapedThrowable)
                    assertTrue(escaped.isPureResponseWriteDisconnect())
                    assertEquals(listOf(case.expectedStatus), trace.respondedStatuses.toList())
                    assertFalse(500 in trace.respondedStatuses)
                    assertTrue(trace.jettySendStatuses.isEmpty())
                    if (case.expectedStatus == 413) assertEquals(1, ep413.cancelCalls.get())
                    if (case.expectedStatus == 400) assertEquals(1, ep400.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(preReqId).size)
                    val logs = harness.fileTransferDisconnectLogs(preReqId)
                    assertEquals(1, logs.size)
                    assertEquals(Level.INFO, logs.single().level)
                    assertTrue("stage=${case.expectedStage}" in logs.single().formattedMessage)
                    assertTrue("status=${case.expectedStatus}" in logs.single().formattedMessage)
                    assertTrue("committed=false" in logs.single().formattedMessage)
                }
            }
        }
    }

    test("GET normal non-empty and verified empty downloads settle endpoint.complete; disconnects before first chunk, during backpressure, on close, on async callback, and late callbacks behave safely") {
        val chunk1 = ByteArray(32_768) { 0x31 }
        val chunk2 = ByteArray(32_768) { 0x32 }
        val fullBody = chunk1 + chunk2
        val fullReceipt = fileTransferH2Receipt(fullBody)
        val emptyReceipt = fileTransferH2Receipt(ByteArray(0))

        // 1) Normal non-empty GET, normal verified empty GET, and pre-first-chunk reset + backpressure reset + sibling isolation.
        val shortReqId = "req-ft-put-400-short"
        val overlongReqId = "req-ft-put-400-overlong"
        withFileTransferH2Server(
            onReceiveChannel = { call, channel ->
                when (call.callId) {
                    // Valid HTTP/2 framing on the wire, clean EOF / extra bytes from the channel so sendFile exercises 400 mapping.
                    shortReqId -> ByteReadChannel("short".encodeToByteArray())
                    overlongReqId -> ByteReadChannel("0123456789abcdef".encodeToByteArray())
                    else -> channel
                }
            },
        ) { harness ->
            val epOk = harness.registerPull("t-get-ok", chunks = listOf(chunk1, chunk2))
            val epEmpty = harness.registerPull("t-get-empty", chunks = emptyList())

            FileTransferH2cClient.connect(harness.port).use { client ->
                val okReqId = "req-ft-get-ok"
                val okResp = client.get(
                    path = "$AgentFileTransferPathPrefix/t-get-ok",
                    headers = fileTransferH2AuthHeaders(okReqId),
                )
                assertEquals(200, okResp.status)
                assertEquals("no-store", okResp.firstHeader(HttpHeaders.CacheControl))
                assertEquals(fullBody.size.toString(), okResp.firstHeader(HttpHeaders.ContentLength))
                assertContentEquals(fullBody, okResp.body)
                val okTrace = harness.awaitRequest(okReqId)
                assertEquals("h2", okTrace.protocol)
                assertNull(okTrace.escapedThrowable)
                assertEquals(1, epOk.completeCalls.get())
                assertEquals(fullReceipt, epOk.completedReceipt.get())
                assertEquals(0, epOk.cancelCalls.get())

                val emptyReqId = "req-ft-get-empty"
                val emptyResp = client.get(
                    path = "$AgentFileTransferPathPrefix/t-get-empty",
                    headers = fileTransferH2AuthHeaders(emptyReqId),
                )
                assertEquals(200, emptyResp.status)
                assertEquals("no-store", emptyResp.firstHeader(HttpHeaders.CacheControl))
                assertEquals("0", emptyResp.firstHeader(HttpHeaders.ContentLength))
                assertEquals(0, emptyResp.body.size)
                harness.awaitRequest(emptyReqId)
                assertEquals(1, epEmpty.completeCalls.get())
                assertEquals(emptyReceipt, epEmpty.completedReceipt.get())
                assertEquals(0, epEmpty.cancelCalls.get())

                // Pre-first-chunk RST_STREAM while drainFile is waiting for the first chunk.
                val waitingForFirstChunk = CompletableDeferred<Unit>()
                val drainCancelled = CompletableDeferred<Unit>()
                val epBeforeFirst = harness.registerPull(
                    transferId = "t-get-before-first",
                    chunks = listOf(chunk1),
                    onConsume = {
                        waitingForFirstChunk.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            drainCancelled.complete(Unit)
                        }
                    },
                )
                val beforeFirstReqId = "req-ft-get-before-first"
                val beforeFirstStream = client.openRequest(
                    method = "GET",
                    path = "$AgentFileTransferPathPrefix/t-get-before-first",
                    headers = fileTransferH2AuthHeaders(beforeFirstReqId),
                    endStream = true,
                )
                withTimeout(5.seconds) { waitingForFirstChunk.await() }
                client.sendReset(beforeFirstStream.streamId)
                withTimeout(5.seconds) { drainCancelled.await() }

                val beforeFirstTrace = harness.awaitRequest(beforeFirstReqId)
                val escaped = assertIs<ChannelWriteException>(beforeFirstTrace.escapedThrowable)
                assertTrue(escaped.isPureResponseWriteDisconnect())
                assertTrue(beforeFirstTrace.jettySendStatuses.isEmpty(), "Must not commit 200 before first chunk")
                assertFalse(500 in beforeFirstTrace.respondedStatuses)
                assertFalse(502 in beforeFirstTrace.respondedStatuses)
                assertEquals(0, epBeforeFirst.completeCalls.get())
                assertEquals(1, epBeforeFirst.cancelCalls.get())
                assertEquals(0, harness.unhandledErrors(beforeFirstReqId).size)
                val beforeFirstLogs = harness.fileTransferDisconnectLogs(beforeFirstReqId)
                assertEquals(1, beforeFirstLogs.size)
                assertEquals(Level.INFO, beforeFirstLogs.single().level)
                assertTrue("direction=AgentPull" in beforeFirstLogs.single().formattedMessage)
                assertTrue("stage=before_first_chunk" in beforeFirstLogs.single().formattedMessage)
                assertTrue("committed=false" in beforeFirstLogs.single().formattedMessage)
            }

            // Backpressure reset under HTTP/2 initialWindowSize = 0 + sibling stream isolation on same connection.
            val backpressureChunks = List(8) { ByteArray(64 * 1024) { idx -> (idx and 0xFF).toByte() } }
            val backpressureCancelled = CompletableDeferred<Unit>()
            val epBackpressure = harness.registerPull(
                transferId = "t-get-backpressure",
                chunks = backpressureChunks,
                onConsume = { sink ->
                    try {
                        for (chunk in backpressureChunks) {
                            sink(chunk)
                        }
                        fileTransferH2Receipt(backpressureChunks.fold(ByteArray(0)) { acc, next -> acc + next })
                    } finally {
                        backpressureCancelled.complete(Unit)
                    }
                },
            )
            val siblingBytes = "sibling-get-ok-after-backpressure-reset".encodeToByteArray()
            val epSibling = harness.registerPull("t-get-sibling", chunks = listOf(siblingBytes))

            FileTransferH2cClient.connect(harness.port, initialWindowSize = 0).use { client ->
                val bpReqId = "req-ft-get-backpressure"
                val bpStream = client.openRequest(
                    method = "GET",
                    path = "$AgentFileTransferPathPrefix/t-get-backpressure",
                    headers = fileTransferH2AuthHeaders(bpReqId),
                    endStream = true,
                )
                val bpHeaders = bpStream.awaitHeaders()
                assertEquals(200, bpHeaders.status)
                assertEquals("no-store", bpHeaders.firstHeader(HttpHeaders.CacheControl))
                // Hold flow-control window at 0 so server blocks in output.writeFully / flush, then reset stream.
                delay(50.milliseconds)
                client.sendReset(bpStream.streamId)
                withTimeout(5.seconds) { backpressureCancelled.await() }

                val bpTrace = harness.awaitRequest(bpReqId)
                assertNull(bpTrace.escapedThrowable)
                assertFalse(500 in bpTrace.respondedStatuses)
                assertFalse(500 in bpTrace.jettySendStatuses)
                assertEquals(0, epBackpressure.completeCalls.get())
                assertEquals(1, epBackpressure.cancelCalls.get())
                assertEquals(0, harness.unhandledErrors(bpReqId).size)
                val bpLogs = harness.fileTransferDisconnectLogs(bpReqId)
                assertEquals(1, bpLogs.size)
                assertEquals(Level.INFO, bpLogs.single().level)
                assertTrue("direction=AgentPull" in bpLogs.single().formattedMessage)
                assertTrue("status=200" in bpLogs.single().formattedMessage)
                assertTrue("committed=true" in bpLogs.single().formattedMessage)

                // Restore window on the SAME HTTP/2 connection and verify sibling GET succeeds cleanly.
                client.updateInitialWindowSize(65_535)
                val siblingReqId = "req-ft-get-sibling"
                val siblingResp = client.get(
                    path = "$AgentFileTransferPathPrefix/t-get-sibling",
                    headers = fileTransferH2AuthHeaders(siblingReqId),
                )
                assertEquals(200, siblingResp.status)
                assertContentEquals(siblingBytes, siblingResp.body)
                harness.awaitRequest(siblingReqId)
                assertEquals(1, epSibling.completeCalls.get())
                assertEquals(0, epSibling.cancelCalls.get())
                assertFalse(client.goAwayReceived.get())
                assertEquals(0, harness.unhandledErrors(siblingReqId).size)
            }
        }

        // 2) Close-phase reset, async Jetty write callback failure, and late callback after settlement.
        run {
            val closeReqId = "req-ft-get-close-rst"
            val asyncReqId = "req-ft-get-async-fail"
            val lateReqId = "req-ft-get-late-callback"
            val closeSendHeld = CompletableDeferred<Unit>()
            val asyncCallbackFired = CompletableDeferred<Unit>()
            val savedLateCallback = AtomicReference<Callback?>(null)
            val smallBody = "small-get-payload".encodeToByteArray()

            withFileTransferH2Server(
                wrapJettyStream = { call, stream ->
                    when (call.callId) {
                        closeReqId -> object : HttpStream by stream {
                            private val committed = AtomicBoolean(false)
                            private val heldLast = AtomicBoolean(false)
                            private val pendingCallback = AtomicReference<Callback?>(null)

                            override fun isCommitted(): Boolean = committed.get() || stream.isCommitted()

                            override fun succeeded() = stream.succeeded()

                            override fun failed(x: Throwable) = stream.failed(x)

                            override fun send(
                                request: MetaData.Request?,
                                response: MetaData.Response?,
                                last: Boolean,
                                content: ByteBuffer?,
                                callback: Callback,
                            ) {
                                if (response != null) committed.set(true)
                                if (last && heldLast.compareAndSet(false, true)) {
                                    pendingCallback.set(callback)
                                    closeSendHeld.complete(Unit)
                                    return
                                }
                                stream.send(request, response, last, content, callback)
                            }

                            override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable {
                                val inner = stream.cancelSend(cause, appCallback)
                                return Runnable {
                                    pendingCallback.getAndSet(null)?.failed(cause)
                                    inner?.run()
                                }
                            }
                        }

                        asyncReqId -> object : HttpStream by stream {
                            private val failedOnce = AtomicBoolean(false)
                            private val committed = AtomicBoolean(false)

                            override fun isCommitted(): Boolean = committed.get() || stream.isCommitted()

                            override fun succeeded() = stream.succeeded()

                            override fun failed(x: Throwable) = stream.failed(x)

                            override fun send(
                                request: MetaData.Request?,
                                response: MetaData.Response?,
                                last: Boolean,
                                content: ByteBuffer?,
                                callback: Callback,
                            ) {
                                if (response != null) committed.set(true)
                                if (failedOnce.compareAndSet(false, true)) {
                                    thread(name = "ft-get-async-write-fail", isDaemon = true) {
                                        asyncCallbackFired.complete(Unit)
                                        callback.failed(EofException("async get reset"))
                                    }
                                    return
                                }
                                callback.failed(EofException("async get reset"))
                            }

                            override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable? =
                                stream.cancelSend(cause, appCallback)
                        }

                        lateReqId -> object : HttpStream.Wrapper(stream) {
                            override fun send(
                                request: MetaData.Request?,
                                response: MetaData.Response?,
                                last: Boolean,
                                content: ByteBuffer?,
                                callback: Callback,
                            ) {
                                if (last) {
                                    savedLateCallback.compareAndSet(null, callback)
                                }
                                super.send(request, response, last, content, callback)
                            }
                        }

                        else -> stream
                    }
                },
            ) { harness ->
                val epClose = harness.registerPull("t-get-close", chunks = listOf(smallBody))
                val epAsync = harness.registerPull("t-get-async", chunks = listOf(smallBody))
                val epLate = harness.registerPull("t-get-late", chunks = listOf(smallBody))

                FileTransferH2cClient.connect(harness.port).use { client ->
                    // 2a) Close-phase reset (last=true frame held until RST_STREAM).
                    val closeStream = client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-get-close",
                        headers = fileTransferH2AuthHeaders(closeReqId),
                        endStream = true,
                    )
                    withTimeout(5.seconds) { closeSendHeld.await() }
                    client.sendReset(closeStream.streamId)

                    val closeTrace = harness.awaitRequest(closeReqId)
                    assertNull(closeTrace.escapedThrowable)
                    assertEquals(0, epClose.completeCalls.get(), "Close-phase write failure must never call endpoint.complete")
                    assertEquals(1, epClose.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(closeReqId).size)
                    val closeLogs = harness.fileTransferDisconnectLogs(closeReqId)
                    assertEquals(1, closeLogs.size)
                    assertEquals(Level.INFO, closeLogs.single().level)
                    assertTrue("direction=AgentPull" in closeLogs.single().formattedMessage)
                    assertTrue("status=200" in closeLogs.single().formattedMessage)

                    // 2b) Async Jetty write callback failure on unrelated thread without MDC.
                    client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-get-async",
                        headers = fileTransferH2AuthHeaders(asyncReqId),
                        endStream = true,
                    )
                    withTimeout(5.seconds) { asyncCallbackFired.await() }

                    val asyncTrace = harness.awaitRequest(asyncReqId)
                    assertNull(asyncTrace.escapedThrowable)
                    assertEquals(0, epAsync.completeCalls.get())
                    assertEquals(1, epAsync.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(asyncReqId).size)
                    val asyncLogs = harness.fileTransferDisconnectLogs(asyncReqId)
                    assertEquals(1, asyncLogs.size)
                    assertEquals(Level.INFO, asyncLogs.single().level)
                    assertTrue("requestId=$asyncReqId" in asyncLogs.single().formattedMessage)
                    assertTrue("direction=AgentPull" in asyncLogs.single().formattedMessage)

                    // 2c) Late callback firing AFTER normal GET settlement must not double-settle or cancel.
                    val lateResp = client.get(
                        path = "$AgentFileTransferPathPrefix/t-get-late",
                        headers = fileTransferH2AuthHeaders(lateReqId),
                    )
                    assertEquals(200, lateResp.status)
                    assertContentEquals(smallBody, lateResp.body)
                    harness.awaitRequest(lateReqId)
                    assertEquals(1, epLate.completeCalls.get())
                    assertEquals(0, epLate.cancelCalls.get())

                    val lateCb = assertNotNull(savedLateCallback.get())
                    lateCb.failed(EofException("late callback after settlement"))
                    assertEquals(1, epLate.completeCalls.get(), "Late callback must not re-complete endpoint")
                    assertEquals(0, epLate.cancelCalls.get(), "Late callback must not abort already-settled endpoint")
                    assertEquals(0, harness.unhandledErrors(lateReqId).size)
                }
            }
        }
    }

    test("negative cases preserve Redis/source/digest/limit/short-body errors, addSuppressed cleanup diagnostics, and CancellationException semantics even during concurrent reset") {
        // 1) PUT negative cases: Redis send, Redis finish, FileTransferLimitExceeded, short-body EOF (without & with concurrent reset + cancel error),
        //    and unproven ChannelReadException (without peerClosed or Jetty EofException).
        run {
            val unprovenReadReqId = "req-ft-neg-unproven-read"
            val shortResetId = "req-ft-neg-short-reset"
            val limitResetId = "req-ft-neg-limit-reset"
            val injectedUnproven = AtomicBoolean(false)

            withFileTransferH2Server(
                onReceiveChannel = { call, channel ->
                    when (call.callId) {
                        unprovenReadReqId -> if (injectedUnproven.compareAndSet(false, true)) {
                            FileTransferH2FailingReadChannel(
                                failWith = { throw ChannelReadException("local decode bug", IllegalStateException("bug")) },
                            )
                        } else {
                            channel
                        }
                        shortResetId -> ByteReadChannel("hello".encodeToByteArray())
                        limitResetId -> ByteReadChannel("1234567890".encodeToByteArray())
                        else -> channel
                    }
                },
            ) { harness ->
                val epUnproven = harness.registerPush("t-neg-unproven-read", maxBytes = 1024L)
                val epRedisSendNoReset = harness.registerPush(
                    transferId = "t-neg-send-no-reset",
                    maxBytes = 1024L,
                    onSend = { throw IOException("redis send failed") },
                )
                val epRedisFinishNoReset = harness.registerPush(
                    transferId = "t-neg-finish-no-reset",
                    maxBytes = 1024L,
                    onFinish = { throw IOException("redis finish failed") },
                )

                val sendConcurrentEntered = CompletableDeferred<Unit>()
                val releaseSendConcurrent = CountDownLatch(1)
                val sendCleanupError = IOException("redis cancel failed on send")
                val sendPrimaryError = IOException("redis send failed during reset")
                val epRedisSendReset = harness.registerPush(
                    transferId = "t-neg-send-reset",
                    maxBytes = 1024L,
                    onSend = {
                        sendConcurrentEntered.complete(Unit)
                        withContext(Dispatchers.IO) {
                            assertTrue(releaseSendConcurrent.await(5, TimeUnit.SECONDS))
                        }
                        throw sendPrimaryError
                    },
                    onCancel = { throw sendCleanupError },
                )

                val finishConcurrentEntered = CompletableDeferred<Unit>()
                val releaseFinishConcurrent = CountDownLatch(1)
                val finishCleanupError = IOException("redis cancel failed on finish")
                val finishPrimaryError = IOException("redis finish failed during reset")
                val epRedisFinishReset = harness.registerPush(
                    transferId = "t-neg-finish-reset",
                    maxBytes = 1024L,
                    onFinish = {
                        finishConcurrentEntered.complete(Unit)
                        withContext(Dispatchers.IO) {
                            assertTrue(releaseFinishConcurrent.await(5, TimeUnit.SECONDS))
                        }
                        throw finishPrimaryError
                    },
                    onCancel = { throw finishCleanupError },
                )

                val shortConcurrentEntered = CompletableDeferred<Unit>()
                val releaseShortConcurrent = CountDownLatch(1)
                val shortCleanupError = IOException("redis cancel failed on short body")
                val epShortReset = harness.registerPush(
                    transferId = "t-neg-short-reset",
                    maxBytes = 1024L,
                    onSend = {
                        shortConcurrentEntered.complete(Unit)
                        withContext(Dispatchers.IO) {
                            assertTrue(releaseShortConcurrent.await(5, TimeUnit.SECONDS))
                        }
                    },
                    onCancel = { throw shortCleanupError },
                )

                val limitConcurrentEntered = CompletableDeferred<Unit>()
                val releaseLimitConcurrent = CountDownLatch(1)
                val limitCleanupError = IOException("redis cancel failed on limit exceeded")
                val epLimitReset = harness.registerPush(
                    transferId = "t-neg-limit-reset",
                    maxBytes = 8L,
                    chunkBytes = 5,
                    onSend = {
                        limitConcurrentEntered.complete(Unit)
                        withContext(Dispatchers.IO) {
                            assertTrue(releaseLimitConcurrent.await(5, TimeUnit.SECONDS))
                        }
                    },
                    onCancel = { throw limitCleanupError },
                )

                FileTransferH2cClient.connect(harness.port).use { client ->
                    // 1a) Unproven ChannelReadException without peerClosed -> 400 (NOT read disconnect).
                    val unprovenResp = client.put(
                        path = "$AgentFileTransferPathPrefix/t-neg-unproven-read",
                        body = "abc".encodeToByteArray(),
                        headers = fileTransferH2AuthHeaders(unprovenReadReqId, contentLength = 3L),
                    )
                    assertEquals(400, unprovenResp.status)
                    harness.awaitRequest(unprovenReadReqId)
                    assertEquals(1, epUnproven.cancelCalls.get())
                    assertEquals(0, harness.fileTransferDisconnectLogs(unprovenReadReqId).size)

                    // 1b) Redis send & finish failures without reset -> 400 + 0 disconnect logs.
                    val sendNoResetId = "req-ft-neg-send-no-reset"
                    assertEquals(
                        400,
                        client.put(
                            "$AgentFileTransferPathPrefix/t-neg-send-no-reset",
                            "hello".encodeToByteArray(),
                            fileTransferH2AuthHeaders(sendNoResetId, contentLength = 5L),
                        ).status,
                    )
                    harness.awaitRequest(sendNoResetId)
                    assertEquals(1, epRedisSendNoReset.cancelCalls.get())
                    assertEquals(0, harness.fileTransferDisconnectLogs(sendNoResetId).size)

                    val finishNoResetId = "req-ft-neg-finish-no-reset"
                    assertEquals(
                        400,
                        client.put(
                            "$AgentFileTransferPathPrefix/t-neg-finish-no-reset",
                            "hello".encodeToByteArray(),
                            fileTransferH2AuthHeaders(finishNoResetId, contentLength = 5L),
                        ).status,
                    )
                    harness.awaitRequest(finishNoResetId)
                    assertEquals(1, epRedisFinishNoReset.cancelCalls.get())
                    assertEquals(0, harness.fileTransferDisconnectLogs(finishNoResetId).size)

                    // 1c) Redis send failure WITH concurrent HTTP/2 reset -> preserves 400 mapping, original exception & addSuppressed cleanup.
                    val sendResetId = "req-ft-neg-send-reset"
                    val sendStream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-neg-send-reset",
                        headers = fileTransferH2AuthHeaders(sendResetId, contentLength = 5L),
                        endStream = false,
                    )
                    client.sendData(sendStream.streamId, "hello".encodeToByteArray(), endStream = true)
                    withTimeout(5.seconds) { sendConcurrentEntered.await() }
                    client.sendReset(sendStream.streamId)
                    harness.awaitPeerClosed(sendResetId)
                    releaseSendConcurrent.countDown()

                    val sendResetTrace = harness.awaitRequest(sendResetId)
                    val sendResetEscaped = assertIs<ChannelWriteException>(sendResetTrace.escapedThrowable)
                    assertTrue(sendResetEscaped.isPureResponseWriteDisconnect())
                    val sendSuppressed = fileTransferH2FindMatchingSuppressed(sendResetEscaped, sendPrimaryError)
                    assertNotNull(sendSuppressed)
                    assertTrue(fileTransferH2HasSuppressedCause(sendSuppressed, sendCleanupError))
                    assertEquals(1, epRedisSendReset.cancelCalls.get())
                    val sendResetLogs = harness.fileTransferDisconnectLogs(sendResetId)
                    assertEquals(1, sendResetLogs.size)
                    assertTrue("stage=error_response" in sendResetLogs.single().formattedMessage)
                    assertTrue("status=400" in sendResetLogs.single().formattedMessage)

                    // 1d) Redis finish failure WITH concurrent HTTP/2 reset -> preserves 400 mapping, original exception & addSuppressed.
                    val finishResetId = "req-ft-neg-finish-reset"
                    val finishStream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-neg-finish-reset",
                        headers = fileTransferH2AuthHeaders(finishResetId, contentLength = 5L),
                        endStream = false,
                    )
                    client.sendData(finishStream.streamId, "hello".encodeToByteArray(), endStream = true)
                    withTimeout(5.seconds) { finishConcurrentEntered.await() }
                    client.sendReset(finishStream.streamId)
                    harness.awaitPeerClosed(finishResetId)
                    releaseFinishConcurrent.countDown()

                    val finishResetTrace = harness.awaitRequest(finishResetId)
                    val finishResetEscaped = assertIs<ChannelWriteException>(finishResetTrace.escapedThrowable)
                    assertTrue(finishResetEscaped.isPureResponseWriteDisconnect())
                    val finishSuppressed = fileTransferH2FindMatchingSuppressed(finishResetEscaped, finishPrimaryError)
                    assertNotNull(finishSuppressed)
                    assertTrue(fileTransferH2HasSuppressedCause(finishSuppressed, finishCleanupError))
                    assertEquals(1, epRedisFinishReset.cancelCalls.get())
                    val finishResetLogs = harness.fileTransferDisconnectLogs(finishResetId)
                    assertEquals(1, finishResetLogs.size)
                    assertTrue("stage=error_response" in finishResetLogs.single().formattedMessage)
                    assertTrue("status=400" in finishResetLogs.single().formattedMessage)

                    // 1e) Ordinary short-body clean EOF WITH concurrent HTTP/2 reset -> preserves 400 mapping & addSuppressed.
                    val shortStream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-neg-short-reset",
                        headers = fileTransferH2AuthHeaders(shortResetId, contentLength = 50L),
                        endStream = false,
                    )
                    client.sendData(shortStream.streamId, ByteArray(50) { 0x62 }, endStream = true)
                    withTimeout(5.seconds) { shortConcurrentEntered.await() }
                    client.sendReset(shortStream.streamId)
                    harness.awaitPeerClosed(shortResetId)
                    releaseShortConcurrent.countDown()

                    val shortResetTrace = harness.awaitRequest(shortResetId)
                    val shortResetEscaped = assertIs<ChannelWriteException>(shortResetTrace.escapedThrowable)
                    assertTrue(shortResetEscaped.isPureResponseWriteDisconnect())
                    val shortPrimary = fileTransferH2AllSuppressed(shortResetEscaped).filterIsInstance<IOException>().firstOrNull()
                    assertNotNull(shortPrimary)
                    assertTrue(fileTransferH2HasSuppressedCause(shortPrimary, shortCleanupError))
                    assertEquals(1, epShortReset.cancelCalls.get())
                    val shortResetLogs = harness.fileTransferDisconnectLogs(shortResetId)
                    assertEquals(1, shortResetLogs.size)
                    assertTrue("stage=error_response" in shortResetLogs.single().formattedMessage)
                    assertTrue("status=400" in shortResetLogs.single().formattedMessage)

                    // 1f) FileTransferLimitExceeded WITH concurrent HTTP/2 reset -> preserves 413 mapping & addSuppressed.
                    val limitStream = client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-neg-limit-reset",
                        headers = fileTransferH2AuthHeaders(limitResetId, contentLength = null),
                        endStream = false,
                    )
                    client.sendData(limitStream.streamId, "1234567890".encodeToByteArray(), endStream = true)
                    withTimeout(5.seconds) { limitConcurrentEntered.await() }
                    client.sendReset(limitStream.streamId)
                    harness.awaitPeerClosed(limitResetId)
                    releaseLimitConcurrent.countDown()

                    val limitResetTrace = harness.awaitRequest(limitResetId)
                    val limitResetEscaped = assertIs<ChannelWriteException>(limitResetTrace.escapedThrowable)
                    assertTrue(limitResetEscaped.isPureResponseWriteDisconnect())
                    val limitPrimary = fileTransferH2AllSuppressed(limitResetEscaped)
                        .filterIsInstance<FileTransferLimitExceeded>().firstOrNull()
                    assertNotNull(limitPrimary)
                    assertTrue(fileTransferH2HasSuppressedCause(limitPrimary, limitCleanupError))
                    assertEquals(1, epLimitReset.cancelCalls.get())
                    val limitResetLogs = harness.fileTransferDisconnectLogs(limitResetId)
                    assertEquals(1, limitResetLogs.size)
                    assertTrue("stage=error_response" in limitResetLogs.single().formattedMessage)
                    assertTrue("status=413" in limitResetLogs.single().formattedMessage)
                }
            }
        }

        // 2) GET negative cases:
        //    - drainFile failure before first chunk (without & with concurrent reset -> 502, NOT before_first_chunk disconnect)
        //    - post-commit digest mismatch (local abort resets stream -> client sees RST_STREAM, NOT clean EOF; preserves mismatch + addSuppressed)
        //    - post-commit source EOFException during concurrent peerClosed -> logged as ERROR (NOT swallowed as client disconnect)
        run {
            val drainFailBeforeFirstError = IOException("redis drain failed before first chunk")
            val drainConcurrentEntered = CompletableDeferred<Unit>()
            val releaseDrainConcurrent = CountDownLatch(1)
            val drainConcurrentPrimary = EOFException("file source EOF before first chunk")
            val drainConcurrentCleanup = IOException("redis cancel failed on drain")

            val mismatchCleanupError = IOException("redis cancel failed on digest mismatch")
            val sourceEofAfterCommitReqId = "req-ft-neg-get-source-eof-postcommit"
            val sourceEofCleanupError = IOException("redis cancel failed on source EOF")
            val sourceEofPrimary = EOFException("file source truncated after commit")

            withFileTransferH2Server { harness ->
                val epDrain502 = harness.registerPull(
                    transferId = "t-neg-get-502",
                    chunks = emptyList(),
                    onConsume = { throw drainFailBeforeFirstError },
                )
                val epDrainConcurrent = harness.registerPull(
                    transferId = "t-neg-get-502-reset",
                    chunks = emptyList(),
                    onConsume = {
                        drainConcurrentEntered.complete(Unit)
                        withContext(Dispatchers.IO + NonCancellable) {
                            assertTrue(releaseDrainConcurrent.await(5, TimeUnit.SECONDS))
                            throw drainConcurrentPrimary
                        }
                    },
                    onCancel = { throw drainConcurrentCleanup },
                )
                val epDigestMismatch = harness.registerPull(
                    transferId = "t-neg-get-digest-mismatch",
                    chunks = listOf("first-chunk-".encodeToByteArray(), "second-chunk".encodeToByteArray()),
                    receiptOverride = "24:${"0".repeat(64)}",
                    onCancel = { throw mismatchCleanupError },
                )
                val epSourceEofPostCommit = harness.registerPull(
                    transferId = "t-neg-get-source-eof-postcommit",
                    chunks = listOf("first-chunk-".encodeToByteArray(), "second-chunk".encodeToByteArray()),
                    onConsume = { sink ->
                        sink("first-chunk-".encodeToByteArray())
                        // Throw a real source EOFException after 200 commits; local abort will also flip peerClosed.
                        throw sourceEofPrimary
                    },
                    onCancel = { throw sourceEofCleanupError },
                )

                FileTransferH2cClient.connect(harness.port).use { client ->
                    // 2a) Pre-first-chunk drainFile error without reset -> 502 + no-store + 0 disconnect logs.
                    val drain502ReqId = "req-ft-neg-get-502"
                    val drain502Resp = client.get(
                        path = "$AgentFileTransferPathPrefix/t-neg-get-502",
                        headers = fileTransferH2AuthHeaders(drain502ReqId),
                    )
                    assertEquals(502, drain502Resp.status)
                    assertEquals("no-store", drain502Resp.firstHeader(HttpHeaders.CacheControl))
                    harness.awaitRequest(drain502ReqId)
                    assertEquals(0, epDrain502.completeCalls.get())
                    assertEquals(1, epDrain502.cancelCalls.get())
                    assertEquals(0, harness.fileTransferDisconnectLogs(drain502ReqId).size)

                    // 2b) Pre-first-chunk source EOFException WITH concurrent reset -> preserves 502 error_response, original EOF & addSuppressed.
                    val drainResetReqId = "req-ft-neg-get-502-reset"
                    val drainResetStream = client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-neg-get-502-reset",
                        headers = fileTransferH2AuthHeaders(drainResetReqId),
                        endStream = true,
                    )
                    withTimeout(5.seconds) { drainConcurrentEntered.await() }
                    client.sendReset(drainResetStream.streamId)
                    harness.awaitPeerClosed(drainResetReqId)
                    releaseDrainConcurrent.countDown()

                    val drainResetTrace = harness.awaitRequest(drainResetReqId)
                    val drainResetEscaped = assertIs<ChannelWriteException>(drainResetTrace.escapedThrowable)
                    assertTrue(drainResetEscaped.isPureResponseWriteDisconnect())
                    val drainSuppressed = fileTransferH2FindMatchingSuppressed(drainResetEscaped, drainConcurrentPrimary)
                    assertNotNull(drainSuppressed)
                    assertTrue(fileTransferH2HasSuppressedCause(drainSuppressed, drainConcurrentCleanup))
                    assertEquals(0, epDrainConcurrent.completeCalls.get())
                    assertEquals(1, epDrainConcurrent.cancelCalls.get())
                    val drainResetLogs = harness.fileTransferDisconnectLogs(drainResetReqId)
                    assertEquals(1, drainResetLogs.size)
                    assertTrue("stage=error_response" in drainResetLogs.single().formattedMessage)
                    assertTrue("status=502" in drainResetLogs.single().formattedMessage)

                    // 2c) Post-commit digest mismatch -> resets stream (client gets RST_STREAM, NOT clean EOF), preserves error & addSuppressed, 0 disconnect logs.
                    val mismatchReqId = "req-ft-neg-get-mismatch"
                    val mismatchStream = client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-neg-get-digest-mismatch",
                        headers = fileTransferH2AuthHeaders(mismatchReqId),
                        endStream = true,
                    )
                    val mismatchHeaders = mismatchStream.awaitHeaders()
                    assertEquals(200, mismatchHeaders.status)
                    val resetError = assertFailsWith<IOException> { mismatchStream.awaitResponse() }
                    assertTrue("reset" in resetError.message.orEmpty(), "Expected HTTP/2 stream reset, got: $resetError")

                    harness.awaitRequest(mismatchReqId)
                    assertEquals(0, epDigestMismatch.completeCalls.get())
                    assertEquals(1, epDigestMismatch.cancelCalls.get())
                    assertEquals(0, harness.fileTransferDisconnectLogs(mismatchReqId).size)
                    val mismatchErrors = harness.errorLogs(mismatchReqId)
                    assertTrue(mismatchErrors.isNotEmpty(), "Digest mismatch after commit must be logged as ERROR")
                    assertTrue(
                        mismatchErrors.any { event ->
                            fileTransferH2ProxyHasSuppressed(event.throwableProxy, mismatchCleanupError.message.orEmpty())
                        },
                        "Expected digest mismatch ERROR log to include addSuppressed cleanup diagnostic",
                    )

                    // 2d) Post-commit source EOFException -> logged as ERROR with addSuppressed, 0 disconnect logs.
                    val eofStream = client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-neg-get-source-eof-postcommit",
                        headers = fileTransferH2AuthHeaders(sourceEofAfterCommitReqId),
                        endStream = true,
                    )
                    assertEquals(200, eofStream.awaitHeaders().status)
                    assertFailsWith<IOException> { eofStream.awaitResponse() }

                    val eofTrace = harness.awaitRequest(sourceEofAfterCommitReqId)
                    assertEquals(0, epSourceEofPostCommit.completeCalls.get())
                    assertEquals(1, epSourceEofPostCommit.cancelCalls.get())
                    assertEquals(0, harness.fileTransferDisconnectLogs(sourceEofAfterCommitReqId).size)
                    val eofErrors = harness.errorLogs(sourceEofAfterCommitReqId)
                    assertTrue(eofErrors.isNotEmpty(), "Post-commit source EOFException must not be swallowed by StatusPages")
                    assertTrue(
                        eofErrors.any { event ->
                            fileTransferH2ProxyHasSuppressed(event.throwableProxy, sourceEofCleanupError.message.orEmpty())
                        },
                        "Expected post-commit source EOFException ERROR log to include addSuppressed cleanup diagnostic",
                    )
                    assertNull(eofTrace.escapedThrowable?.takeIf { it is FileTransferRequestReadDisconnectException })
                }
            }
        }

        // 3) Original CancellationException propagates untouched across PUT read, PUT 204 write, GET before first chunk, and GET write.
        run {
            val putReadCancelId = "req-ft-neg-cancel-put-read"
            val putWriteCancelId = "req-ft-neg-cancel-put-204"
            val getBeforeFirstCancelId = "req-ft-neg-cancel-get-before-first"
            val getWriteCancelId = "req-ft-neg-cancel-get-write"
            val putWriteCancelInjected = AtomicBoolean(false)
            val getWriteCancelInjected = AtomicBoolean(false)

            withFileTransferH2Server(
                onReceiveChannel = { call, channel ->
                    if (call.callId == putReadCancelId) {
                        FileTransferH2FailingReadChannel(failWith = { throw CancellationException("put read cancelled") })
                    } else {
                        channel
                    }
                },
                beforeEngine = { call ->
                    if (call.callId == putWriteCancelId && putWriteCancelInjected.compareAndSet(false, true)) {
                        throw CancellationException("put 204 write cancelled")
                    }
                    if (call.callId == getWriteCancelId && getWriteCancelInjected.compareAndSet(false, true)) {
                        throw CancellationException("get write cancelled")
                    }
                },
            ) { harness ->
                val epPutReadCancel = harness.registerPush("t-cancel-put-read", maxBytes = 1024L)
                val epPutWriteCancel = harness.registerPush("t-cancel-put-204", maxBytes = 1024L)
                val epGetBeforeCancel = harness.registerPull(
                    transferId = "t-cancel-get-before",
                    chunks = emptyList(),
                    onConsume = { throw CancellationException("get drain cancelled") },
                )
                val epGetWriteCancel = harness.registerPull("t-cancel-get-write", chunks = listOf("abc".encodeToByteArray()))

                FileTransferH2cClient.connect(harness.port).use { client ->
                    client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-cancel-put-read",
                        headers = fileTransferH2AuthHeaders(putReadCancelId, contentLength = 3L),
                        endStream = false,
                    ).also { client.sendData(it.streamId, "abc".encodeToByteArray(), endStream = true) }
                    val t1 = harness.awaitRequest(putReadCancelId)
                    assertIs<CancellationException>(t1.escapedThrowable)
                    assertEquals(1, epPutReadCancel.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(putReadCancelId).size)
                    assertEquals(0, harness.fileTransferDisconnectLogs(putReadCancelId).size)

                    client.openRequest(
                        method = "PUT",
                        path = "$AgentFileTransferPathPrefix/t-cancel-put-204",
                        headers = fileTransferH2AuthHeaders(putWriteCancelId, contentLength = 3L),
                        endStream = false,
                    ).also { client.sendData(it.streamId, "abc".encodeToByteArray(), endStream = true) }
                    val t2 = harness.awaitRequest(putWriteCancelId)
                    val c2 = assertIs<CancellationException>(t2.escapedThrowable)
                    assertFalse(c2.isPureResponseWriteDisconnect())
                    assertEquals(1, epPutWriteCancel.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(putWriteCancelId).size)
                    assertEquals(0, harness.fileTransferDisconnectLogs(putWriteCancelId).size)

                    client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-cancel-get-before",
                        headers = fileTransferH2AuthHeaders(getBeforeFirstCancelId),
                        endStream = true,
                    )
                    val t3 = harness.awaitRequest(getBeforeFirstCancelId)
                    assertIs<CancellationException>(t3.escapedThrowable)
                    assertEquals(0, epGetBeforeCancel.completeCalls.get())
                    assertEquals(1, epGetBeforeCancel.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(getBeforeFirstCancelId).size)
                    assertEquals(0, harness.fileTransferDisconnectLogs(getBeforeFirstCancelId).size)

                    client.openRequest(
                        method = "GET",
                        path = "$AgentFileTransferPathPrefix/t-cancel-get-write",
                        headers = fileTransferH2AuthHeaders(getWriteCancelId),
                        endStream = true,
                    )
                    val t4 = harness.awaitRequest(getWriteCancelId)
                    assertIs<CancellationException>(t4.escapedThrowable)
                    assertEquals(0, epGetWriteCancel.completeCalls.get())
                    assertEquals(1, epGetWriteCancel.cancelCalls.get())
                    assertEquals(0, harness.unhandledErrors(getWriteCancelId).size)
                    assertEquals(0, harness.fileTransferDisconnectLogs(getWriteCancelId).size)
                }
            }
        }
    }
}

private fun fileTransferH2AllSuppressed(failure: Throwable): List<Throwable> =
    failure.businessFailureCauses().flatMap { it.suppressed.asSequence() }.toList()

private fun fileTransferH2FindMatchingSuppressed(outer: Throwable, expected: Throwable): Throwable? =
    fileTransferH2AllSuppressed(outer).firstOrNull { candidate ->
        candidate === expected ||
            candidate.businessFailureCauses().any { it === expected } ||
            (candidate::class == expected::class && candidate.message == expected.message)
    }

private fun fileTransferH2HasSuppressedCause(primary: Throwable, expectedSuppressed: Throwable): Boolean =
    fileTransferH2AllSuppressed(primary).any { candidate ->
        candidate === expectedSuppressed ||
            candidate.businessFailureCauses().any { it === expectedSuppressed } ||
            (candidate::class == expectedSuppressed::class && candidate.message == expectedSuppressed.message)
    }

private fun fileTransferH2ProxyHasSuppressed(proxy: IThrowableProxy?, expectedMessage: String): Boolean {
    var current = proxy
    var depth = 0
    while (current != null && depth < 16) {
        if (current.suppressed.orEmpty().any { it.message?.contains(expectedMessage) == true }) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

private fun fileTransferH2Receipt(bytes: ByteArray): String {
    val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    return "${bytes.size}:$sha256"
}

private fun fileTransferH2AuthHeaders(
    requestId: String,
    token: String = FileTransferH2TokenPrimary,
    contentLength: Long? = null,
): Map<String, String> = buildMap {
    put(HttpHeaders.Authorization, "Bearer $token")
    put(HttpHeaders.XRequestId, requestId)
    if (contentLength != null) {
        put(HttpHeaders.ContentLength, contentLength.toString())
    }
}

private suspend fun fileTransferH2AwaitPeerClosed(call: ApplicationCall) {
    withTimeout(5.seconds) {
        while (!call.peerClosed()) {
            delay(1.milliseconds)
        }
    }
}

@OptIn(InternalAPI::class)
private class FileTransferH2FailingReadChannel(
    private val failWith: suspend () -> Nothing,
) : ByteReadChannel {
    private val buffer = Buffer()
    override val closedCause: Throwable? = null
    override val isClosedForRead: Boolean = false
    override val readBuffer: Source get() = buffer

    override suspend fun awaitContent(min: Int): Boolean = failWith()

    override fun cancel(cause: Throwable?) = Unit
}

@OptIn(InternalAPI::class)
private class FileTransferH2ClosedCauseReadChannel(
    override val closedCause: Throwable,
) : ByteReadChannel {
    private val buffer = Buffer()
    override val isClosedForRead: Boolean = true
    override val readBuffer: Source get() = buffer

    override suspend fun awaitContent(min: Int): Boolean = false

    override fun cancel(cause: Throwable?) = Unit
}

@OptIn(InternalAPI::class)
private class FileTransferH2ObservingReadChannel(
    private val delegate: ByteReadChannel,
    private val onCancel: () -> Unit,
) : ByteReadChannel {
    override val closedCause: Throwable? get() = delegate.closedCause
    override val isClosedForRead: Boolean get() = delegate.isClosedForRead
    override val readBuffer: Source get() = delegate.readBuffer

    override suspend fun awaitContent(min: Int): Boolean = delegate.awaitContent(min)

    override fun cancel(cause: Throwable?) {
        onCancel()
        delegate.cancel(cause)
    }
}

private class FileTransferH2FakeEndpoint(
    override val generation: Long,
    override val metadata: String,
    override val chunkBytes: Int = 64 * 1024,
    private val pullChunks: List<ByteArray> = emptyList(),
    private val receiptOverride: String? = null,
    private val onSend: (suspend (ByteArray) -> Unit)? = null,
    private val onFinish: (suspend (String) -> Unit)? = null,
    private val onConsume: (suspend (suspend (ByteArray) -> Unit) -> String)? = null,
    private val onComplete: (suspend (String) -> Unit)? = null,
    private val onCancel: (suspend () -> Unit)? = null,
) : BoundedByteStream {
    private val sentLock = Any()
    private val sentBuffer = ByteArrayOutputStream()
    private val cancelledSignal = CompletableDeferred<Unit>()
    val finishCalls = AtomicInteger(0)
    val finishedReceipt = AtomicReference<String?>(null)
    val completeCalls = AtomicInteger(0)
    val completedReceipt = AtomicReference<String?>(null)
    val cancelCalls = AtomicInteger(0)

    fun receivedBytes(): ByteArray = synchronized(sentLock) { sentBuffer.toByteArray() }

    override suspend fun awaitClaimed() = Unit
    override suspend fun isClaimed(): Boolean = true

    override suspend fun send(bytes: ByteArray) {
        onSend?.invoke(bytes)
        synchronized(sentLock) { sentBuffer.write(bytes) }
    }

    override suspend fun finish(receipt: String) {
        finishCalls.incrementAndGet()
        finishedReceipt.set(receipt)
        onFinish?.invoke(receipt)
    }

    override suspend fun consume(sink: suspend (ByteArray) -> Unit): String {
        val custom = onConsume
        if (custom != null) return custom(sink)
        val total = ByteArrayOutputStream()
        for (chunk in pullChunks) {
            sink(chunk)
            total.write(chunk)
        }
        return receiptOverride ?: fileTransferH2Receipt(total.toByteArray())
    }

    override suspend fun complete(receipt: String) {
        completeCalls.incrementAndGet()
        completedReceipt.set(receipt)
        onComplete?.invoke(receipt)
    }

    override suspend fun awaitCompletion(): String = completedReceipt.get().orEmpty()

    override suspend fun cancel() {
        cancelCalls.incrementAndGet()
        cancelledSignal.complete(Unit)
        onCancel?.invoke()
    }

    override suspend fun awaitCancellation(): Nothing {
        cancelledSignal.await()
        throw IOException("Byte stream closed.")
    }
}

private class FileTransferH2FakeStreamFactory : BoundedByteStreamFactory {
    private data class Entry(
        val owner: String,
        val direction: String,
        val endpoint: FileTransferH2FakeEndpoint,
        val onClaim: (suspend () -> Unit)? = null,
        val claimed: AtomicBoolean = AtomicBoolean(false),
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun register(
        transferId: String,
        owner: EnvironmentId,
        direction: FileTransferDirection,
        endpoint: FileTransferH2FakeEndpoint,
        onClaim: (suspend () -> Unit)? = null,
    ) {
        entries["file:$transferId"] = Entry(owner.value, direction.name, endpoint, onClaim)
    }

    override suspend fun create(
        id: String,
        owner: String,
        direction: String,
        generation: Long,
        creatorWrites: Boolean,
        ttl: Duration,
        metadata: String,
    ): BoundedByteStream = error("Unused in route test")

    override suspend fun claim(id: String, owner: String, direction: String): BoundedByteStream.Claim {
        val entry = entries[id] ?: return BoundedByteStream.Claim.Gone
        if (entry.owner != owner) return BoundedByteStream.Claim.Forbidden
        if (entry.direction != direction) return BoundedByteStream.Claim.WrongDirection
        if (!entry.claimed.compareAndSet(false, true)) return BoundedByteStream.Claim.Gone
        entry.onClaim?.invoke()
        return BoundedByteStream.Claim.Accepted(entry.endpoint)
    }
}

private class FileTransferH2FakeOwners : EnvironmentOwnerDirectory {
    private val owners = ConcurrentHashMap<EnvironmentId, EnvironmentOwner>().apply {
        put(
            FileTransferH2EnvPrimary,
            EnvironmentOwner(
                generation = ConnectionGeneration(FileTransferH2Generation),
                replicaId = "replica-ft-h2",
                kodexHome = "/tmp/kodex-home",
            ),
        )
    }

    override val changes: String = "ft-h2-changes"
    override fun takeover(id: EnvironmentId): String = "ft-h2-takeover:${id.value}"
    override suspend fun current(id: EnvironmentId): EnvironmentOwner? = owners[id]
    override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> =
        ids.mapNotNull { id -> owners[id]?.let { id to it } }.toMap()
    override suspend fun signal(channel: String) = Unit
    override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean = true
    override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean = true
    override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean = true
    override suspend fun <T> withSubscription(
        channel: String,
        capacity: Int,
        block: suspend (ReceiveChannel<*>) -> T,
    ): T {
        val ch = Channel<Unit>(capacity)
        return try {
            block(ch)
        } finally {
            ch.close()
        }
    }
}

private class FileTransferH2UnusedStore : EnvironmentStore {
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.Default
    override fun listEnvironments(): List<PersistedEnvironmentRecord> = emptyList()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = false
    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord = error("unused")
    override fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration? = null
    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean = false
    override fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant,
        generation: ConnectionGeneration,
    ): Boolean = false
    override fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? = null
    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? = null
}

private class FileTransferH2UnusedCommandStore : EnvironmentCommandStore {
    override fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute = object : CommandRoute {
        override val stream: String = "unused"
        override suspend fun enqueue(key: String, kind: String, payload: String): Boolean = false
        override suspend fun missing(keys: Array<String>): List<String> = emptyList()
        override suspend fun peek(): List<String>? = null
        override suspend fun reply(key: String): String? = null
        override suspend fun release(key: String) = Unit
        override suspend fun claim(key: String, entryId: String): String? = null
        override suspend fun admit(key: String): Boolean = false
        override suspend fun finish(key: String, reply: String) = Unit
    }
}

private class FileTransferH2RequestTrace {
    @Volatile
    var call: ApplicationCall? = null

    @Volatile
    var protocol: String? = null

    @Volatile
    var escapedThrowable: Throwable? = null

    val respondedStatuses = CopyOnWriteArrayList<Int>()
    val jettySendStatuses = CopyOnWriteArrayList<Int>()
    val peerResetObserved = CompletableDeferred<Unit>()
    val pipelineFinished = CompletableDeferred<Unit>()
    val jettyCompleted = CompletableDeferred<Unit>()
}

private class FileTransferH2LogAppender : AppenderBase<ILoggingEvent>() {
    val events = CopyOnWriteArrayList<ILoggingEvent>()

    override fun append(eventObject: ILoggingEvent) {
        events.add(eventObject)
    }
}

private class FileTransferH2TestHarness(
    val port: Int,
    private val streamFactory: FileTransferH2FakeStreamFactory,
    private val traces: ConcurrentHashMap<String, FileTransferH2RequestTrace>,
    private val appender: FileTransferH2LogAppender,
) {
    fun registerPush(
        transferId: String,
        maxBytes: Long? = null,
        chunkBytes: Int = 64 * 1024,
        generation: Long = FileTransferH2Generation,
        owner: EnvironmentId = FileTransferH2EnvPrimary,
        onClaim: (suspend () -> Unit)? = null,
        onSend: (suspend (ByteArray) -> Unit)? = null,
        onFinish: (suspend (String) -> Unit)? = null,
        onCancel: (suspend () -> Unit)? = null,
    ): FileTransferH2FakeEndpoint {
        val endpoint = FileTransferH2FakeEndpoint(
            generation = generation,
            metadata = maxBytes?.toString().orEmpty(),
            chunkBytes = chunkBytes,
            onSend = onSend,
            onFinish = onFinish,
            onCancel = onCancel,
        )
        streamFactory.register(transferId, owner, FileTransferDirection.AgentPush, endpoint, onClaim)
        return endpoint
    }

    fun registerPull(
        transferId: String,
        chunks: List<ByteArray>,
        contentLength: Long? = chunks.sumOf { it.size.toLong() },
        generation: Long = FileTransferH2Generation,
        owner: EnvironmentId = FileTransferH2EnvPrimary,
        receiptOverride: String? = null,
        onConsume: (suspend (suspend (ByteArray) -> Unit) -> String)? = null,
        onComplete: (suspend (String) -> Unit)? = null,
        onCancel: (suspend () -> Unit)? = null,
    ): FileTransferH2FakeEndpoint {
        val endpoint = FileTransferH2FakeEndpoint(
            generation = generation,
            metadata = contentLength?.toString().orEmpty(),
            pullChunks = chunks,
            receiptOverride = receiptOverride,
            onConsume = onConsume,
            onComplete = onComplete,
            onCancel = onCancel,
        )
        streamFactory.register(transferId, owner, FileTransferDirection.AgentPull, endpoint)
        return endpoint
    }

    fun traceFor(requestId: String): FileTransferH2RequestTrace =
        traces.computeIfAbsent(requestId) { FileTransferH2RequestTrace() }

    suspend fun awaitPeerReset(requestId: String) {
        withTimeout(5.seconds) {
            traceFor(requestId).peerResetObserved.await()
        }
    }

    suspend fun awaitPeerClosed(requestId: String) {
        val trace = traceFor(requestId)
        withTimeout(5.seconds) {
            trace.peerResetObserved.await()
            while (trace.call?.peerClosed() != true) {
                delay(1.milliseconds)
            }
        }
    }

    suspend fun awaitRequest(requestId: String): FileTransferH2RequestTrace {
        val trace = traceFor(requestId)
        try {
            withTimeout(5.seconds) {
                trace.pipelineFinished.await()
                trace.jettyCompleted.await()
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(
                "Timed out awaiting $requestId: pipelineFinished=${trace.pipelineFinished.isCompleted}, " +
                    "jettyCompleted=${trace.jettyCompleted.isCompleted}, peerReset=${trace.peerResetObserved.isCompleted}, " +
                    "jettySendStatuses=${trace.jettySendStatuses}, responded=${trace.respondedStatuses}",
                e,
            )
        }
        return trace
    }

    fun unhandledErrors(requestId: String? = null): List<ILoggingEvent> =
        appender.events.filter { event ->
            event.level == Level.ERROR &&
                "Unhandled error on " in event.formattedMessage &&
                AgentFileTransferPathPrefix in event.formattedMessage &&
                (requestId == null || matchesRequestId(event, requestId))
        }

    fun errorLogs(requestId: String? = null): List<ILoggingEvent> =
        appender.events.filter { event ->
            event.level == Level.ERROR &&
                (AgentFileTransferPathPrefix in event.formattedMessage) &&
                (requestId == null || matchesRequestId(event, requestId))
        }

    fun fileTransferDisconnectLogs(requestId: String? = null): List<ILoggingEvent> =
        appender.events.filter { event ->
            "$AgentFileTransferPathPrefix/{transferId}" in event.formattedMessage &&
                "interrupted" in event.formattedMessage &&
                (requestId == null || matchesRequestId(event, requestId))
        }

    private fun matchesRequestId(event: ILoggingEvent, requestId: String): Boolean =
        event.mdcPropertyMap["requestId"] == requestId || "requestId=$requestId" in event.formattedMessage
}

private suspend fun withFileTransferH2Server(
    wrapJettyStream: (ApplicationCall, HttpStream) -> HttpStream = { _, stream -> stream },
    beforeRouting: suspend (ApplicationCall) -> Unit = {},
    beforeReceive: suspend (ApplicationCall) -> Unit = {},
    onReceiveChannel: suspend (ApplicationCall, ByteReadChannel) -> ByteReadChannel = { _, ch -> ch },
    beforeEngine: suspend (ApplicationCall) -> Unit = {},
    block: suspend (FileTransferH2TestHarness) -> Unit,
) {
    val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    val appender = FileTransferH2LogAppender().apply {
        context = rootLogger.loggerContext
        start()
    }
    rootLogger.addAppender(appender)

    val streamFactory = FileTransferH2FakeStreamFactory()
    val owners = FileTransferH2FakeOwners()
    val channel = EnvironmentChannel(
        stateLock = Any(),
        onStdioConnected = { _, _, _ -> },
        onStdioDisconnected = { },
        onStdioState = { _, _ -> },
        admitStdio = { _, _, _ -> true },
        store = FileTransferH2UnusedStore(),
        auth = object : EnvironmentAuthPort {
            override val backendInstanceId: BackendInstanceId = BackendInstanceId("backend-ft-h2")
            override fun isTokenActive(tokenId: String): Boolean = true
            override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
            override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
            override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> =
                error("unused")
        },
        injector = object : EnvironmentEnvInjector {
            override suspend fun inject(
                environmentId: EnvironmentId,
                operation: EnvironmentOperation.SpawnTerminal,
                agentId: AgentId,
                invocationId: String?,
            ): InjectedEnvironment = error("unused")
            override suspend fun revokeCredential(credentialId: String) = Unit
            override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) = Unit
        },
        onShellsDiscovered = OnShellsDiscovered { _, _, _ -> },
        onRevoked = OnEnvironmentRevoked { false to emptyList() },
        owners = owners,
        commands = FileTransferH2UnusedCommandStore(),
        replicaId = "replica-ft-h2",
        config = EnvironmentHubConfig(heartbeatIntervalMillis = 60_000L, deadTimeoutMillis = 120_000L),
        clock = Clock.System,
        openAcp = { _, _ -> },
        diagnostics = object : EnvironmentDiagnostics {
            override fun forLog(failure: Throwable): Throwable = failure.forDiagnosticLog()
            override fun describe(failure: Throwable): String = failure.businessDiagnostic()
        },
        streams = streamFactory,
        rateLimiter = IpAttemptLimiter { true },
        newEnrollmentToken = { "enr-ft-h2" },
    )

    val traces = ConcurrentHashMap<String, FileTransferH2RequestTrace>()
    val spyPlugin = createApplicationPlugin("FileTransferH2TestSpy") {
        onCall { call ->
            val requestId = call.callId ?: call.request.headers[HttpHeaders.XRequestId] ?: return@onCall
            val trace = traces.computeIfAbsent(requestId) { FileTransferH2RequestTrace() }
            trace.call = call
            trace.protocol = call.businessHttpProtocol()
            val jettyRequest = call.jettyRequestOrNull()
            if (jettyRequest != null) {
                jettyRequest.addFailureListener { cause ->
                    if (cause.isClosedBusinessTransport()) {
                        trace.peerResetObserved.complete(Unit)
                    }
                }
                Request.addCompletionListener(jettyRequest) {
                    trace.jettyCompleted.complete(Unit)
                }
                jettyRequest.addHttpStreamWrapper { stream ->
                    val wrapped = wrapJettyStream(call, stream)
                    object : HttpStream.Wrapper(wrapped) {
                        override fun send(
                            request: MetaData.Request?,
                            response: MetaData.Response?,
                            last: Boolean,
                            content: ByteBuffer?,
                            callback: Callback,
                        ) {
                            if (response != null) trace.jettySendStatuses.add(response.status)
                            super.send(request, response, last, content, callback)
                        }
                    }
                }
            }
        }
        onCallRespond { call, subject ->
            val requestId = call.callId ?: call.request.headers[HttpHeaders.XRequestId] ?: return@onCallRespond
            val status = (subject as? HttpStatusCode)?.value
                ?: (subject as? OutgoingContent)?.status?.value
                ?: call.response.status()?.value
                ?: return@onCallRespond
            traces.computeIfAbsent(requestId) { FileTransferH2RequestTrace() }.respondedStatuses.add(status)
        }
    }

    val server = embeddedServer(
        factory = Jetty,
        configure = {
            configureCloudJetty(enableHttp2 = true)
            connector {
                host = "127.0.0.1"
                port = 0
            }
        },
    ) {
        val outerSpyPhase = PipelinePhase("FileTransferH2OuterSpy")
        insertPhaseBefore(ApplicationCallPipeline.Setup, outerSpyPhase)
        intercept(outerSpyPhase) {
            val requestId = context.request.headers[HttpHeaders.XRequestId]
            val trace = requestId?.let { traces.computeIfAbsent(it) { FileTransferH2RequestTrace() } }
            try {
                proceed()
            } catch (failure: Throwable) {
                trace?.escapedThrowable = failure
                throw failure
            } finally {
                trace?.pipelineFinished?.complete(Unit)
            }
        }

        installCloudJsonAndStatusPages()
        installCloudCallObservabilityAndCompression()
        install(Authentication) {
            bearer(AgentBearerAuth) {
                authenticate { credential ->
                    when (credential.token.trim()) {
                        FileTransferH2TokenPrimary -> AgentPrincipal(
                            DeviceTokenRecord(
                                tokenId = "tok-primary",
                                label = "primary",
                                role = TokenRole.EnvironmentAgent,
                                boundEnvironmentId = FileTransferH2EnvPrimary,
                                createdAt = Instant.fromEpochSeconds(0),
                            ),
                        )
                        FileTransferH2TokenForeign -> AgentPrincipal(
                            DeviceTokenRecord(
                                tokenId = "tok-foreign",
                                label = "foreign",
                                role = TokenRole.EnvironmentAgent,
                                boundEnvironmentId = FileTransferH2EnvForeign,
                                createdAt = Instant.fromEpochSeconds(0),
                            ),
                        )
                        else -> rejectAuth(HttpStatusCode.Unauthorized, "Invalid token.")
                    }
                }
            }
        }
        install(spyPlugin)
        intercept(ApplicationCallPipeline.Plugins) {
            beforeRouting(context)
        }

        receivePipeline.intercept(ApplicationReceivePipeline.Before) {
            beforeReceive(context)
        }
        receivePipeline.intercept(ApplicationReceivePipeline.After) { subject ->
            if (subject is ByteReadChannel) {
                proceedWith(onReceiveChannel(context, subject))
            }
        }

        val preEnginePhase = PipelinePhase("FileTransferH2PreEngine")
        sendPipeline.insertPhaseBefore(ApplicationSendPipeline.Engine, preEnginePhase)
        sendPipeline.intercept(preEnginePhase) {
            beforeEngine(context)
        }

        routing {
            installCloudAgentFileTransferRoutes(channel.fileTransfers)
        }
    }.start(wait = false)

    try {
        val port = withTimeout(5.seconds) {
            while (true) {
                val candidate = server.engine.resolvedConnectors().singleOrNull()?.port ?: 0
                if (candidate > 0) return@withTimeout candidate
                delay(5.milliseconds)
            }
            error("Unreachable")
        }
        block(FileTransferH2TestHarness(port, streamFactory, traces, appender))
    } finally {
        server.stop(100, 1_000)
        rootLogger.detachAppender(appender)
        appender.stop()
    }
}

private class FileTransferH2Headers(
    val status: Int,
    val headers: Map<String, List<String>>,
) {
    fun firstHeader(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

private class FileTransferH2Response(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun firstHeader(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

private class FileTransferH2StreamHandle(
    val streamId: Int,
) {
    val headersReceived = CompletableDeferred<FileTransferH2Headers>()
    val completed = CompletableDeferred<FileTransferH2Response>()
    val body = ByteArrayOutputStream()

    @Volatile
    var responseHeaders: FileTransferH2Headers? = null

    suspend fun awaitHeaders(): FileTransferH2Headers = withTimeout(5.seconds) { headersReceived.await() }
    suspend fun awaitResponse(): FileTransferH2Response = withTimeout(5.seconds) { completed.await() }
}

private class FileTransferH2cClient private constructor(
    private val port: Int,
    private val socket: Socket,
) : AutoCloseable {
    private val writeLock = Any()
    private val output = socket.getOutputStream()
    private val encoder = HpackEncoder().apply {
        maxTableCapacity = 0
        tableCapacity = 0
    }
    private val decoder = HpackDecoder(65_536, LongSupplier(System::nanoTime))
    private val nextStreamId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, FileTransferH2StreamHandle>()
    private val serverSettingsReceived = CompletableDeferred<Unit>()
    private val pendingSettingsAcks = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
    private val readerThread: Thread
    val goAwayReceived = AtomicBoolean(false)

    @Volatile
    private var closed = false

    init {
        readerThread = thread(name = "ft-h2c-client-reader", isDaemon = true) {
            readLoop()
        }
    }

    suspend fun openRequest(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        endStream: Boolean,
    ): FileTransferH2StreamHandle {
        val streamId = nextStreamId.getAndAdd(2)
        val handle = FileTransferH2StreamHandle(streamId)
        streams[streamId] = handle
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                val fields = HttpFields.build()
                for ((name, value) in headers) {
                    fields.add(name, value)
                }
                val meta = MetaData.Request(
                    method,
                    HttpURI.from("http", "127.0.0.1", port, path),
                    HttpVersion.HTTP_2,
                    fields,
                )
                val buffer = ByteBuffer.allocate(16_384)
                encoder.encode(buffer, meta)
                buffer.flip()
                val block = ByteArray(buffer.remaining())
                buffer.get(block)
                val flags = FlagEndHeaders or if (endStream) FlagEndStream else 0
                writeFrameLocked(type = FrameHeaders, flags = flags, streamId = streamId, payload = block)
            }
        }
        return handle
    }

    suspend fun sendData(streamId: Int, data: ByteArray, endStream: Boolean) {
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                if (data.isEmpty()) {
                    writeFrameLocked(
                        type = FrameData,
                        flags = if (endStream) FlagEndStream else 0,
                        streamId = streamId,
                        payload = ByteArray(0),
                    )
                    return@synchronized
                }
                var offset = 0
                while (offset < data.size) {
                    val end = minOf(data.size, offset + MaxDataFrameBytes)
                    val isLast = end == data.size && endStream
                    writeFrameLocked(
                        type = FrameData,
                        flags = if (isLast) FlagEndStream else 0,
                        streamId = streamId,
                        payload = data.copyOfRange(offset, end),
                    )
                    offset = end
                }
            }
        }
    }

    suspend fun get(path: String, headers: Map<String, String> = emptyMap()): FileTransferH2Response =
        openRequest("GET", path, headers, endStream = true).awaitResponse()

    suspend fun put(
        path: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): FileTransferH2Response {
        val stream = openRequest("PUT", path, headers, endStream = body.isEmpty())
        if (body.isNotEmpty()) {
            sendData(stream.streamId, body, endStream = true)
        }
        return stream.awaitResponse()
    }

    suspend fun sendReset(streamId: Int, errorCode: Int = ErrorCancel) {
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                val payload = byteArrayOf(
                    ((errorCode ushr 24) and 0xff).toByte(),
                    ((errorCode ushr 16) and 0xff).toByte(),
                    ((errorCode ushr 8) and 0xff).toByte(),
                    (errorCode and 0xff).toByte(),
                )
                writeFrameLocked(type = FrameRstStream, flags = 0x00, streamId = streamId, payload = payload)
            }
        }
    }

    suspend fun updateInitialWindowSize(windowSize: Int) {
        val ack = CompletableDeferred<Unit>()
        pendingSettingsAcks.add(ack)
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                writeFrameLocked(
                    type = FrameSettings,
                    flags = 0x00,
                    streamId = 0,
                    payload = settingsInitialWindowPayload(windowSize),
                )
            }
        }
        withTimeout(5.seconds) { ack.await() }
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
        readerThread.join(1_000)
    }

    private fun readLoop() {
        val input = DataInputStream(socket.getInputStream())
        var activeHeaderStreamId = 0
        var activeHeaderEndStream = false
        val activeHeaderBlock = ByteArrayOutputStream()

        fun finishHeaderBlock() {
            val meta = decoder.decode(ByteBuffer.wrap(activeHeaderBlock.toByteArray())) as MetaData.Response
            val headers = linkedMapOf<String, MutableList<String>>()
            for (field in meta.httpFields) {
                headers.getOrPut(field.name.lowercase()) { mutableListOf() }.add(field.value.orEmpty())
            }
            val parsed = FileTransferH2Headers(meta.status, headers)
            val handle = streams[activeHeaderStreamId]
            if (handle != null) {
                handle.responseHeaders = parsed
                handle.headersReceived.complete(parsed)
                if (activeHeaderEndStream) {
                    handle.completed.complete(FileTransferH2Response(parsed.status, parsed.headers, handle.body.toByteArray()))
                }
            }
        }

        try {
            val header = ByteArray(9)
            while (!closed) {
                input.readFully(header)
                val length = ((header[0].toInt() and 0xff) shl 16) or
                    ((header[1].toInt() and 0xff) shl 8) or
                    (header[2].toInt() and 0xff)
                val type = header[3].toInt() and 0xff
                val flags = header[4].toInt() and 0xff
                val streamId = ((header[5].toInt() and 0x7f) shl 24) or
                    ((header[6].toInt() and 0xff) shl 16) or
                    ((header[7].toInt() and 0xff) shl 8) or
                    (header[8].toInt() and 0xff)
                val payload = ByteArray(length)
                if (length > 0) input.readFully(payload)

                when (type) {
                    FrameSettings -> {
                        if ((flags and FlagAck) != 0) {
                            pendingSettingsAcks.poll()?.complete(Unit)
                        } else {
                            synchronized(writeLock) {
                                writeFrameLocked(FrameSettings, FlagAck, 0, ByteArray(0))
                            }
                            serverSettingsReceived.complete(Unit)
                        }
                    }

                    FramePing -> {
                        if ((flags and FlagAck) == 0) {
                            synchronized(writeLock) {
                                writeFrameLocked(FramePing, FlagAck, 0, payload)
                            }
                        }
                    }

                    FrameHeaders -> {
                        var offset = 0
                        var end = payload.size
                        if ((flags and FlagPadded) != 0) {
                            val padLength = payload[0].toInt() and 0xff
                            offset += 1
                            end -= padLength
                        }
                        if ((flags and FlagPriority) != 0) {
                            offset += 5
                        }
                        activeHeaderStreamId = streamId
                        activeHeaderEndStream = (flags and FlagEndStream) != 0
                        activeHeaderBlock.reset()
                        if (end > offset) activeHeaderBlock.write(payload, offset, end - offset)
                        if ((flags and FlagEndHeaders) != 0) finishHeaderBlock()
                    }

                    FrameContinuation -> {
                        activeHeaderBlock.write(payload)
                        if ((flags and FlagEndHeaders) != 0) finishHeaderBlock()
                    }

                    FrameData -> {
                        var offset = 0
                        var end = payload.size
                        if ((flags and FlagPadded) != 0) {
                            val padLength = payload[0].toInt() and 0xff
                            offset += 1
                            end -= padLength
                        }
                        val handle = streams[streamId]
                        if (handle != null && end > offset) {
                            handle.body.write(payload, offset, end - offset)
                        }
                        if (payload.isNotEmpty()) {
                            synchronized(writeLock) {
                                writeWindowUpdateLocked(0, payload.size)
                                if ((flags and FlagEndStream) == 0) {
                                    writeWindowUpdateLocked(streamId, payload.size)
                                }
                            }
                        }
                        if (handle != null && (flags and FlagEndStream) != 0) {
                            val parsed = checkNotNull(handle.responseHeaders)
                            handle.completed.complete(FileTransferH2Response(parsed.status, parsed.headers, handle.body.toByteArray()))
                        }
                    }

                    FrameRstStream -> {
                        val code = if (payload.size >= 4) {
                            ((payload[0].toInt() and 0xff) shl 24) or
                                ((payload[1].toInt() and 0xff) shl 16) or
                                ((payload[2].toInt() and 0xff) shl 8) or
                                (payload[3].toInt() and 0xff)
                        } else -1
                        val failure = IOException("HTTP/2 stream $streamId reset by peer (code=$code)")
                        streams[streamId]?.let { handle ->
                            handle.headersReceived.completeExceptionally(failure)
                            handle.completed.completeExceptionally(failure)
                        }
                    }

                    FrameGoAway -> {
                        goAwayReceived.set(true)
                        val failure = IOException("HTTP/2 connection received GOAWAY")
                        failAllPending(failure)
                        return
                    }
                }
            }
        } catch (failure: Exception) {
            if (!closed) failAllPending(failure)
        } finally {
            if (closed) failAllPending(IOException("HTTP/2 test client closed"))
        }
    }

    private fun failAllPending(failure: Throwable) {
        serverSettingsReceived.completeExceptionally(failure)
        while (true) {
            val ack = pendingSettingsAcks.poll() ?: break
            ack.completeExceptionally(failure)
        }
        for (handle in streams.values) {
            handle.headersReceived.completeExceptionally(failure)
            handle.completed.completeExceptionally(failure)
        }
    }

    private fun writeWindowUpdateLocked(streamId: Int, increment: Int) {
        val payload = byteArrayOf(
            ((increment ushr 24) and 0x7f).toByte(),
            ((increment ushr 16) and 0xff).toByte(),
            ((increment ushr 8) and 0xff).toByte(),
            (increment and 0xff).toByte(),
        )
        writeFrameLocked(FrameWindowUpdate, 0x00, streamId, payload)
    }

    private fun writeFrameLocked(type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        val length = payload.size
        val frame = ByteArray(9 + length)
        frame[0] = ((length ushr 16) and 0xff).toByte()
        frame[1] = ((length ushr 8) and 0xff).toByte()
        frame[2] = (length and 0xff).toByte()
        frame[3] = (type and 0xff).toByte()
        frame[4] = (flags and 0xff).toByte()
        frame[5] = ((streamId ushr 24) and 0x7f).toByte()
        frame[6] = ((streamId ushr 16) and 0xff).toByte()
        frame[7] = ((streamId ushr 8) and 0xff).toByte()
        frame[8] = (streamId and 0xff).toByte()
        payload.copyInto(frame, destinationOffset = 9)
        output.write(frame)
        output.flush()
    }

    companion object {
        private val ConnectionPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII)
        private const val FrameData = 0x00
        private const val FrameHeaders = 0x01
        private const val FrameRstStream = 0x03
        private const val FrameSettings = 0x04
        private const val FramePing = 0x06
        private const val FrameGoAway = 0x07
        private const val FrameWindowUpdate = 0x08
        private const val FrameContinuation = 0x09
        private const val FlagAck = 0x01
        private const val FlagEndStream = 0x01
        private const val FlagEndHeaders = 0x04
        private const val FlagPadded = 0x08
        private const val FlagPriority = 0x20
        private const val SettingInitialWindowSize = 0x0004
        private const val ErrorCancel = 0x08
        private const val MaxDataFrameBytes = 16_384

        private fun settingsInitialWindowPayload(windowSize: Int): ByteArray = byteArrayOf(
            ((SettingInitialWindowSize ushr 8) and 0xff).toByte(),
            (SettingInitialWindowSize and 0xff).toByte(),
            ((windowSize ushr 24) and 0xff).toByte(),
            ((windowSize ushr 16) and 0xff).toByte(),
            ((windowSize ushr 8) and 0xff).toByte(),
            (windowSize and 0xff).toByte(),
        )

        suspend fun connect(port: Int, initialWindowSize: Int? = null): FileTransferH2cClient {
            val socket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).apply { tcpNoDelay = true }
            }
            val client = FileTransferH2cClient(port, socket)
            val initialAck = CompletableDeferred<Unit>()
            client.pendingSettingsAcks.add(initialAck)
            withContext(Dispatchers.IO) {
                synchronized(client.writeLock) {
                    client.output.write(ConnectionPreface)
                    val payload = initialWindowSize?.let(::settingsInitialWindowPayload) ?: ByteArray(0)
                    client.writeFrameLocked(FrameSettings, 0x00, 0, payload)
                }
            }
            withTimeout(5.seconds) {
                client.serverSettingsReceived.await()
                initialAck.await()
            }
            return client
        }
    }
}
