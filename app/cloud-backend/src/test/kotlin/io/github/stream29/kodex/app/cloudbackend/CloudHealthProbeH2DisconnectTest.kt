package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.plugins.callid.callId
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.routing
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.cio.ChannelWriteException
import io.ktor.util.pipeline.PipelinePhase
import io.ktor.utils.io.ClosedByteChannelException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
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

private const val HealthProbeH2ProtocolVersion = "0.16.2"
private const val HealthProbeH2BackendInstanceId = "backend-probe-test-1"

val cloudHealthProbeH2DisconnectTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("serves 200 JSON with Cache-Control no-store for /healthz and /readyz, and 503 JSON for dependency EOF, ClosedChannel, false, timeout, and draining") {
        // 1) Normal /healthz 200 and /readyz 200.
        withHealthProbeH2Server { harness ->
            HealthProbeH2cTestClient.connect(harness.port).use { client ->
                val healthReqId = "req-probe-normal-healthz-200"
                val health = client.get("/healthz", mapOf(HttpHeaders.XRequestId to healthReqId))
                assertEquals(200, health.status)
                assertEquals("no-store", health.firstHeader(HttpHeaders.CacheControl))
                val healthDto = WireJson.decodeFromString<HealthzResponse>(health.body.decodeToString())
                assertEquals(
                    HealthzResponse(
                        status = "ok",
                        businessProtocol = HealthProbeH2ProtocolVersion,
                        backendInstanceId = HealthProbeH2BackendInstanceId,
                    ),
                    healthDto,
                )
                val healthTrace = harness.awaitRequest(healthReqId)
                assertEquals("h2", healthTrace.protocol)
                assertTrue(healthTrace.postEngineReached.get())

                val readyReqId = "req-probe-normal-readyz-200"
                val ready = client.get("/readyz", mapOf(HttpHeaders.XRequestId to readyReqId))
                assertEquals(200, ready.status)
                assertEquals("no-store", ready.firstHeader(HttpHeaders.CacheControl))
                val readyDto = WireJson.decodeFromString<ReadyzResponse>(ready.body.decodeToString())
                assertEquals(
                    ReadyzResponse(
                        status = "ready",
                        businessProtocol = HealthProbeH2ProtocolVersion,
                        postgres = true,
                        redis = true,
                        turnWakeupWorker = true,
                        failures = emptyMap(),
                    ),
                    readyDto,
                )
                val readyTrace = harness.awaitRequest(readyReqId)
                assertEquals("h2", readyTrace.protocol)
                assertTrue(readyTrace.postEngineReached.get())
            }
            assertEquals(0, harness.unhandledErrors().size)
            assertEquals(0, harness.probeDisconnectLogs().size)
        }

        // 2) Dependency failures: postgres EOFException, redis ClosedChannelException, wakeup worker false.
        withHealthProbeH2Server(
            checkPostgresReady = { throw EOFException("pg connection EOF") },
            checkRedisReady = { throw ClosedChannelException() },
            checkTurnWakeupWorkerReady = { false },
        ) { harness ->
            HealthProbeH2cTestClient.connect(harness.port).use { client ->
                val reqId = "req-probe-readyz-503-deps"
                val response = client.get("/readyz", mapOf(HttpHeaders.XRequestId to reqId))
                assertEquals(503, response.status)
                assertEquals("no-store", response.firstHeader(HttpHeaders.CacheControl))
                val dto = WireJson.decodeFromString<ReadyzResponse>(response.body.decodeToString())
                assertEquals("not_ready", dto.status)
                assertFalse(dto.postgres)
                assertFalse(dto.redis)
                assertFalse(dto.turnWakeupWorker)
                assertTrue("postgres" in dto.failures)
                assertTrue("redis" in dto.failures)
                assertTrue("turn_wakeup_worker" in dto.failures)
                assertTrue(dto.failures.getValue("postgres").contains("EOFException"))
                assertTrue(dto.failures.getValue("redis").contains("ClosedChannelException"))
                harness.awaitRequest(reqId)
            }
            assertEquals(0, harness.unhandledErrors().size)
            assertEquals(0, harness.probeDisconnectLogs().size)
        }

        // 3) Readiness probe timeout -> 503 with timeout diagnostic.
        withHealthProbeH2Server(
            readinessTimeout = 100.milliseconds,
            checkRedisReady = {
                delay(5.seconds)
                true
            },
        ) { harness ->
            HealthProbeH2cTestClient.connect(harness.port).use { client ->
                val reqId = "req-probe-readyz-503-timeout"
                val response = client.get("/readyz", mapOf(HttpHeaders.XRequestId to reqId))
                assertEquals(503, response.status)
                assertEquals("no-store", response.firstHeader(HttpHeaders.CacheControl))
                val dto = WireJson.decodeFromString<ReadyzResponse>(response.body.decodeToString())
                assertEquals("not_ready", dto.status)
                assertTrue(dto.postgres)
                assertFalse(dto.redis)
                assertTrue(dto.turnWakeupWorker)
                assertTrue(dto.failures["redis"].orEmpty().contains("timed out"))
                harness.awaitRequest(reqId)
            }
            assertEquals(0, harness.unhandledErrors().size)
            assertEquals(0, harness.probeDisconnectLogs().size)
        }

        // 4) Draining -> 503 with backend failure.
        withHealthProbeH2Server(
            isDraining = { true },
        ) { harness ->
            HealthProbeH2cTestClient.connect(harness.port).use { client ->
                val reqId = "req-probe-readyz-503-draining"
                val response = client.get("/readyz", mapOf(HttpHeaders.XRequestId to reqId))
                assertEquals(503, response.status)
                assertEquals("no-store", response.firstHeader(HttpHeaders.CacheControl))
                val dto = WireJson.decodeFromString<ReadyzResponse>(response.body.decodeToString())
                assertEquals("not_ready", dto.status)
                assertTrue(dto.postgres)
                assertTrue(dto.redis)
                assertTrue(dto.turnWakeupWorker)
                assertEquals("Backend is draining.", dto.failures["backend"])
                harness.awaitRequest(reqId)
            }
            assertEquals(0, harness.unhandledErrors().size)
            assertEquals(0, harness.probeDisconnectLogs().size)
        }
    }

    test("real HTTP/2 post-commit reset under zero flow-control window handles /healthz 200 and /readyz 200/503 without 500 ERROR and isolates same-connection streams") {
        val branches = listOf(
            HealthProbeH2Branch("healthz-200", "/healthz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-200", "/readyz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-503", "/readyz", expectedStatus = 503, postgresReady = false),
        )

        for (branch in branches) {
            withHealthProbeH2Server(
                checkPostgresReady = { branch.postgresReady },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port, initialWindowSize = 0).use { client ->
                    val resetReqId = "req-h2-zero-window-${branch.label}"
                    val stream1 = client.openGet(
                        branch.path,
                        mapOf(HttpHeaders.XRequestId to resetReqId),
                    )
                    val headers = stream1.awaitHeaders()
                    assertEquals(branch.expectedStatus, headers.status)
                    assertEquals("no-store", headers.firstHeader(HttpHeaders.CacheControl))

                    client.sendReset(stream1.streamId)
                    val resetTrace = harness.awaitRequest(resetReqId)
                    assertEquals("h2", resetTrace.protocol)
                    assertNull(resetTrace.escapedThrowable)
                    assertFalse(resetTrace.postEngineReached.get(), "finish() must stop downstream send phases after swallowed disconnect")
                    assertFalse(500 in resetTrace.respondedStatuses)
                    assertFalse(500 in resetTrace.jettySendStatuses)
                    assertFalse(404 in resetTrace.jettySendStatuses)
                    assertEquals(listOf(branch.expectedStatus), resetTrace.jettySendStatuses.toList())
                    assertEquals(0, harness.unhandledErrors(resetReqId).size)
                    val disconnectLogs = harness.probeDisconnectLogs(branch.path, resetReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$resetReqId" in disconnectLogs.single().formattedMessage)
                    assertTrue("status=${branch.expectedStatus}" in disconnectLogs.single().formattedMessage)

                    // Restore flow-control window on the SAME HTTP/2 connection and verify both /readyz and /healthz succeed.
                    client.updateInitialWindowSize(65_535)
                    val healthyReadyzId = "req-h2-same-conn-readyz-${branch.label}"
                    val healthyReadyz = client.get("/readyz", mapOf(HttpHeaders.XRequestId to healthyReadyzId))
                    assertEquals(if (branch.postgresReady) 200 else 503, healthyReadyz.status)
                    assertEquals("no-store", healthyReadyz.firstHeader(HttpHeaders.CacheControl))
                    harness.awaitRequest(healthyReadyzId)

                    val healthyHealthzId = "req-h2-same-conn-healthz-${branch.label}"
                    val healthyHealthz = client.get("/healthz", mapOf(HttpHeaders.XRequestId to healthyHealthzId))
                    assertEquals(200, healthyHealthz.status)
                    assertEquals("no-store", healthyHealthz.firstHeader(HttpHeaders.CacheControl))
                    harness.awaitRequest(healthyHealthzId)

                    assertFalse(client.goAwayReceived.get())
                    assertEquals(0, harness.unhandledErrors(healthyReadyzId).size)
                    assertEquals(0, harness.unhandledErrors(healthyHealthzId).size)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = healthyReadyzId).size)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = healthyHealthzId).size)
                }
            }
        }
    }

    test("concurrent HTTP/2 stream reset on /readyz isolates an in-flight sibling /healthz stream on the same connection") {
        val siblingEntered = CompletableDeferred<Unit>()
        val releaseSibling = CompletableDeferred<Unit>()
        val siblingReqId = "req-h2-concurrent-sibling-healthz"
        val resetReqId = "req-h2-concurrent-reset-readyz"

        withHealthProbeH2Server(
            beforeRouting = { call ->
                if (call.callId == siblingReqId) {
                    siblingEntered.complete(Unit)
                    withTimeout(5.seconds) { releaseSibling.await() }
                }
            },
        ) { harness ->
            HealthProbeH2cTestClient.connect(harness.port, initialWindowSize = 0).use { client ->
                val resetStream = client.openGet("/readyz", mapOf(HttpHeaders.XRequestId to resetReqId))
                val siblingStream = client.openGet("/healthz", mapOf(HttpHeaders.XRequestId to siblingReqId))

                val resetHeaders = resetStream.awaitHeaders()
                assertEquals(200, resetHeaders.status)
                withTimeout(5.seconds) { siblingEntered.await() }

                // Reset /readyz stream while sibling /healthz stream is in flight on the same HTTP/2 connection.
                client.sendReset(resetStream.streamId)
                val resetTrace = harness.awaitRequest(resetReqId)
                assertNull(resetTrace.escapedThrowable)
                assertEquals(0, harness.unhandledErrors(resetReqId).size)
                assertEquals(1, harness.probeDisconnectLogs("/readyz", resetReqId).size)

                // Release window and sibling stream; sibling must finish cleanly.
                client.updateInitialWindowSize(65_535)
                releaseSibling.complete(Unit)
                val siblingResponse = siblingStream.awaitResponse()
                assertEquals(200, siblingResponse.status)
                assertEquals("no-store", siblingResponse.firstHeader(HttpHeaders.CacheControl))
                val dto = WireJson.decodeFromString<HealthzResponse>(siblingResponse.body.decodeToString())
                assertEquals("ok", dto.status)
                harness.awaitRequest(siblingReqId)

                assertFalse(client.goAwayReceived.get())
                assertEquals(0, harness.unhandledErrors(siblingReqId).size)
                assertEquals(0, harness.probeDisconnectLogs(requestId = siblingReqId).size)
            }
        }
    }

    test("HTTP/2 reset arriving before trackBusinessDisconnect() classifies cleanly on /healthz 200 and /readyz 200/503 without 500 ERROR") {
        val branches = listOf(
            HealthProbeH2Branch("healthz-200", "/healthz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-200", "/readyz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-503", "/readyz", expectedStatus = 503, postgresReady = false),
        )

        for (branch in branches) {
            val targetReqId = "req-early-reset-${branch.label}"
            val enteredBeforeTrack = CompletableDeferred<Unit>()
            val releaseBeforeTrack = CompletableDeferred<Unit>()
            val peerClosedAtTransform = AtomicReference<Boolean?>(null)

            withHealthProbeH2Server(
                checkPostgresReady = { branch.postgresReady },
                beforeRouting = { call ->
                    if (call.callId == targetReqId) {
                        enteredBeforeTrack.complete(Unit)
                        withTimeout(5.seconds) { releaseBeforeTrack.await() }
                    }
                },
                onTransform = { call, _ ->
                    if (call.callId == targetReqId) {
                        peerClosedAtTransform.set(call.peerClosed())
                    }
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(branch.path, mapOf(HttpHeaders.XRequestId to targetReqId))
                    withTimeout(5.seconds) { enteredBeforeTrack.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerReset(targetReqId)
                    releaseBeforeTrack.complete(Unit)

                    val trace = harness.awaitRequest(targetReqId)
                    // Reset beat trackBusinessDisconnect(), so PeerClosed was still false entering the send pipeline.
                    assertEquals(false, peerClosedAtTransform.get())
                    assertNull(trace.escapedThrowable)
                    assertFalse(trace.postEngineReached.get())
                    assertFalse(500 in trace.respondedStatuses)
                    assertFalse(500 in trace.jettySendStatuses)
                    assertFalse(404 in trace.jettySendStatuses)
                    assertEquals(0, harness.unhandledErrors(targetReqId).size)
                    val disconnectLogs = harness.probeDisconnectLogs(branch.path, targetReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$targetReqId" in disconnectLogs.single().formattedMessage)
                    assertTrue("status=${branch.expectedStatus}" in disconnectLogs.single().formattedMessage)

                    val healthyReqId = "req-early-reset-healthy-${branch.label}"
                    val healthy = client.get(branch.path, mapOf(HttpHeaders.XRequestId to healthyReqId))
                    assertEquals(branch.expectedStatus, healthy.status)
                    harness.awaitRequest(healthyReqId)
                    assertEquals(0, harness.unhandledErrors(healthyReqId).size)
                }
            }
        }
    }

    test("post-commit HTTP/2 reset via Jetty cancelSend and async send callback deduplicates to one non-ERROR log across /healthz 200 and /readyz 200/503") {
        val branches = listOf(
            HealthProbeH2Branch("healthz-200", "/healthz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-200", "/readyz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-503", "/readyz", expectedStatus = 503, postgresReady = false),
        )

        for (branch in branches) {
            // 1) Jetty cancelSend + sync exception race.
            val cancelReqId = "req-cancelsend-${branch.label}"
            val sendIntercepted = CompletableDeferred<Pair<Boolean, Int?>>()
            withHealthProbeH2Server(
                checkPostgresReady = { branch.postgresReady },
                wrapJettyStream = { call, stream ->
                    if (call.callId != cancelReqId) stream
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
                                callback.failed(EofException("stream already reset"))
                                return
                            }
                            if (response != null) committed.set(true)
                            pendingCallback.set(callback)
                            sendIntercepted.complete(call.response.isCommitted to response?.status)
                        }

                        override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable? {
                            val inner: Runnable? = stream.cancelSend(cause, appCallback)
                            return Runnable {
                                pendingCallback.getAndSet(null)?.failed(cause)
                                inner?.run()
                            }
                        }
                    }
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(branch.path, mapOf(HttpHeaders.XRequestId to cancelReqId))
                    val (committedAtSend, sendStatus) = withTimeout(5.seconds) { sendIntercepted.await() }
                    assertTrue(committedAtSend)
                    assertEquals(branch.expectedStatus, sendStatus)
                    client.sendReset(stream.streamId)

                    val trace = harness.awaitRequest(cancelReqId)
                    assertNull(trace.escapedThrowable)
                    assertFalse(trace.postEngineReached.get())
                    assertFalse(500 in trace.respondedStatuses)
                    assertFalse(500 in trace.jettySendStatuses)
                    assertFalse(404 in trace.jettySendStatuses)
                    assertEquals(0, harness.unhandledErrors(cancelReqId).size)
                    val disconnectLogs = harness.probeDisconnectLogs(branch.path, cancelReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$cancelReqId" in disconnectLogs.single().formattedMessage)
                    assertTrue("status=${branch.expectedStatus}" in disconnectLogs.single().formattedMessage)

                    val healthyReqId = "req-cancelsend-healthy-${branch.label}"
                    val healthy = client.get(branch.path, mapOf(HttpHeaders.XRequestId to healthyReqId))
                    assertEquals(branch.expectedStatus, healthy.status)
                    harness.awaitRequest(healthyReqId)
                    assertEquals(0, harness.unhandledErrors(healthyReqId).size)
                }
            }

            // 2) Async HttpStream.send callback failing on an unrelated thread without MDC.
            val asyncReqId = "req-async-send-${branch.label}"
            val asyncCallbackFired = CompletableDeferred<Unit>()
            withHealthProbeH2Server(
                checkPostgresReady = { branch.postgresReady },
                wrapJettyStream = { call, stream ->
                    if (call.callId != asyncReqId) stream
                    else object : HttpStream by stream {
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
                            thread(name = "health-probe-async-write-fail", isDaemon = true) {
                                asyncCallbackFired.complete(Unit)
                                callback.failed(EofException("async reset"))
                            }
                        }

                        override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable? =
                            stream.cancelSend(cause, appCallback)
                    }
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    client.openGet(branch.path, mapOf(HttpHeaders.XRequestId to asyncReqId))
                    withTimeout(5.seconds) { asyncCallbackFired.await() }

                    val trace = harness.awaitRequest(asyncReqId)
                    assertNull(trace.escapedThrowable)
                    assertFalse(trace.postEngineReached.get())
                    assertFalse(500 in trace.respondedStatuses)
                    assertFalse(500 in trace.jettySendStatuses)
                    assertFalse(404 in trace.jettySendStatuses)
                    assertEquals(0, harness.unhandledErrors(asyncReqId).size)
                    val disconnectLogs = harness.probeDisconnectLogs(branch.path, asyncReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$asyncReqId" in disconnectLogs.single().formattedMessage)
                    assertTrue("status=${branch.expectedStatus}" in disconnectLogs.single().formattedMessage)

                    val healthyReqId = "req-async-send-healthy-${branch.label}"
                    val healthy = client.get(branch.path, mapOf(HttpHeaders.XRequestId to healthyReqId))
                    assertEquals(branch.expectedStatus, healthy.status)
                    harness.awaitRequest(healthyReqId)
                }
            }
        }
    }

    test("pre-write reset and pre-commit ChannelWriteException/ClosedByteChannelException exit via ChannelIOException without 500, 404, or original response") {
        val branches = listOf(
            HealthProbeH2Branch("healthz-200", "/healthz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-200", "/readyz", expectedStatus = 200, postgresReady = true),
            HealthProbeH2Branch("readyz-503", "/readyz", expectedStatus = 503, postgresReady = false),
        )

        // 1) Pre-write reset: peerClosed() is already true before entering ApplicationSendPipeline.After.
        for (branch in branches) {
            val targetReqId = "req-prewrite-${branch.label}"
            val enteredHandler = CompletableDeferred<Unit>()
            val releaseHandler = CountDownLatch(1)
            val gatedOnce = AtomicBoolean(false)

            withHealthProbeH2Server(
                backendInstanceId = {
                    if (branch.path == "/healthz" && gatedOnce.compareAndSet(false, true)) {
                        enteredHandler.complete(Unit)
                        assertTrue(releaseHandler.await(5, TimeUnit.SECONDS))
                    }
                    HealthProbeH2BackendInstanceId
                },
                checkPostgresReady = {
                    if (branch.path == "/readyz" && gatedOnce.compareAndSet(false, true)) {
                        enteredHandler.complete(Unit)
                        withContext(Dispatchers.IO) {
                            assertTrue(releaseHandler.await(5, TimeUnit.SECONDS))
                        }
                    }
                    branch.postgresReady
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(branch.path, mapOf(HttpHeaders.XRequestId to targetReqId))
                    withTimeout(5.seconds) { enteredHandler.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerClosed(targetReqId)
                    releaseHandler.countDown()

                    val trace = harness.awaitRequest(targetReqId)
                    val escaped = assertIs<ChannelIOException>(trace.escapedThrowable)
                    assertTrue(escaped.isPureResponseWriteDisconnect())
                    assertFalse(trace.postEngineReached.get())
                    assertEquals(listOf(branch.expectedStatus), trace.respondedStatuses.toList())
                    assertFalse(500 in trace.jettySendStatuses)
                    assertFalse(404 in trace.jettySendStatuses)
                    assertEquals(0, trace.jettySendBodyBytes.get(), "Engine must not write response body bytes to Jetty")
                    assertNull(stream.responseHeaders)
                    assertEquals(0, harness.unhandledErrors(targetReqId).size)
                    val disconnectLogs = harness.probeDisconnectLogs(branch.path, targetReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$targetReqId" in disconnectLogs.single().formattedMessage)
                    assertTrue("status=${branch.expectedStatus}" in disconnectLogs.single().formattedMessage)
                    assertTrue("committed=false" in disconnectLogs.single().formattedMessage)

                    val healthyReqId = "req-prewrite-healthy-${branch.label}"
                    val healthy = client.get(branch.path, mapOf(HttpHeaders.XRequestId to healthyReqId))
                    assertEquals(branch.expectedStatus, healthy.status)
                    harness.awaitRequest(healthyReqId)
                    assertEquals(0, harness.unhandledErrors(healthyReqId).size)
                }
            }
        }

        // 2) Pre-commit exceptions inside proceed() (between After and Engine) with confirmed peerClosed().
        val preCommitFailures: List<Pair<String, () -> Exception>> = listOf(
            "channel-write" to { ChannelWriteException("pre-commit write reset", IOException("reset")) },
            "closed-byte-channel" to { ClosedByteChannelException(IOException("closed")) },
        )
        for (branch in branches) {
            for ((faultLabel, failureFactory) in preCommitFailures) {
                val targetReqId = "req-precommit-${branch.label}-$faultLabel"
                val enteredPreEngine = CompletableDeferred<Unit>()
                val releasePreEngine = CompletableDeferred<Unit>()
                val injected = AtomicBoolean(false)

                withHealthProbeH2Server(
                    checkPostgresReady = { branch.postgresReady },
                    beforeEngine = { call ->
                        if (call.callId == targetReqId && injected.compareAndSet(false, true)) {
                            assertFalse(call.response.isCommitted)
                            enteredPreEngine.complete(Unit)
                            withTimeout(5.seconds) { releasePreEngine.await() }
                            healthProbeH2AwaitPeerClosed(call)
                            throw failureFactory()
                        }
                    },
                ) { harness ->
                    HealthProbeH2cTestClient.connect(harness.port).use { client ->
                        val stream = client.openGet(branch.path, mapOf(HttpHeaders.XRequestId to targetReqId))
                        withTimeout(5.seconds) { enteredPreEngine.await() }
                        client.sendReset(stream.streamId)
                        harness.awaitPeerClosed(targetReqId)
                        releasePreEngine.complete(Unit)

                        val trace = harness.awaitRequest(targetReqId)
                        val escaped = assertIs<ChannelIOException>(trace.escapedThrowable)
                        assertTrue(escaped.isPureResponseWriteDisconnect())
                        assertFalse(trace.postEngineReached.get())
                        assertEquals(listOf(branch.expectedStatus), trace.respondedStatuses.toList())
                        assertFalse(500 in trace.jettySendStatuses)
                        assertFalse(404 in trace.jettySendStatuses)
                        assertEquals(0, trace.jettySendBodyBytes.get(), "Engine must not write response body bytes to Jetty")
                        assertNull(stream.responseHeaders)
                        assertEquals(0, harness.unhandledErrors(targetReqId).size)
                        val disconnectLogs = harness.probeDisconnectLogs(branch.path, targetReqId)
                        assertEquals(1, disconnectLogs.size)
                        assertTrue(disconnectLogs.single().level != Level.ERROR)
                        assertTrue("requestId=$targetReqId" in disconnectLogs.single().formattedMessage)
                        assertTrue("status=${branch.expectedStatus}" in disconnectLogs.single().formattedMessage)
                        assertTrue("committed=false" in disconnectLogs.single().formattedMessage)
                    }
                }
            }
        }
    }

    test("negative cases preserve 503 for dependency EOF, preserve ERROR for DTO construction and JSON serialization failures even during concurrent HTTP/2 reset, and preserve CancellationException") {
        // 1) Dependency EOFException stays 503 not_ready (not downgraded to client disconnect).
        withHealthProbeH2Server(
            checkPostgresReady = { throw EOFException("postgres unexpected EOF") },
            checkRedisReady = { throw EOFException("redis unexpected EOF") },
        ) { harness ->
            HealthProbeH2cTestClient.connect(harness.port).use { client ->
                val reqId = "req-neg-dep-eof-503"
                val response = client.get("/readyz", mapOf(HttpHeaders.XRequestId to reqId))
                assertEquals(503, response.status)
                assertEquals("no-store", response.firstHeader(HttpHeaders.CacheControl))
                val dto = WireJson.decodeFromString<ReadyzResponse>(response.body.decodeToString())
                assertEquals("not_ready", dto.status)
                assertFalse(dto.postgres)
                assertFalse(dto.redis)
                assertTrue("postgres" in dto.failures && "redis" in dto.failures)
                harness.awaitRequest(reqId)
                assertEquals(0, harness.unhandledErrors(reqId).size)
                assertEquals(0, harness.probeDisconnectLogs(requestId = reqId).size)
            }
        }

        // 2) DTO/response construction failure on /readyz (IllegalStateException & EOFException) and /healthz
        //    with AND without concurrent HTTP/2 reset stays Unhandled error ERROR without probe disconnect log.
        run {
            val noResetId = "req-neg-construct-readyz-no-reset"
            val withResetId = "req-neg-construct-readyz-with-reset"
            val eofWithResetId = "req-neg-construct-eof-with-reset"
            val healthzNoResetId = "req-neg-construct-healthz-no-reset"
            val healthzWithResetId = "req-neg-construct-healthz-with-reset"
            val activeRequestId = AtomicReference<String?>(null)
            val enteredConstruct = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
            val releaseConstruct = ConcurrentHashMap<String, CountDownLatch>()

            withHealthProbeH2Server(
                beforeRouting = { call -> activeRequestId.set(call.callId) },
                backendInstanceId = {
                    when (val id = activeRequestId.get()) {
                        healthzNoResetId -> throw IllegalStateException("instance id unavailable")
                        healthzWithResetId -> {
                            enteredConstruct.computeIfAbsent(id) { CompletableDeferred() }.complete(Unit)
                            assertTrue(releaseConstruct.computeIfAbsent(id) { CountDownLatch(1) }.await(5, TimeUnit.SECONDS))
                            throw IllegalStateException("instance id unavailable during reset")
                        }
                        else -> HealthProbeH2BackendInstanceId
                    }
                },
                isDraining = {
                    when (val id = activeRequestId.get()) {
                        noResetId -> throw IllegalStateException("drain probe broken")
                        withResetId -> {
                            enteredConstruct.computeIfAbsent(id) { CompletableDeferred() }.complete(Unit)
                            assertTrue(releaseConstruct.computeIfAbsent(id) { CountDownLatch(1) }.await(5, TimeUnit.SECONDS))
                            throw IllegalStateException("drain probe broken during reset")
                        }
                        eofWithResetId -> {
                            enteredConstruct.computeIfAbsent(id) { CompletableDeferred() }.complete(Unit)
                            assertTrue(releaseConstruct.computeIfAbsent(id) { CountDownLatch(1) }.await(5, TimeUnit.SECONDS))
                            throw EOFException("corrupt drain file during reset")
                        }
                        else -> false
                    }
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    // 2a) /readyz without reset -> 500 + 1 ERROR.
                    val response = client.get("/readyz", mapOf(HttpHeaders.XRequestId to noResetId))
                    assertEquals(500, response.status)
                    assertEquals("no-store", response.firstHeader(HttpHeaders.CacheControl))
                    harness.awaitRequest(noResetId)
                    val noResetErrors = harness.unhandledErrors(noResetId)
                    assertEquals(1, noResetErrors.size)
                    assertEquals(IllegalStateException::class.java.name, noResetErrors.single().throwableProxy?.className)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = noResetId).size)

                    // 2b) /readyz with concurrent HTTP/2 reset -> still 1 ERROR, 0 disconnect logs, StatusPages 500 not intercepted.
                    val resetStream = client.openGet("/readyz", mapOf(HttpHeaders.XRequestId to withResetId))
                    withTimeout(5.seconds) {
                        enteredConstruct.computeIfAbsent(withResetId) { CompletableDeferred() }.await()
                    }
                    client.sendReset(resetStream.streamId)
                    harness.awaitPeerClosed(withResetId)
                    releaseConstruct.computeIfAbsent(withResetId) { CountDownLatch(1) }.countDown()
                    val resetTrace = harness.awaitRequest(withResetId)
                    assertTrue(500 in resetTrace.respondedStatuses)
                    val resetErrors = harness.unhandledErrors(withResetId)
                    assertEquals(1, resetErrors.size)
                    assertEquals(IllegalStateException::class.java.name, resetErrors.single().throwableProxy?.className)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = withResetId).size)

                    // 2c) /readyz construction EOFException with concurrent HTTP/2 reset -> still 1 ERROR, 0 disconnect logs.
                    val eofStream = client.openGet("/readyz", mapOf(HttpHeaders.XRequestId to eofWithResetId))
                    withTimeout(5.seconds) {
                        enteredConstruct.computeIfAbsent(eofWithResetId) { CompletableDeferred() }.await()
                    }
                    client.sendReset(eofStream.streamId)
                    harness.awaitPeerClosed(eofWithResetId)
                    releaseConstruct.computeIfAbsent(eofWithResetId) { CountDownLatch(1) }.countDown()
                    val eofTrace = harness.awaitRequest(eofWithResetId)
                    assertTrue(500 in eofTrace.respondedStatuses)
                    val eofErrors = harness.unhandledErrors(eofWithResetId)
                    assertEquals(1, eofErrors.size)
                    assertEquals(EOFException::class.java.name, eofErrors.single().throwableProxy?.className)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = eofWithResetId).size)

                    // 2d) /healthz DTO construction failure without and with concurrent HTTP/2 reset -> 500 + 1 ERROR, 0 disconnect logs.
                    val healthzResp = client.get("/healthz", mapOf(HttpHeaders.XRequestId to healthzNoResetId))
                    assertEquals(500, healthzResp.status)
                    assertEquals("no-store", healthzResp.firstHeader(HttpHeaders.CacheControl))
                    harness.awaitRequest(healthzNoResetId)
                    assertEquals(1, harness.unhandledErrors(healthzNoResetId).size)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = healthzNoResetId).size)

                    val healthzStream = client.openGet("/healthz", mapOf(HttpHeaders.XRequestId to healthzWithResetId))
                    withTimeout(5.seconds) {
                        enteredConstruct.computeIfAbsent(healthzWithResetId) { CompletableDeferred() }.await()
                    }
                    client.sendReset(healthzStream.streamId)
                    harness.awaitPeerClosed(healthzWithResetId)
                    releaseConstruct.computeIfAbsent(healthzWithResetId) { CountDownLatch(1) }.countDown()
                    val healthzTrace = harness.awaitRequest(healthzWithResetId)
                    assertTrue(500 in healthzTrace.respondedStatuses)
                    val healthzErrors = harness.unhandledErrors(healthzWithResetId)
                    assertEquals(1, healthzErrors.size)
                    assertEquals(IllegalStateException::class.java.name, healthzErrors.single().throwableProxy?.className)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = healthzWithResetId).size)
                }
            }
        }

        // 3) JSON serialization failure in Transform (before ApplicationSendPipeline.After) on /readyz and /healthz
        //    with AND without concurrent HTTP/2 reset stays Unhandled error ERROR and StatusPages 500 is not intercepted.
        for (path in listOf("/readyz", "/healthz")) {
            val suffix = path.removePrefix("/")
            val noResetId = "req-neg-serialize-$suffix-no-reset"
            val withResetId = "req-neg-serialize-$suffix-with-reset"
            val enteredSerialize = CompletableDeferred<Unit>()
            val releaseSerialize = CompletableDeferred<Unit>()

            withHealthProbeH2Server(
                onTransform = { call, subject ->
                    when (call.callId) {
                        noResetId -> if (subject is ReadyzResponse || subject is HealthzResponse) {
                            throw SerializationException("simulated JSON serialization failure")
                        }
                        withResetId -> if (subject is ReadyzResponse || subject is HealthzResponse) {
                            enteredSerialize.complete(Unit)
                            withTimeout(5.seconds) { releaseSerialize.await() }
                            healthProbeH2AwaitPeerClosed(call)
                            throw SerializationException("simulated JSON serialization failure during reset")
                        }
                    }
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    val noResetResp = client.get(path, mapOf(HttpHeaders.XRequestId to noResetId))
                    assertEquals(500, noResetResp.status)
                    assertEquals("no-store", noResetResp.firstHeader(HttpHeaders.CacheControl))
                    harness.awaitRequest(noResetId)
                    val noResetErrors = harness.unhandledErrors(noResetId)
                    assertEquals(1, noResetErrors.size)
                    val noResetProxy = assertNotNull(noResetErrors.single().throwableProxy)
                    assertTrue(
                        noResetProxy.message.orEmpty().contains("JSON", ignoreCase = true) ||
                            noResetProxy.className.contains("Serialization"),
                        "Expected serialization diagnostic error, got ${noResetProxy.className}: ${noResetProxy.message}",
                    )
                    assertEquals(0, harness.probeDisconnectLogs(requestId = noResetId).size)

                    val stream = client.openGet(path, mapOf(HttpHeaders.XRequestId to withResetId))
                    withTimeout(5.seconds) { enteredSerialize.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerClosed(withResetId)
                    releaseSerialize.complete(Unit)
                    val trace = harness.awaitRequest(withResetId)
                    assertTrue(500 in trace.respondedStatuses)
                    val resetErrors = harness.unhandledErrors(withResetId)
                    assertEquals(1, resetErrors.size)
                    val resetProxy = assertNotNull(resetErrors.single().throwableProxy)
                    assertTrue(
                        resetProxy.message.orEmpty().contains("JSON", ignoreCase = true) ||
                            resetProxy.className.contains("Serialization"),
                        "Expected serialization diagnostic error, got ${resetProxy.className}: ${resetProxy.message}",
                    )
                    assertEquals(0, harness.probeDisconnectLogs(requestId = withResetId).size)
                }
            }
        }

        // 4) Uncommitted ChannelWriteException without peerClosed() stays 500 ERROR (not misclassified).
        run {
            val reqId = "req-neg-unproven-write-error"
            val injected = AtomicBoolean(false)
            withHealthProbeH2Server(
                beforeEngine = { call ->
                    if (call.callId == reqId && injected.compareAndSet(false, true)) {
                        assertFalse(call.peerClosed())
                        assertFalse(call.response.isCommitted)
                        throw ChannelWriteException("local non-disconnect write fault", IllegalStateException("bug"))
                    }
                },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    val response = client.get("/readyz", mapOf(HttpHeaders.XRequestId to reqId))
                    assertEquals(500, response.status)
                    harness.awaitRequest(reqId)
                    val errors = harness.unhandledErrors(reqId)
                    assertEquals(1, errors.size)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = reqId).size)
                }
            }
        }

        // 5) CancellationException in readiness probe, /healthz builder, and inside pure write boundary
        //    propagates untouched without ERROR or disconnect logs.
        run {
            val readyzCancelId = "req-neg-cancel-readyz-probe"
            withHealthProbeH2Server(
                checkPostgresReady = { throw CancellationException("readyz probe cancelled") },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    client.openGet("/readyz", mapOf(HttpHeaders.XRequestId to readyzCancelId))
                    val trace = harness.awaitRequest(readyzCancelId)
                    val escaped = assertIs<CancellationException>(trace.escapedThrowable)
                    assertFalse(escaped.isPureResponseWriteDisconnect())
                    assertEquals(0, harness.unhandledErrors(readyzCancelId).size)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = readyzCancelId).size)
                }
            }

            val healthzCancelId = "req-neg-cancel-healthz-build"
            withHealthProbeH2Server(
                backendInstanceId = { throw CancellationException("healthz cancelled") },
            ) { harness ->
                HealthProbeH2cTestClient.connect(harness.port).use { client ->
                    client.openGet("/healthz", mapOf(HttpHeaders.XRequestId to healthzCancelId))
                    val trace = harness.awaitRequest(healthzCancelId)
                    val escaped = assertIs<CancellationException>(trace.escapedThrowable)
                    assertFalse(escaped.isPureResponseWriteDisconnect())
                    assertEquals(0, harness.unhandledErrors(healthzCancelId).size)
                    assertEquals(0, harness.probeDisconnectLogs(requestId = healthzCancelId).size)
                }
            }

            for (path in listOf("/readyz", "/healthz")) {
                val writeCancelId = "req-neg-cancel-write-${path.removePrefix("/")}"
                val enteredWrite = CompletableDeferred<Unit>()
                val releaseWrite = CompletableDeferred<Unit>()
                val injected = AtomicBoolean(false)
                withHealthProbeH2Server(
                    beforeEngine = { call ->
                        if (call.callId == writeCancelId && injected.compareAndSet(false, true)) {
                            enteredWrite.complete(Unit)
                            withTimeout(5.seconds) { releaseWrite.await() }
                            healthProbeH2AwaitPeerClosed(call)
                            throw CancellationException("write cancelled during reset")
                        }
                    },
                ) { harness ->
                    HealthProbeH2cTestClient.connect(harness.port).use { client ->
                        val stream = client.openGet(path, mapOf(HttpHeaders.XRequestId to writeCancelId))
                        withTimeout(5.seconds) { enteredWrite.await() }
                        client.sendReset(stream.streamId)
                        harness.awaitPeerClosed(writeCancelId)
                        releaseWrite.complete(Unit)

                        val trace = harness.awaitRequest(writeCancelId)
                        val escaped = assertIs<CancellationException>(trace.escapedThrowable)
                        assertFalse(escaped.isPureResponseWriteDisconnect())
                        assertEquals(0, harness.unhandledErrors(writeCancelId).size)
                        assertEquals(0, harness.probeDisconnectLogs(requestId = writeCancelId).size)
                    }
                }
            }
        }
    }
}

