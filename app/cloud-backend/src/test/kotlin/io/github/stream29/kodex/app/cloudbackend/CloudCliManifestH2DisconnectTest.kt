package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentCliCore
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliLauncher
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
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
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.LongSupplier
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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

val cloudCliManifestH2DisconnectTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("serves 200 with strong ETag and Cache-Control, 304 for strong/weak/wildcard If-None-Match, and 404 when unstaged over HTTP/2") {
        val manifest = sampleManifest()
        val manifestBytes = Json.encodeToString(manifest).encodeToByteArray()
        val expectedEtag = sha256StrongEtag(manifestBytes)

        withTempDir { dir ->
            val manifestFile = File(dir, "manifest.json").apply { writeBytes(manifestBytes) }
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = null,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader { manifestFile.toURI().toURL() },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    val okReqId = "req-normal-200"
                    val ok = client.get(EnvironmentCliManifestPath, mapOf(HttpHeaders.XRequestId to okReqId))
                    assertEquals(200, ok.status)
                    assertEquals("no-cache", ok.firstHeader(HttpHeaders.CacheControl))
                    assertEquals(expectedEtag, ok.firstHeader(HttpHeaders.ETag))
                    assertEquals(manifest, Json.decodeFromString<EnvironmentCliManifest>(ok.body.decodeToString()))
                    val okRecord = harness.awaitRequest(okReqId)
                    assertEquals("h2", okRecord.protocol)

                    for ((index, validator) in listOf(
                        expectedEtag,
                        "W/$expectedEtag",
                        "\"other\", W/$expectedEtag",
                        "*",
                    ).withIndex()) {
                        val reqId = "req-normal-304-$index"
                        val notModified = client.get(
                            EnvironmentCliManifestPath,
                            mapOf(
                                HttpHeaders.XRequestId to reqId,
                                HttpHeaders.IfNoneMatch to validator,
                            ),
                        )
                        assertEquals(304, notModified.status)
                        assertEquals(0, notModified.body.size)
                        assertEquals("no-cache", notModified.firstHeader(HttpHeaders.CacheControl))
                        assertEquals(expectedEtag, notModified.firstHeader(HttpHeaders.ETag))
                        harness.awaitRequest(reqId)
                    }

                    val mismatchReqId = "req-normal-mismatch"
                    val mismatch = client.get(
                        EnvironmentCliManifestPath,
                        mapOf(
                            HttpHeaders.XRequestId to mismatchReqId,
                            HttpHeaders.IfNoneMatch to "\"0000\"",
                        ),
                    )
                    assertEquals(200, mismatch.status)
                    assertEquals(expectedEtag, mismatch.firstHeader(HttpHeaders.ETag))
                    harness.awaitRequest(mismatchReqId)
                }

                assertEquals(0, harness.unhandledErrors().size)
                assertEquals(0, harness.manifestDisconnectLogs().size)
            }
        }

        val unstagedAssets = CloudCliAssetService(
            cliAssetsDir = null,
            releaseBaseUrl = null,
            version = manifest.version,
            assetClassLoader = manifestClassLoader { null },
        )
        withManifestH2Server(unstagedAssets) { harness ->
            ManifestH2cTestClient.connect(harness.port).use { client ->
                val reqId = "req-normal-404"
                val missing = client.get(EnvironmentCliManifestPath, mapOf(HttpHeaders.XRequestId to reqId))
                assertEquals(404, missing.status)
                val body = Json.decodeFromString<CloudErrorResponse>(missing.body.decodeToString())
                assertTrue("not staged" in body.error)
                harness.awaitRequest(reqId)
            }
            assertEquals(0, harness.unhandledErrors().size)
            assertEquals(0, harness.manifestDisconnectLogs().size)
        }
    }

    test("real HTTP/2 post-commit 200 reset under zero flow-control window logs once without 500 ERROR and isolates same-connection streams") {
        val manifest = sampleManifest()
        val manifestBytes = Json.encodeToString(manifest).encodeToByteArray()
        val expectedEtag = sha256StrongEtag(manifestBytes)

        withTempDir { dir ->
            val manifestFile = File(dir, "manifest.json").apply { writeBytes(manifestBytes) }
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = null,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader { manifestFile.toURI().toURL() },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port, initialWindowSize = 0).use { client ->
                    val resetReqId = "req-h2-zero-window-reset"
                    val stream1 = client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to resetReqId),
                    )
                    val headers = stream1.awaitHeaders()
                    assertEquals(200, headers.status)
                    assertEquals(expectedEtag, headers.firstHeader(HttpHeaders.ETag))

                    client.sendReset(stream1.streamId)
                    val resetRecord = harness.awaitRequest(resetReqId)
                    assertEquals("h2", resetRecord.protocol)
                    assertNull(resetRecord.escapedThrowable)
                    assertFalse(500 in resetRecord.respondedStatuses)
                    assertFalse(500 in resetRecord.jettySendStatuses)
                    assertEquals(0, harness.unhandledErrors(resetReqId).size)
                    val disconnectLogs = harness.manifestDisconnectLogs(resetReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$resetReqId" in disconnectLogs.single().formattedMessage)

                    // Restore flow-control window on the SAME HTTP/2 connection and verify subsequent stream succeeds.
                    client.updateInitialWindowSize(65_535)
                    val healthyReqId = "req-h2-same-conn-after-reset"
                    val healthy = client.get(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to healthyReqId),
                    )
                    assertEquals(200, healthy.status)
                    assertEquals(expectedEtag, healthy.firstHeader(HttpHeaders.ETag))
                    assertEquals(manifest, Json.decodeFromString<EnvironmentCliManifest>(healthy.body.decodeToString()))
                    harness.awaitRequest(healthyReqId)
                    assertEquals(0, harness.unhandledErrors(healthyReqId).size)
                    assertEquals(0, harness.manifestDisconnectLogs(healthyReqId).size)
                }
            }
        }
    }

    test("post-commit HTTP/2 reset via Jetty cancelSend and async send callback handles 200, 304, and 404 with single deduped non-ERROR log") {
        val manifest = sampleManifest()
        val manifestBytes = Json.encodeToString(manifest).encodeToByteArray()
        val expectedEtag = sha256StrongEtag(manifestBytes)

        data class PostCommitBranch(
            val label: String,
            val staged: Boolean,
            val headers: Map<String, String>,
            val expectedStatus: Int,
            val expectedHealthyStatus: Int,
        )

        val branches = listOf(
            PostCommitBranch("200", true, emptyMap(), 200, 200),
            PostCommitBranch("304", true, mapOf(HttpHeaders.IfNoneMatch to expectedEtag), 304, 304),
            PostCommitBranch("404", false, emptyMap(), 404, 404),
        )

        withTempDir { dir ->
            val manifestFile = File(dir, "manifest.json").apply { writeBytes(manifestBytes) }
            for (branch in branches) {
                val targetReqId = "req-postcommit-cancelsend-${branch.label}"
                val sendIntercepted = CompletableDeferred<Pair<Boolean, Int?>>()
                val cliAssets = CloudCliAssetService(
                    cliAssetsDir = null,
                    releaseBaseUrl = null,
                    version = manifest.version,
                    assetClassLoader = manifestClassLoader { if (branch.staged) manifestFile.toURI().toURL() else null },
                )
                withManifestH2Server(
                    cliAssets = cliAssets,
                    wrapJettyStream = { call, stream ->
                        if (call.callId != targetReqId) stream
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
                                // Hold the first in-flight write until real RST_STREAM drives Jetty cancelSend.
                                pendingCallback.set(callback)
                                sendIntercepted.complete(call.response.isCommitted to response?.status)
                            }

                            override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable {
                                val inner: Runnable? = stream.cancelSend(cause, appCallback)
                                return Runnable {
                                    pendingCallback.getAndSet(null)?.failed(cause)
                                    inner?.run()
                                }
                            }
                        }
                    },
                ) { harness ->
                    ManifestH2cTestClient.connect(harness.port).use { client ->
                        val stream = client.openGet(
                            EnvironmentCliManifestPath,
                            branch.headers + (HttpHeaders.XRequestId to targetReqId),
                        )
                        val (committedAtSend, sendStatus) = withTimeout(5.seconds) { sendIntercepted.await() }
                        assertTrue(committedAtSend)
                        assertEquals(branch.expectedStatus, sendStatus)
                        client.sendReset(stream.streamId)

                        val record = harness.awaitRequest(targetReqId)
                        assertNull(record.escapedThrowable)
                        assertFalse(500 in record.respondedStatuses)
                        assertFalse(500 in record.jettySendStatuses)
                        assertEquals(0, harness.unhandledErrors(targetReqId).size)
                        val disconnectLogs = harness.manifestDisconnectLogs(targetReqId)
                        assertEquals(1, disconnectLogs.size)
                        assertTrue(disconnectLogs.single().level != Level.ERROR)
                        assertTrue("requestId=$targetReqId" in disconnectLogs.single().formattedMessage)

                        // Same HTTP/2 connection continues serving normally after single-stream reset.
                        val healthyReqId = "req-postcommit-healthy-${branch.label}"
                        val healthy = client.get(
                            EnvironmentCliManifestPath,
                            branch.headers + (HttpHeaders.XRequestId to healthyReqId),
                        )
                        assertEquals(branch.expectedHealthyStatus, healthy.status)
                        harness.awaitRequest(healthyReqId)
                        assertEquals(0, harness.unhandledErrors(healthyReqId).size)
                    }
                }
            }

            // Async HttpStream.send callback failing on an unrelated thread without MDC still logs captured requestId once.
            val asyncReqId = "req-async-send-callback-200"
            val asyncSendReturned = CompletableDeferred<Unit>()
            val asyncCliAssets = CloudCliAssetService(
                cliAssetsDir = null,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader { manifestFile.toURI().toURL() },
            )
            withManifestH2Server(
                cliAssets = asyncCliAssets,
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
                            thread(name = "manifest-async-write-fail", isDaemon = true) {
                                asyncSendReturned.complete(Unit)
                                callback.failed(EofException("async reset"))
                            }
                        }
                    }
                },
            ) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to asyncReqId),
                    )
                    withTimeout(5.seconds) { asyncSendReturned.await() }
                    val record = harness.awaitRequest(asyncReqId)
                    assertNull(record.escapedThrowable)
                    assertFalse(500 in record.respondedStatuses)
                    assertFalse(500 in record.jettySendStatuses)
                    assertEquals(0, harness.unhandledErrors(asyncReqId).size)
                    val disconnectLogs = harness.manifestDisconnectLogs(asyncReqId)
                    assertEquals(1, disconnectLogs.size)
                    assertTrue(disconnectLogs.single().level != Level.ERROR)
                    assertTrue("requestId=$asyncReqId" in disconnectLogs.single().formattedMessage)

                    val healthyReqId = "req-async-send-callback-healthy"
                    val healthy = client.get(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to healthyReqId),
                    )
                    assertEquals(200, healthy.status)
                    harness.awaitRequest(healthyReqId)
                }
            }
        }
    }

    test("pre-commit HTTP/2 reset before write boundary and pre-commit ChannelWriteException/ClosedByteChannelException exit via ChannelIOException without 500 or 404") {
        val manifest = sampleManifest()
        val manifestBytes = Json.encodeToString(manifest).encodeToByteArray()
        val expectedEtag = sha256StrongEtag(manifestBytes)

        data class PreCommitBranch(
            val label: String,
            val staged: Boolean,
            val headers: Map<String, String>,
            val expectedHealthyStatus: Int,
        )

        val preCommitBranches = listOf(
            PreCommitBranch("200", true, emptyMap(), 200),
            PreCommitBranch("304", true, mapOf(HttpHeaders.IfNoneMatch to expectedEtag), 304),
            PreCommitBranch("404", false, emptyMap(), 404),
        )

        withTempDir { dir ->
            val manifestFile = File(dir, "manifest.json").apply { writeBytes(manifestBytes) }
            for (branch in preCommitBranches) {
                val targetReqId = "req-precommit-${branch.label}"
                val enteredResolve = CompletableDeferred<Unit>()
                val releaseResolve = CountDownLatch(1)
                val cliAssets = CloudCliAssetService(
                    cliAssetsDir = null,
                    releaseBaseUrl = null,
                    version = manifest.version,
                    assetClassLoader = manifestClassLoader {
                        enteredResolve.complete(Unit)
                        assertTrue(releaseResolve.await(5, TimeUnit.SECONDS))
                        if (branch.staged) manifestFile.toURI().toURL() else null
                    },
                )
                withManifestH2Server(cliAssets) { harness ->
                    ManifestH2cTestClient.connect(harness.port).use { client ->
                        val stream = client.openGet(
                            EnvironmentCliManifestPath,
                            branch.headers + (HttpHeaders.XRequestId to targetReqId),
                        )
                        withTimeout(5.seconds) { enteredResolve.await() }
                        client.sendReset(stream.streamId)
                        harness.awaitPeerReset(targetReqId)
                        releaseResolve.countDown()

                        val record = harness.awaitRequest(targetReqId)
                        val escaped = assertIs<ChannelIOException>(record.escapedThrowable)
                        assertTrue(escaped.isPureResponseWriteDisconnect())
                        assertTrue(record.respondedStatuses.isEmpty())
                        assertFalse(500 in record.jettySendStatuses)
                        if (branch.staged) assertFalse(404 in record.jettySendStatuses)
                        assertEquals(0, harness.unhandledErrors(targetReqId).size)
                        val disconnectLogs = harness.manifestDisconnectLogs(targetReqId)
                        assertEquals(1, disconnectLogs.size)
                        assertTrue(disconnectLogs.single().level != Level.ERROR)
                        assertTrue("requestId=$targetReqId" in disconnectLogs.single().formattedMessage)

                        // Same HTTP/2 connection stays healthy for subsequent streams.
                        val healthyReqId = "req-precommit-healthy-${branch.label}"
                        val healthy = client.get(
                            EnvironmentCliManifestPath,
                            branch.headers + (HttpHeaders.XRequestId to healthyReqId),
                        )
                        assertEquals(branch.expectedHealthyStatus, healthy.status)
                        harness.awaitRequest(healthyReqId)
                        assertEquals(0, harness.unhandledErrors(healthyReqId).size)
                    }
                }
            }

            // Pre-commit failures inside send() throwing ChannelWriteException and ClosedByteChannelException.
            val preCommitExceptions: List<Pair<String, () -> Exception>> = listOf(
                "channel-write" to { ChannelWriteException("pre-commit write reset", IOException("reset")) },
                "closed-byte-channel" to { ClosedByteChannelException(IOException("closed")) },
            )
            for ((label, failureFactory) in preCommitExceptions) {
                val targetReqId = "req-precommit-throw-$label"
                val enteredSendBeforeCommit = CompletableDeferred<Unit>()
                val releaseSend = CompletableDeferred<Unit>()
                val injected = AtomicBoolean(false)
                val cliAssets = CloudCliAssetService(
                    cliAssetsDir = null,
                    releaseBaseUrl = null,
                    version = manifest.version,
                    assetClassLoader = manifestClassLoader { manifestFile.toURI().toURL() },
                )
                withManifestH2Server(
                    cliAssets = cliAssets,
                    beforeSend = { call ->
                        if (call.callId == targetReqId && injected.compareAndSet(false, true)) {
                            assertFalse(call.response.isCommitted)
                            enteredSendBeforeCommit.complete(Unit)
                            withTimeout(5.seconds) { releaseSend.await() }
                            throw failureFactory()
                        }
                    },
                ) { harness ->
                    ManifestH2cTestClient.connect(harness.port).use { client ->
                        val stream = client.openGet(
                            EnvironmentCliManifestPath,
                            mapOf(HttpHeaders.XRequestId to targetReqId),
                        )
                        withTimeout(5.seconds) { enteredSendBeforeCommit.await() }
                        client.sendReset(stream.streamId)
                        harness.awaitPeerReset(targetReqId)
                        releaseSend.complete(Unit)

                        val record = harness.awaitRequest(targetReqId)
                        val escaped = assertIs<ChannelIOException>(record.escapedThrowable)
                        assertTrue(escaped.isPureResponseWriteDisconnect())
                        assertFalse(500 in record.respondedStatuses)
                        assertEquals(0, harness.unhandledErrors(targetReqId).size)
                        val disconnectLogs = harness.manifestDisconnectLogs(targetReqId)
                        assertEquals(1, disconnectLogs.size)
                        assertTrue(disconnectLogs.single().level != Level.ERROR)
                        assertTrue("requestId=$targetReqId" in disconnectLogs.single().formattedMessage)
                    }
                }
            }
        }
    }

    test("negative cases preserve ERROR logging for corrupt gzip EOFException, invalid manifest JSON, and internal failures even during concurrent HTTP/2 reset, and preserve CancellationException") {
        val manifest = sampleManifest()

        // 1) Local corrupted .gz EOFException without reset -> 500 + ERROR log.
        withTempDir { assetsDir ->
            stageCorruptGzipAndArchive(assetsDir, manifest.version)
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = assetsDir,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader { null },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    val reqId = "req-neg-corrupt-gz-no-reset"
                    val response = client.get(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to reqId),
                    )
                    assertEquals(500, response.status)
                    harness.awaitRequest(reqId)
                    val errors = harness.unhandledErrors(reqId)
                    assertEquals(1, errors.size)
                    assertEquals(EOFException::class.java.name, errors.single().throwableProxy?.className)
                    assertEquals(0, harness.manifestDisconnectLogs(reqId).size)
                }
            }
        }

        // 2) Local corrupted .gz EOFException WHILE peer resets HTTP/2 stream -> peerClosed() is true, still logged as ERROR.
        withTempDir { assetsDir ->
            stageCorruptGzipAndArchive(assetsDir, manifest.version)
            val reqId = "req-neg-corrupt-gz-with-reset"
            val enteredResolve = CompletableDeferred<Unit>()
            val releaseResolve = CountDownLatch(1)
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = assetsDir,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader {
                    enteredResolve.complete(Unit)
                    assertTrue(releaseResolve.await(5, TimeUnit.SECONDS))
                    null
                },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to reqId),
                    )
                    withTimeout(5.seconds) { enteredResolve.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerReset(reqId)
                    releaseResolve.countDown()

                    harness.awaitRequest(reqId)
                    val errors = harness.unhandledErrors(reqId)
                    assertEquals(1, errors.size)
                    assertEquals(EOFException::class.java.name, errors.single().throwableProxy?.className)
                    assertEquals(0, harness.manifestDisconnectLogs(reqId).size)
                }
            }
        }

        // 3) Corrupted embedded manifest JSON parse error during concurrent HTTP/2 reset -> still logged as ERROR.
        withTempDir { assetsDir ->
            val badManifestFile = File(assetsDir, "bad-manifest.json").apply { writeText("{ invalid json") }
            File(assetsDir, "kodex-${manifest.version}-linux-x64.tar.gz").writeBytes("archive".encodeToByteArray())
            val reqId = "req-neg-bad-json-with-reset"
            val enteredResolve = CompletableDeferred<Unit>()
            val releaseResolve = CountDownLatch(1)
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = assetsDir,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader {
                    enteredResolve.complete(Unit)
                    assertTrue(releaseResolve.await(5, TimeUnit.SECONDS))
                    badManifestFile.toURI().toURL()
                },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to reqId),
                    )
                    withTimeout(5.seconds) { enteredResolve.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerReset(reqId)
                    releaseResolve.countDown()

                    harness.awaitRequest(reqId)
                    val errors = harness.unhandledErrors(reqId)
                    assertEquals(1, errors.size)
                    val proxy = assertNotNull(errors.single().throwableProxy)
                    assertTrue(
                        proxy.message.orEmpty().contains("JSON", ignoreCase = true) ||
                            proxy.className.contains("Serialization") ||
                            proxy.className.contains("JsonDecoding"),
                        "Expected serialization diagnostic error, got ${proxy.className}: ${proxy.message}",
                    )
                    assertEquals(0, harness.manifestDisconnectLogs(reqId).size)
                }
            }
        }

        // 4) Real internal failure (IllegalStateException) during concurrent HTTP/2 reset -> still logged as ERROR.
        run {
            val reqId = "req-neg-internal-error-with-reset"
            val enteredResolve = CompletableDeferred<Unit>()
            val releaseResolve = CountDownLatch(1)
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = null,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader {
                    enteredResolve.complete(Unit)
                    assertTrue(releaseResolve.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("manifest storage failure")
                },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to reqId),
                    )
                    withTimeout(5.seconds) { enteredResolve.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerReset(reqId)
                    releaseResolve.countDown()

                    harness.awaitRequest(reqId)
                    val errors = harness.unhandledErrors(reqId)
                    assertEquals(1, errors.size)
                    assertEquals(IllegalStateException::class.java.name, errors.single().throwableProxy?.className)
                    assertEquals(0, harness.manifestDisconnectLogs(reqId).size)
                }
            }
        }

        // 5) CancellationException in resolveManifest() and inside pure write boundary preserves cancellation semantics.
        run {
            val resolveCancelReqId = "req-neg-cancel-resolve"
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = null,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader {
                    throw CancellationException("resolve cancelled")
                },
            )
            withManifestH2Server(cliAssets) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to resolveCancelReqId),
                    )
                    val record = harness.awaitRequest(resolveCancelReqId)
                    assertIs<CancellationException>(record.escapedThrowable)
                    assertEquals(0, harness.unhandledErrors(resolveCancelReqId).size)
                    assertEquals(0, harness.manifestDisconnectLogs(resolveCancelReqId).size)
                }
            }
        }

        withTempDir { dir ->
            val manifestBytes = Json.encodeToString(manifest).encodeToByteArray()
            val manifestFile = File(dir, "manifest.json").apply { writeBytes(manifestBytes) }
            val writeCancelReqId = "req-neg-cancel-write"
            val enteredSend = CompletableDeferred<Unit>()
            val releaseSend = CompletableDeferred<Unit>()
            val injected = AtomicBoolean(false)
            val cliAssets = CloudCliAssetService(
                cliAssetsDir = null,
                releaseBaseUrl = null,
                version = manifest.version,
                assetClassLoader = manifestClassLoader { manifestFile.toURI().toURL() },
            )
            withManifestH2Server(
                cliAssets = cliAssets,
                beforeSend = { call ->
                    if (call.callId == writeCancelReqId && injected.compareAndSet(false, true)) {
                        enteredSend.complete(Unit)
                        withTimeout(5.seconds) { releaseSend.await() }
                        throw CancellationException("write cancelled")
                    }
                },
            ) { harness ->
                ManifestH2cTestClient.connect(harness.port).use { client ->
                    val stream = client.openGet(
                        EnvironmentCliManifestPath,
                        mapOf(HttpHeaders.XRequestId to writeCancelReqId),
                    )
                    withTimeout(5.seconds) { enteredSend.await() }
                    client.sendReset(stream.streamId)
                    harness.awaitPeerReset(writeCancelReqId)
                    releaseSend.complete(Unit)

                    val record = harness.awaitRequest(writeCancelReqId)
                    val escaped = assertIs<CancellationException>(record.escapedThrowable)
                    assertFalse(escaped.isPureResponseWriteDisconnect())
                    assertEquals(0, harness.unhandledErrors(writeCancelReqId).size)
                    assertEquals(0, harness.manifestDisconnectLogs(writeCancelReqId).size)
                }
            }
        }
    }
}

