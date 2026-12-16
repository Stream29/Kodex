@file:OptIn(io.ktor.utils.io.InternalAPI::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.routing
import io.ktor.utils.io.ReaderJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.jetty.http.HttpVersion
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.io.EofException
import org.eclipse.jetty.server.HttpStream
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.util.BufferUtil
import org.eclipse.jetty.util.Callback
import java.io.InputStream
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val historyRoute = AgentBusinessRoutes.history
private val historyPath = historyRoute.pathTemplate.replace("{agentId}", "37")
private const val HealthyPath = "/api/providers"
private val historyQuery = AgentHistoryQuery.IndexPage(TimelineHead(RevertClock(1), 0), Span(0, 0), 1)
private val historyRequest = BusinessJson.encode(checkNotNull(historyRoute.requestSerializer), historyQuery)
private const val ProbeHeader = "X-Fixture-Probe"

val ktorJettyAbortedWriteTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (version in HttpClient.Version.entries) {
        for (size in listOf(1024, 512 * 1024, 1536 * 1024)) {
            for (encoding in listOf("identity", "gzip")) {
                test("$version $encoding $size-byte history abort completes the active response writer") {
                    val probe = HistoryWriteProbe(size)
                    withHistoryWriteServer(probe) { origin, tls ->
                        if (version == HttpClient.Version.HTTP_2) {
                            HttpClient.newBuilder().version(version).sslContext(tls.clientContext)
                                .proxy(ProxySelector.of(null)).connectTimeout(Duration.ofSeconds(3)).build().useHistoryClient { client ->
                                    val request = HttpRequest.newBuilder(URI("$origin$historyPath"))
                                        .timeout(Duration.ofSeconds(5))
                                        .header(ProbeHeader, "abort")
                                        .header("Accept-Encoding", encoding)
                                        .header("Content-Type", "application/json")
                                        .POST(HttpRequest.BodyPublishers.ofString(historyRequest)).build()
                                    val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
                                    response.body().use { input ->
                                        assertEquals(version, response.version())
                                        assertEquals(200, response.statusCode())
                                        assertEquals(encoding, response.headers().firstValue("Content-Encoding").orElse("identity"))
                                        assertTrue(input.read() >= 0, "Expected response data before the reset")
                                        probe.assertWritePending()
                                    }
                                    probe.assertWriteFinished("h2", encoding)
                                    val healthy = client.send(
                                        HttpRequest.newBuilder(URI("$origin$HealthyPath")).timeout(Duration.ofSeconds(5)).GET().build(),
                                        HttpResponse.BodyHandlers.ofString(),
                                    )
                                    assertEquals(version, healthy.version())
                                    assertEquals(200, healthy.statusCode())
                                    assertEquals("[]", healthy.body())
                                    assertEquals(probe.historyConnection, probe.healthyConnection)
                                }
                        } else {
                            val uri = URI(origin)
                            val transport = java.net.Socket(Proxy.NO_PROXY)
                            transport.use { tcp ->
                                tcp.connect(java.net.InetSocketAddress(uri.host, uri.port), 3_000)
                                tcp.setSoLinger(true, 0)
                                val socket = tls.clientContext.socketFactory.createSocket(tcp, uri.host, uri.port, false) as SSLSocket
                                socket.use {
                                    socket.soTimeout = 5_000
                                    socket.startHandshake()
                                    val request = "POST $historyPath HTTP/1.1\r\nHost: ${uri.host}:${uri.port}\r\n" +
                                        "$ProbeHeader: abort\r\nAccept-Encoding: $encoding\r\nContent-Type: application/json\r\n" +
                                        "Content-Length: ${historyRequest.length}\r\n\r\n$historyRequest"
                                    socket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                                    socket.outputStream.flush()
                                    val input = socket.inputStream.buffered()
                                    val headers = readResponseHeaders(input)
                                    assertTrue(headers.startsWith("HTTP/1.1 200"), headers)
                                    assertEquals(encoding, headers.lineSequence().firstOrNull {
                                        it.startsWith("Content-Encoding:", ignoreCase = true)
                                    }?.substringAfter(':')?.trim() ?: "identity")
                                    assertTrue(input.read() >= 0, "Expected response data before the reset")
                                    probe.assertWritePending()
                                    // Close the raw socket first to send TCP RST without a TLS close_notify.
                                    tcp.close()
                                }
                            }
                            probe.assertWriteFinished("h1", encoding)
                        }
                    }
                }
            }
        }
    }

    test("A68 captures write timing and encoding for a slow successful response") {
        val probe = HistoryWriteProbe(1024)
        withHistoryWriteServer(probe) { origin, tls ->
            HttpClient.newBuilder().sslContext(tls.clientContext).proxy(ProxySelector.of(null)).build().useHistoryClient { client ->
                val request = HttpRequest.newBuilder(URI("$origin$historyPath"))
                    .header(ProbeHeader, "slow")
                    .header("Accept-Encoding", "deflate")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(historyRequest)).build()
                val result = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
                withTimeout(3.seconds) { probe.slowResponseStarted.await() }
                delay(1_050)
                probe.slowResponseMayProceed.complete(Unit)
                val response = result.get(3, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(200, response.statusCode())
                assertEquals("deflate", response.headers().firstValue("Content-Encoding").orElseThrow())
                val end = withTimeout(3.seconds) { probe.end.await() }
                assertEquals("h2", end.proto)
                assertEquals("deflate", end.enc)
                assertEquals(probe.wireBytes, end.responseBytes)
                assertEquals(BusinessOutcome.Ok, end.outcome)
                assertTrue(checkNotNull(end.respondMs) >= 1_000L)
                assertTrue(checkNotNull(end.writeToMs) >= 0)
            }
        }
    }
}