private data class HealthProbeH2Branch(
    val label: String,
    val path: String,
    val expectedStatus: Int,
    val postgresReady: Boolean,
)

private suspend fun healthProbeH2AwaitPeerClosed(call: ApplicationCall) {
    withTimeout(5.seconds) {
        while (!call.peerClosed()) {
            delay(1.milliseconds)
        }
    }
}

private class HealthProbeH2RequestTrace {
    @Volatile
    var call: ApplicationCall? = null

    @Volatile
    var protocol: String? = null

    @Volatile
    var escapedThrowable: Throwable? = null

    val postEngineReached = AtomicBoolean(false)
    val jettySendBodyBytes = AtomicInteger(0)
    val respondedStatuses = CopyOnWriteArrayList<Int>()
    val jettySendStatuses = CopyOnWriteArrayList<Int>()
    val peerResetObserved = CompletableDeferred<Unit>()
    val pipelineFinished = CompletableDeferred<Unit>()
    val jettyCompleted = CompletableDeferred<Unit>()
}

private class HealthProbeH2TestHarness(
    val port: Int,
    private val traces: ConcurrentHashMap<String, HealthProbeH2RequestTrace>,
    private val appender: HealthProbeH2LogAppender,
) {
    fun traceFor(requestId: String): HealthProbeH2RequestTrace =
        traces.computeIfAbsent(requestId) { HealthProbeH2RequestTrace() }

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

    suspend fun awaitRequest(requestId: String): HealthProbeH2RequestTrace {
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
                ("Unhandled error on GET /readyz" in event.formattedMessage ||
                    "Unhandled error on GET /healthz" in event.formattedMessage) &&
                (requestId == null || matchesRequestId(event, requestId))
        }

    fun probeDisconnectLogs(path: String? = null, requestId: String? = null): List<ILoggingEvent> =
        appender.events.filter { event ->
            val matchesPath = when (path) {
                null -> "GET /readyz response write interrupted" in event.formattedMessage ||
                    "GET /healthz response write interrupted" in event.formattedMessage
                else -> "GET $path response write interrupted" in event.formattedMessage
            }
            matchesPath && (requestId == null || matchesRequestId(event, requestId))
        }

    private fun matchesRequestId(event: ILoggingEvent, requestId: String): Boolean =
        event.mdcPropertyMap["requestId"] == requestId || "requestId=$requestId" in event.formattedMessage
}