private fun sampleManifest(): EnvironmentCliManifest = EnvironmentCliManifest(
    schemaVersion = EnvironmentCliManifestSchemaVersion,
    version = "0.16.0",
    businessProtocol = "0.16.0",
    targets = mapOf(
        "linux-x64" to EnvironmentCliTarget(
            core = EnvironmentCliCore(
                path = "$EnvironmentCliDownloadPrefix/kodex-core-0.16.0-linux-x64",
                sha256 = "a".repeat(64),
                size = 4096L,
                gzipAvailable = true,
            ),
            launcher = EnvironmentCliLauncher(
                path = "$EnvironmentCliDownloadPrefix/kodex-0.16.0-linux-x64.tar.gz",
                sha256 = "b".repeat(64),
            ),
        ),
    ),
)

private fun sha256StrongEtag(bytes: ByteArray): String =
    "\"${MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()}\""

private fun stageCorruptGzipAndArchive(dir: File, version: String) {
    val validGz = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { gz ->
            gz.write("corrupted-core-payload".encodeToByteArray())
        }
        out.toByteArray()
    }
    // Truncating the gzip trailer triggers java.io.EOFException inside GZIPInputStream.
    val truncatedGz = validGz.copyOf(validGz.size - 4)
    File(dir, "kodex-core-$version-linux-x64.gz").writeBytes(truncatedGz)
    File(dir, "kodex-$version-linux-x64.tar.gz").writeBytes("dummy-archive".encodeToByteArray())
}