private suspend fun HttpClient.useHistoryClient(block: suspend (HttpClient) -> Unit) {
    try {
        block(this)
    } finally {
        shutdownNow()
    }
}

private class HistoryWriteProbe(size: Int) {
    private val random = Random(size)
    private val text = buildString(size) {
        repeat(size) { append(('a'.code + random.nextInt(26)).toChar()) }
    }
    val history = AgentHistoryResult.IndexPage(
        historyQuery.atHead, listOf(IndexedAgentCommit(0, StableUserMessage(listOf(ContentItem.InputText(text))))),
    )
    val wireBytes = historyRoute.encodeValue(history).encodeToByteArray().size.toLong()
    val writerJob = CompletableDeferred<ReaderJob>()
    val end = CompletableDeferred<BusinessObservationEvent>()
    val pendingWrite = CompletableDeferred<Unit>()
    val slowResponseStarted = CompletableDeferred<Unit>()
    val slowResponseMayProceed = CompletableDeferred<Unit>()
    val connections = ConcurrentHashMap<String, String>()
    val historyConnection get() = connections.getValue("history")
    val healthyConnection get() = connections.getValue("healthy")

    suspend fun assertWritePending() {
        withTimeout(3.seconds) { pendingWrite.await() }
        assertFalse(writerJob.await().job.isCompleted)
    }

    suspend fun assertWriteFinished(protocol: String, encoding: String) {
        val started = TimeSource.Monotonic.markNow()
        val observation = withTimeout(2.seconds) {
            writerJob.await().job.join()
            end.await()
        }
        assertTrue(writerJob.await().job.isCompleted)
        assertTrue(started.elapsedNow() < 2.seconds)
        assertNotEquals(BusinessErrorCode.DEADLINE_EXCEEDED, observation.code)
        assertEquals(BusinessOutcome.Cancelled, observation.outcome)
        assertEquals(protocol, observation.proto)
        assertEquals(encoding, observation.enc)
        assertEquals(wireBytes, observation.responseBytes)
        assertTrue(checkNotNull(observation.respondMs) < 3_000L)
        assertNotEquals("none", checkNotNull(observation.writeFailure))
    }
}

private fun readResponseHeaders(input: InputStream): String {
    val bytes = java.io.ByteArrayOutputStream()
    var ending = 0
    while (bytes.size() < 16 * 1024) {
        val next = input.read()
        check(next != -1) { "Unexpected EOF in HTTP/1.1 headers" }
        bytes.write(next)
        ending = (ending shl 8) or next
        if (ending == 0x0d0a0d0a) return bytes.toString(Charsets.US_ASCII)
    }
    error("HTTP/1.1 response headers exceeded 16 KiB")
}