private class HealthProbeH2LogAppender : AppenderBase<ILoggingEvent>() {
    val events = CopyOnWriteArrayList<ILoggingEvent>()

    override fun append(eventObject: ILoggingEvent) {
        events.add(eventObject)
    }
}

private suspend fun withHealthProbeH2Server(
    backendInstanceId: () -> String = { HealthProbeH2BackendInstanceId },
    checkPostgresReady: suspend () -> Boolean = { true },
    checkRedisReady: suspend () -> Boolean = { true },
    checkTurnWakeupWorkerReady: suspend () -> Boolean = { true },
    isDraining: () -> Boolean = { false },
    readinessTimeout: Duration = 2.seconds,
    wrapJettyStream: (ApplicationCall, HttpStream) -> HttpStream = { _, stream -> stream },
    beforeRouting: suspend (ApplicationCall) -> Unit = {},
    onTransform: suspend (ApplicationCall, Any) -> Unit = { _, _ -> },
    beforeEngine: suspend (ApplicationCall) -> Unit = {},
    block: suspend (HealthProbeH2TestHarness) -> Unit,
) {
    val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    val appender = HealthProbeH2LogAppender().apply {
        context = rootLogger.loggerContext
        start()
    }
    rootLogger.addAppender(appender)

    val traces = ConcurrentHashMap<String, HealthProbeH2RequestTrace>()
    val spyPlugin = createApplicationPlugin("HealthProbeH2TestSpy") {
        onCall { call ->
            val requestId = call.callId ?: call.request.headers[HttpHeaders.XRequestId] ?: return@onCall
            val trace = traces.computeIfAbsent(requestId) { HealthProbeH2RequestTrace() }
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
                            if (content != null) trace.jettySendBodyBytes.addAndGet(content.remaining())
                            super.send(request, response, last, content, callback)
                        }
                    }
                }
            }
        }
        onCallRespond { call, _ ->
            val requestId = call.callId ?: call.request.headers[HttpHeaders.XRequestId] ?: return@onCallRespond
            val status = call.response.status()?.value ?: return@onCallRespond
            traces.computeIfAbsent(requestId) { HealthProbeH2RequestTrace() }.respondedStatuses.add(status)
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
        val outerSpyPhase = PipelinePhase("HealthProbeH2OuterSpy")
        insertPhaseBefore(ApplicationCallPipeline.Setup, outerSpyPhase)
        intercept(outerSpyPhase) {
            val requestId = context.request.headers[HttpHeaders.XRequestId]
            val trace = requestId?.let { traces.computeIfAbsent(it) { HealthProbeH2RequestTrace() } }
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
        install(spyPlugin)
        intercept(ApplicationCallPipeline.Plugins) {
            beforeRouting(context)
        }

        val beforeTransformPhase = PipelinePhase("HealthProbeH2BeforeTransform")
        sendPipeline.insertPhaseBefore(ApplicationSendPipeline.Transform, beforeTransformPhase)
        sendPipeline.intercept(beforeTransformPhase) { subject ->
            onTransform(context, subject)
        }

        val preEnginePhase = PipelinePhase("HealthProbeH2PreEngine")
        sendPipeline.insertPhaseBefore(ApplicationSendPipeline.Engine, preEnginePhase)
        sendPipeline.intercept(preEnginePhase) {
            beforeEngine(context)
        }

        val postEnginePhase = PipelinePhase("HealthProbeH2PostEngine")
        sendPipeline.insertPhaseAfter(ApplicationSendPipeline.Engine, postEnginePhase)
        sendPipeline.intercept(postEnginePhase) {
            val requestId = context.callId ?: context.request.headers[HttpHeaders.XRequestId]
            if (requestId != null) {
                traces.computeIfAbsent(requestId) { HealthProbeH2RequestTrace() }.postEngineReached.set(true)
            }
        }

        routing {
            installCloudHealthRoutes(
                protocolVersion = HealthProbeH2ProtocolVersion,
                backendInstanceId = backendInstanceId,
                checkPostgresReady = checkPostgresReady,
                checkRedisReady = checkRedisReady,
                checkTurnWakeupWorkerReady = checkTurnWakeupWorkerReady,
                isDraining = isDraining,
                readinessTimeout = readinessTimeout,
            )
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
        block(HealthProbeH2TestHarness(port, traces, appender))
    } finally {
        server.stop(100, 1_000)
        rootLogger.detachAppender(appender)
        appender.stop()
    }
}

private class HealthProbeH2Headers(
    val status: Int,
    val headers: Map<String, List<String>>,
) {
    fun firstHeader(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

private class HealthProbeH2Response(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun firstHeader(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

private class HealthProbeH2StreamHandle(
    val streamId: Int,
) {
    val headersReceived = CompletableDeferred<HealthProbeH2Headers>()
    val completed = CompletableDeferred<HealthProbeH2Response>()
    val body = ByteArrayOutputStream()

    @Volatile
    var responseHeaders: HealthProbeH2Headers? = null

    suspend fun awaitHeaders(): HealthProbeH2Headers = withTimeout(5.seconds) { headersReceived.await() }
    suspend fun awaitResponse(): HealthProbeH2Response = withTimeout(5.seconds) { completed.await() }
}

private class HealthProbeH2cTestClient private constructor(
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
    private val streams = ConcurrentHashMap<Int, HealthProbeH2StreamHandle>()
    private val serverSettingsReceived = CompletableDeferred<Unit>()
    private val pendingSettingsAcks = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
    private val readerThread: Thread
    val goAwayReceived = AtomicBoolean(false)

    @Volatile
    private var closed = false

    init {
        readerThread = thread(name = "health-probe-h2c-reader", isDaemon = true) {
            readLoop()
        }
    }

    suspend fun openGet(path: String, headers: Map<String, String> = emptyMap()): HealthProbeH2StreamHandle {
        val streamId = nextStreamId.getAndAdd(2)
        val handle = HealthProbeH2StreamHandle(streamId)
        streams[streamId] = handle
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                val fields = HttpFields.build()
                for ((name, value) in headers) {
                    fields.add(name, value)
                }
                val meta = MetaData.Request(
                    "GET",
                    HttpURI.from("http", "127.0.0.1", port, path),
                    HttpVersion.HTTP_2,
                    fields,
                )
                val buffer = ByteBuffer.allocate(16_384)
                encoder.encode(buffer, meta)
                buffer.flip()
                val block = ByteArray(buffer.remaining())
                buffer.get(block)
                // FLAGS: END_STREAM (0x01) | END_HEADERS (0x04) = 0x05.
                writeFrameLocked(type = FrameHeaders, flags = 0x05, streamId = streamId, payload = block)
            }
        }
        return handle
    }

    suspend fun get(path: String, headers: Map<String, String> = emptyMap()): HealthProbeH2Response =
        openGet(path, headers).awaitResponse()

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
            val parsed = HealthProbeH2Headers(meta.status, headers)
            val handle = streams[activeHeaderStreamId]
            if (handle != null) {
                handle.responseHeaders = parsed
                handle.headersReceived.complete(parsed)
                if (activeHeaderEndStream) {
                    handle.completed.complete(HealthProbeH2Response(parsed.status, parsed.headers, handle.body.toByteArray()))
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
                            handle.completed.complete(HealthProbeH2Response(parsed.status, parsed.headers, handle.body.toByteArray()))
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

        private fun settingsInitialWindowPayload(windowSize: Int): ByteArray = byteArrayOf(
            ((SettingInitialWindowSize ushr 8) and 0xff).toByte(),
            (SettingInitialWindowSize and 0xff).toByte(),
            ((windowSize ushr 24) and 0xff).toByte(),
            ((windowSize ushr 16) and 0xff).toByte(),
            ((windowSize ushr 8) and 0xff).toByte(),
            (windowSize and 0xff).toByte(),
        )

        suspend fun connect(port: Int, initialWindowSize: Int? = null): HealthProbeH2cTestClient {
            val socket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).apply { tcpNoDelay = true }
            }
            val client = HealthProbeH2cTestClient(port, socket)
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