private fun manifestClassLoader(resolveManifestUrl: () -> URL?): ClassLoader =
    object : ClassLoader(null) {
        override fun getResource(name: String): URL? =
            if (name == "static/cli/manifest.json") resolveManifestUrl() else null
    }

private suspend fun withTempDir(block: suspend (File) -> Unit) {
    val dir = Files.createTempDirectory("kodex-manifest-h2-test-").toFile()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

private class RequestTrace {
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

private class ManifestH2TestHarness(
    val port: Int,
    private val traces: ConcurrentHashMap<String, RequestTrace>,
    private val appender: CapturingLogAppender,
) {
    fun traceFor(requestId: String): RequestTrace =
        traces.computeIfAbsent(requestId) { RequestTrace() }

    suspend fun awaitPeerReset(requestId: String) {
        withTimeout(5.seconds) {
            traceFor(requestId).peerResetObserved.await()
        }
    }

    suspend fun awaitRequest(requestId: String): RequestTrace {
        val trace = traceFor(requestId)
        try {
            withTimeout(5.seconds) {
                trace.pipelineFinished.await()
                trace.jettyCompleted.await()
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(
                "Timed out awaiting $requestId: pipelineFinished=${trace.pipelineFinished.isCompleted}, jettyCompleted=${trace.jettyCompleted.isCompleted}, peerReset=${trace.peerResetObserved.isCompleted}, jettySendStatuses=${trace.jettySendStatuses}, responded=${trace.respondedStatuses}",
                e,
            )
        }
        return trace
    }

    fun unhandledErrors(requestId: String? = null): List<ILoggingEvent> =
        appender.events.filter { event ->
            event.level == Level.ERROR &&
                "Unhandled error on GET $EnvironmentCliManifestPath" in event.formattedMessage &&
                (requestId == null || matchesRequestId(event, requestId))
        }

    fun manifestDisconnectLogs(requestId: String? = null): List<ILoggingEvent> =
        appender.events.filter { event ->
            "GET $EnvironmentCliManifestPath response write interrupted" in event.formattedMessage &&
                (requestId == null || matchesRequestId(event, requestId))
        }

    private fun matchesRequestId(event: ILoggingEvent, requestId: String): Boolean =
        event.mdcPropertyMap["requestId"] == requestId || "requestId=$requestId" in event.formattedMessage
}

private class CapturingLogAppender : AppenderBase<ILoggingEvent>() {
    val events = CopyOnWriteArrayList<ILoggingEvent>()

    override fun append(eventObject: ILoggingEvent) {
        events.add(eventObject)
    }
}

private suspend fun withManifestH2Server(
    cliAssets: CloudCliAssetService,
    wrapJettyStream: (ApplicationCall, HttpStream) -> HttpStream = { _, stream -> stream },
    beforeSend: suspend (ApplicationCall) -> Unit = {},
    block: suspend (ManifestH2TestHarness) -> Unit,
) {
    val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    val appender = CapturingLogAppender().apply {
        context = rootLogger.loggerContext
        start()
    }
    rootLogger.addAppender(appender)

    val traces = ConcurrentHashMap<String, RequestTrace>()
    val config = CloudBackendServerConfig(
        host = "127.0.0.1",
        port = 0,
        insecureHttp = true,
        ingressClientCertificatePath = null,
    )
    val spyPlugin = createApplicationPlugin("ManifestH2TestSpy") {
        onCall { call ->
            val requestId = call.callId ?: call.request.headers[HttpHeaders.XRequestId] ?: return@onCall
            val trace = traces.computeIfAbsent(requestId) { RequestTrace() }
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
        onCallRespond { call, _ ->
            val requestId = call.callId ?: call.request.headers[HttpHeaders.XRequestId] ?: return@onCallRespond
            val status = call.response.status()?.value ?: return@onCallRespond
            traces.computeIfAbsent(requestId) { RequestTrace() }.respondedStatuses.add(status)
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
        val outerSpyPhase = PipelinePhase("ManifestH2OuterSpy")
        insertPhaseBefore(ApplicationCallPipeline.Setup, outerSpyPhase)
        intercept(outerSpyPhase) {
            val requestId = context.request.headers[HttpHeaders.XRequestId]
            val trace = requestId?.let { traces.computeIfAbsent(it) { RequestTrace() } }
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
        sendPipeline.intercept(ApplicationSendPipeline.Before) {
            beforeSend(context)
        }
        routing {
            installCloudEnvironmentConnectRoutes(
                config = config,
                trustedProxies = TrustedProxyAllowlist(emptyList()),
                connectStore = null,
                cliAssets = cliAssets,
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
        block(ManifestH2TestHarness(port, traces, appender))
    } finally {
        server.stop(100, 1_000)
        rootLogger.detachAppender(appender)
        appender.stop()
    }
}

private class ManifestH2Headers(
    val status: Int,
    val headers: Map<String, List<String>>,
) {
    fun firstHeader(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

private class ManifestH2Response(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun firstHeader(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

private class ManifestH2StreamHandle(
    val streamId: Int,
) {
    val headersReceived = CompletableDeferred<ManifestH2Headers>()
    val completed = CompletableDeferred<ManifestH2Response>()
    val body = ByteArrayOutputStream()

    @Volatile
    var responseHeaders: ManifestH2Headers? = null

    suspend fun awaitHeaders(): ManifestH2Headers = withTimeout(5.seconds) { headersReceived.await() }
    suspend fun awaitResponse(): ManifestH2Response = withTimeout(5.seconds) { completed.await() }
}

private class ManifestH2cTestClient private constructor(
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
    private val streams = ConcurrentHashMap<Int, ManifestH2StreamHandle>()
    private val serverSettingsReceived = CompletableDeferred<Unit>()
    private val pendingSettingsAcks = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
    private val readerThread: Thread

    @Volatile
    private var closed = false

    init {
        readerThread = thread(name = "h2c-test-client-reader", isDaemon = true) {
            readLoop()
        }
    }

    suspend fun openGet(path: String, headers: Map<String, String> = emptyMap()): ManifestH2StreamHandle {
        val streamId = nextStreamId.getAndAdd(2)
        val handle = ManifestH2StreamHandle(streamId)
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

    suspend fun get(path: String, headers: Map<String, String> = emptyMap()): ManifestH2Response =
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
            val parsed = ManifestH2Headers(meta.status, headers)
            val handle = streams[activeHeaderStreamId]
            if (handle != null) {
                handle.responseHeaders = parsed
                handle.headersReceived.complete(parsed)
                if (activeHeaderEndStream) {
                    handle.completed.complete(ManifestH2Response(parsed.status, parsed.headers, handle.body.toByteArray()))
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
                            handle.completed.complete(ManifestH2Response(parsed.status, parsed.headers, handle.body.toByteArray()))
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

        suspend fun connect(port: Int, initialWindowSize: Int? = null): ManifestH2cTestClient {
            val socket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).apply { tcpNoDelay = true }
            }
            val client = ManifestH2cTestClient(port, socket)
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