private suspend fun withHistoryWriteServer(
    probe: HistoryWriteProbe,
    block: suspend (String, FixtureTls) -> Unit,
) = coroutineScope {
    val temp = Files.createTempDirectory(Files.createDirectories(Path.of("build")), "ktor-aborted-write-")
    try {
        val tls = fixtureTls(temp)
        val keys = loadPemKeyStore(tls.config)
        val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
        val engine = embeddedServer(Jetty, configure = {
            configureCloudJetty()
            sslConnector(keys.keyStore, keys.keyAlias, { keys.keyStorePassword }, { keys.privateKeyPassword }) {
                host = "127.0.0.1"
                port = 0
            }
        }) {
            installCloudCallObservabilityAndCompression()
            sendPipeline.intercept(io.ktor.server.response.ApplicationSendPipeline.Before) {
                if (context.request.headers[ProbeHeader] == "slow") {
                    probe.slowResponseStarted.complete(Unit)
                    probe.slowResponseMayProceed.await()
                }
            }
            routing {
                installCloudBusinessRoutes(
                    authentication = { call ->
                        val request = checkNotNull(call.jettyRequestOrNull())
                        val mode = call.request.headers[ProbeHeader]
                        probe.connections[if (mode == null) "healthy" else "history"] = request.connectionMetaData.id
                        if (mode == "abort") {
                            val response = checkNotNull(call.jettyCallOrNull()).response
                            val field = response.javaClass.getDeclaredField("responseBodyJob").apply { isAccessible = true }
                            @Suppress("UNCHECKED_CAST")
                            val writer = field.get(response) as Lazy<ReaderJob>
                            request.addHttpStreamWrapper { stream -> HoldHistoryWrite(stream, request, writer, probe) }
                        }
                        CloudBusinessIdentity(BusinessCaller.OperatorBearer, null)
                    },
                    subscriptions = subscriptions,
                    commandAdmission = { error("The history fixture is read-only") },
                    access = { error("The history fixture does not use access operations") },
                    observe = { event ->
                        if (event.operation == historyRoute.id && event.stage == BusinessStage.End) probe.end.complete(event)
                    },
                ) {
                    unary(historyRoute) { _, query ->
                        check(query == historyQuery)
                        probe.history
                    }
                    unary(GlobalBusinessRoutes.listProviders) { _, _ -> emptyList() }
                }
            }
        }
        try {
            engine.startSuspend(wait = false)
            block("https://127.0.0.1:${engine.engine.resolvedConnectors().single().port}", tls)
        } finally {
            withContext(NonCancellable) {
                subscriptions.stop()
                engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
            }
        }
    } finally {
        temp.toFile().deleteRecursively()
    }
}

private class HoldHistoryWrite(
    stream: HttpStream,
    private val request: Request,
    private val writer: Lazy<ReaderJob>,
    private val probe: HistoryWriteProbe,
) : HttpStream.Wrapper(stream) {
    override fun send(
        request: MetaData.Request?, response: MetaData.Response?, last: Boolean,
        content: ByteBuffer?, callback: Callback,
    ) {
        if (content == null || !content.hasRemaining()) {
            super.send(request, response, last, content, callback)
            return
        }
        // Send a prefix and leave Jetty's application write outstanding, even if the entire body
        // would normally fit in the client buffers. Jetty fails that callback on a real reset.
        val prefix = content.slice().apply { limit(minOf(16, remaining() - 1).coerceAtLeast(1)) }
        probe.writerJob.complete(writer.value)
        super.send(request, response, false, prefix, object : Callback.Nested(callback) {
            override fun succeeded() {
                if (prefix.hasRemaining()) error("Jetty did not send the response prefix")
                if (this@HoldHistoryWrite.request.connectionMetaData.httpVersion == HttpVersion.HTTP_1_1) {
                    watchHttp1Disconnect()
                }
                probe.pendingWrite.complete(Unit)
            }
        })
    }

    private fun watchHttp1Disconnect() {
        // With the prefix flushed and the remaining write held, HTTP/1.1 has no pending socket I/O.
        // Read the TLS endpoint so the real TCP reset reaches Jetty's outstanding write callback.
        val endpoint = request.connectionMetaData.connection.endPoint
        endpoint.tryFillInterested(object : Callback {
            override fun succeeded() {
                try {
                    if (endpoint.fill(BufferUtil.allocate(1)) < 0) failed(EofException())
                    else endpoint.tryFillInterested(this)
                } catch (failure: java.io.IOException) {
                    failed(failure)
                }
            }

            override fun failed(failure: Throwable) {
                request.fail(failure)
            }
        })
    }
}
