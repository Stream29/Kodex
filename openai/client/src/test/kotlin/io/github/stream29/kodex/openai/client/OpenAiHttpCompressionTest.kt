package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.encodeResponsesBody

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.toByteArray
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val fastCompressionRetry = OpenAiClientRetryConfig(
    maxRetries = 2,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

private val noCompressionRetry = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

private const val SyntheticCompressionToken = "sk-proj-synthetic-compression-token-123456"
private const val SyntheticPrivatePromptDecoy = "private-prompt-decoy-991827"
private const val SyntheticTurnStateDecoy = "turn-state-decoy-secret-441122"

val openAiHttpCompressionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("endpoint normalization canonicalizes host case, default port, and trailing slash while rejecting invalid forms") {
        assertTrue(OpenAiClientConfig().requestCompressionOverrides.isEmpty())

        val canonical = OpenAiCompressionEndpoint.parse("https://chatgpt.com/backend-api/codex")
        assertEquals("https", canonical.scheme)
        assertEquals("chatgpt.com", canonical.host)
        assertEquals(443, canonical.effectivePort)
        assertEquals("/backend-api/codex", canonical.basePath)

        assertEquals(canonical, OpenAiCompressionEndpoint.parse("HTTPS://CHATGPT.COM:443/backend-api/codex/"))
        assertEquals(
            OpenAiCompressionEndpoint.parse("https://example.test"),
            OpenAiCompressionEndpoint.parse("https://EXAMPLE.TEST:443/"),
        )
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com:8443/backend-api/codex"))
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com/Backend-Api/codex"))
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com/v1"))

        val loopbackDefaultPort = OpenAiCompressionEndpoint.parseLoopbackHttpForTest("http://127.0.0.1/v1/")
        assertEquals(
            loopbackDefaultPort,
            OpenAiCompressionEndpoint.parseLoopbackHttpForTest("http://127.0.0.1:80/v1"),
        )
        assertEquals(
            8080,
            OpenAiCompressionEndpoint.parseLoopbackHttpForTest("http://[::1]:8080/v1/").effectivePort,
        )

        val rejectedPublicUrls = listOf(
            "",
            "   ",
            " https://chatgpt.com/backend-api/codex",
            "http://chatgpt.com/backend-api/codex",
            "http://127.0.0.1:8080/v1",
            "ftp://chatgpt.com/backend-api/codex",
            "https://user@chatgpt.com/backend-api/codex",
            "https://user:pass@chatgpt.com/backend-api/codex",
            "https://@chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/codex?a=1",
            "https://chatgpt.com/backend-api/codex?",
            "https://chatgpt.com/backend-api/codex#frag",
            "https://chatgpt.com/backend-api/codex#",
            "https://*.chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/*",
            "https://chatgpt.com/backend-api/./codex",
            "https://chatgpt.com/backend-api/../backend-api/codex",
            "https://chatgpt.com/backend-api//codex",
            "https://chatgpt.com/backend-api/codex//",
            "https://chatgpt.com/backend-api/%2e%2e/codex",
            "https://chatgpt.com/backend-api\\codex",
            "https://chatgpt.com./backend-api/codex",
            "https://chatgpt.com:/backend-api/codex",
            "https://chatgpt.com:0/backend-api/codex",
            "https://chatgpt.com:70000/backend-api/codex",
        )
        for (invalid in rejectedPublicUrls) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $invalid") {
                OpenAiCompressionEndpoint.parse(invalid)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            OpenAiCompressionEndpoint.parseLoopbackHttpForTest("http://example.com/v1")
        }
    }

    test("routing truth table enforces exact Codex match, rejects spoofed suffixes and non-default ports/paths, and honors precedence") {
        val availableZstd = ProcessOpenAiZstdSupport
        val unavailableZstd = unavailableZstdSupport()

        fun decide(
            rawBaseUrl: String,
            target: ProviderTarget = ProviderTarget(rawBaseUrl, SyntheticCompressionToken, "acct_1"),
            overrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression> = emptyMap(),
            rejected: Set<OpenAiCompressionEndpoint> = emptySet(),
            zstd: OpenAiZstdSupport = availableZstd,
        ): CompressionPolicyDecision = selectResponsesRequestCompression(
            target = target,
            overrides = overrides,
            rejectedEndpoints = rejected,
            zstdSupport = zstd,
        )

        // Built-in default: exact Codex endpoint with a non-blank chatGptAccountId
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null),
            decide("https://CHATGPT.COM:443/backend-api/codex/"),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null),
            decide(
                "https://chatgpt.com/backend-api/codex",
                target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, chatGptAccountId = "acct_1"),
            ),
        )

        // Missing subscription evidence -> identity
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
            decide("https://chatgpt.com/backend-api/codex", target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken)),
        )
        for (missingAccount in listOf(null, "", "   ")) {
            assertEquals(
                CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
                decide(
                    "https://chatgpt.com/backend-api/codex",
                    target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, chatGptAccountId = missingAccount),
                ),
            )
        }

        // Spoofed suffix domains, non-default ports/paths/schemes, standard /v1, code4ai -> identity
        val nonMatchingUrls = listOf(
            "https://evil-chatgpt.com/backend-api/codex",
            "https://sub.chatgpt.com/backend-api/codex",
            "https://chatgpt.com.evil.test/backend-api/codex",
            "https://chatgpt.com:8443/backend-api/codex",
            "https://chatgpt.com/v1",
            "https://chatgpt.com/backend-api/codex/extra",
            "https://chatgpt.com/Backend-Api/codex",
            "http://chatgpt.com/backend-api/codex",
            "https://api.openai.com/v1",
            "https://code4ai.top/v1",
            "https://chatgpt.com/backend-api/codex?query=1",
        )
        for (url in nonMatchingUrls) {
            assertEquals(
                CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
                decide(
                    url,
                    target = ProviderTarget(url, SyntheticCompressionToken, chatGptAccountId = "acct_1"),
                ),
                "Expected identity for $url",
            )
        }

        // Explicit overrides take precedence over built-in default
        val relayEndpoint = OpenAiCompressionEndpoint.parse("https://code4ai.top/v1")
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null),
            decide("https://CODE4AI.TOP:443/v1/", overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip)),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
            decide(
                "https://chatgpt.com/backend-api/codex",
                overrides = mapOf(DefaultCodexResponsesEndpoint to OpenAiRequestCompression.Identity),
            ),
        )

        // Unavailable zstd downgrades both override and built-in default to identity with reason
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.ZstdUnavailable),
            decide("https://chatgpt.com/backend-api/codex", zstd = unavailableZstd),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.ZstdUnavailable),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Zstd),
                zstd = unavailableZstd,
            ),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip),
                zstd = unavailableZstd,
            ),
        )

        // Rejection record takes highest precedence over explicit override and built-in default
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.EndpointRejected),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip),
                rejected = setOf(relayEndpoint),
            ),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.EndpointRejected),
            decide(
                "https://chatgpt.com/backend-api/codex",
                rejected = setOf(DefaultCodexResponsesEndpoint),
            ),
        )
    }

    test("process-level zstd probe caches native load failures once without sensitive text and never swallows cancellation or OOM") {
        val linkProbes = AtomicInteger(0)
        val linkWarnings = CopyOnWriteArrayList<String>()
        val linkFailureSupport = ProbedOpenAiZstdSupport(
            probeNative = {
                linkProbes.incrementAndGet()
                throw UnsatisfiedLinkError("/Users/secret-user/tmp/noexec/libzstd-jni.so: Permission denied")
            },
            onUnavailable = { reason -> linkWarnings += reason },
        )
        assertFalse(linkFailureSupport.isAvailable())
        assertFalse(linkFailureSupport.isAvailable())
        assertEquals(1, linkProbes.get())
        assertEquals(1, linkWarnings.size)
        assertFalse(linkWarnings.single().contains("secret-user"))
        assertFalse(linkWarnings.single().contains("/Users"))
        assertEquals("UnsatisfiedLinkError", linkWarnings.single())

        val initProbes = AtomicInteger(0)
        val initWarnings = CopyOnWriteArrayList<String>()
        val initFailureSupport = ProbedOpenAiZstdSupport(
            probeNative = {
                initProbes.incrementAndGet()
                throw ExceptionInInitializerError(IOException("/tmp/noexec/secret-path"))
            },
            onUnavailable = { reason -> initWarnings += reason },
        )
        assertFalse(initFailureSupport.isAvailable())
        assertFalse(initFailureSupport.isAvailable())
        assertEquals(1, initProbes.get())
        assertEquals(1, initWarnings.size)
        assertEquals("ExceptionInInitializerError: IOException", initWarnings.single())
        assertFalse(initWarnings.single().contains("secret-path"))

        val cancellationSupport = ProbedOpenAiZstdSupport(
            probeNative = { throw CancellationException("cancelled") },
            onUnavailable = { error("Cancellation must not be treated as native load failure") },
        )
        assertFailsWith<CancellationException> { cancellationSupport.isAvailable() }

        val oomSupport = ProbedOpenAiZstdSupport(
            probeNative = { throw OutOfMemoryError("synthetic oom") },
            onUnavailable = { error("OOM must not be treated as native load failure") },
        )
        assertFailsWith<OutOfMemoryError> { oomSupport.isAvailable() }

        val otherErrorSupport = ProbedOpenAiZstdSupport(
            probeNative = { throw IllegalStateException("unexpected bug") },
            onUnavailable = { error("Arbitrary errors must not be swallowed") },
        )
        assertFailsWith<IllegalStateException> { otherErrorSupport.isAvailable() }
    }

    test("small payloads fall back to identity, compressible payloads encode once, and duplicate or conflicting Content-Encoding fails before send") {
        val tinyBytes = """{"model":"m"}""".encodeToByteArray()
        val endpoint = OpenAiCompressionEndpoint.parse("https://chatgpt.com/backend-api/codex")
        for (compression in listOf(OpenAiRequestCompression.Gzip, OpenAiRequestCompression.Zstd)) {
            val prepared = prepareResponsesRequestBodyBytes(
                rawBytes = tinyBytes,
                target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, "acct_1"),
                overrides = mapOf(endpoint to compression),
                rejectedEndpoints = emptySet(),
                zstdSupport = ProcessOpenAiZstdSupport,
            )
            assertEquals(OpenAiRequestCompression.Identity, prepared.sentCompression)
            assertEquals(OpenAiCompressionDowngradeReason.NotSmaller, prepared.downgradeReason)
            assertContentEquals(prepared.rawBytes, prepared.wireBytes)
        }

        val largeRequest = compressibleRequest("snapshot")
        val rawBytes = largeRequest.encodeResponsesBody(null)
        for (compression in listOf(OpenAiRequestCompression.Gzip, OpenAiRequestCompression.Zstd)) {
            val prepared = prepareResponsesRequestBodyBytes(
                rawBytes = rawBytes,
                target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, "acct_1"),
                overrides = mapOf(endpoint to compression),
                rejectedEndpoints = emptySet(),
                zstdSupport = ProcessOpenAiZstdSupport,
            )
            assertEquals(compression, prepared.sentCompression)
            assertNull(prepared.downgradeReason)
            assertTrue(prepared.encodedByteCount < prepared.rawByteCount)
            assertContentEquals(prepared.rawBytes, decompressWireBody(prepared.wireBytes, compression.headerValue))

            // Anti-re-encode guard
            val doubleBuilder = HttpRequestBuilder()
            doubleBuilder.applyPreparedResponsesRequestBody(prepared, zstdAvailable = true)
            assertFailsWith<IllegalStateException> {
                doubleBuilder.applyPreparedResponsesRequestBody(prepared, zstdAvailable = true)
            }
        }

        // Pre-existing Content-Encoding in any case or repeated values fails before sending
        val preparedIdentity = prepareResponsesRequestBodyBytes(
            rawBytes = rawBytes,
            target = ProviderTarget("https://code4ai.top/v1", SyntheticCompressionToken, "acct_1"),
            overrides = emptyMap(),
            rejectedEndpoints = emptySet(),
            zstdSupport = ProcessOpenAiZstdSupport,
        )
        val preparedZstd = prepareResponsesRequestBodyBytes(
            rawBytes = rawBytes,
            target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, "acct_1"),
            overrides = emptyMap(),
            rejectedEndpoints = emptySet(),
            zstdSupport = ProcessOpenAiZstdSupport,
        )
        for (prepared in listOf(preparedIdentity, preparedZstd)) {
            for (headerName in listOf("Content-Encoding", "content-encoding", "CONTENT-ENCODING")) {
                val builder = HttpRequestBuilder().apply {
                    headers.append(headerName, "gzip")
                    headers.append(headerName, "br")
                }
                assertFailsWith<IllegalStateException> {
                    builder.applyPreparedResponsesRequestBody(prepared, zstdAvailable = true)
                }
            }
        }

        // Conflicting defaultRequest Content-Encoding header is rejected before touching the wire
        val serverHits = AtomicInteger(0)
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    serverHits.incrementAndGet()
                    call.receiveChannel().toByteArray()
                    call.respondText(openAiSseCompletedFrame(), ContentType.Text.EventStream)
                }
            }
        }
        try {
            server.startSuspend()
            val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            createOpenAiOkHttpClient(
                config = OpenAiClientConfig(baseUrl = baseUrl, retry = noCompressionRetry),
                extraConfig = {
                    defaultRequest {
                        headers["content-encoding"] = "gzip"
                    }
                },
            ).use { httpClient ->
                for (prepared in listOf(preparedIdentity, preparedZstd)) {
                    val failure = assertFailsWith<OpenAiStreamException> {
                        httpClient.streamResponseEvents(10_000, noCompressionRetry) {
                            url("$baseUrl/responses")
                            applyPreparedResponsesRequestBody(prepared, zstdAvailable = true)
                        }.toList()
                    }
                    assertTrue(failure.cause is IllegalStateException)
                }
            }
            assertEquals(0, serverHits.get())
        } finally {
            withContext(NonCancellable) { server.stopSuspend() }
        }
    }

    test("LazyDecompressingSource never opens decoder if closed before first read and closes both raw and decoder after read") {
        val rawClosedBefore = AtomicBoolean(false)
        val openedBefore = AtomicBoolean(false)
        val rawSourceBefore = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = -1L
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                rawClosedBefore.set(true)
            }
        }.buffer()
        val lazyBefore = LazyDecompressingSource(
            rawSource = rawSourceBefore,
            encodingName = OpenAiHttpEncoding.Gzip,
            httpStatus = 200,
            requestId = null,
            oaiRequestId = null,
            cfRay = null,
            openStream = { input ->
                openedBefore.set(true)
                GZIPInputStream(input)
            },
        )
        lazyBefore.close()
        assertFalse(openedBefore.get())
        assertTrue(rawClosedBefore.get())

        val rawClosedAfter = AtomicBoolean(false)
        val decoderClosedAfter = AtomicBoolean(false)
        val payload = gzipCompressForTest("hello streaming world".encodeToByteArray())
        val backing = ByteArrayInputStream(payload)
        val rawSourceAfter = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val buf = ByteArray(byteCount.coerceAtMost(256).toInt())
                val n = backing.read(buf)
                if (n < 0) return -1L
                sink.write(buf, 0, n)
                return n.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                rawClosedAfter.set(true)
            }
        }.buffer()
        val lazyAfter = LazyDecompressingSource(
            rawSource = rawSourceAfter,
            encodingName = OpenAiHttpEncoding.Gzip,
            httpStatus = 200,
            requestId = null,
            oaiRequestId = null,
            cfRay = null,
            openStream = { input ->
                object : GZIPInputStream(input) {
                    override fun close() {
                        decoderClosedAfter.set(true)
                        super.close()
                    }
                }
            },
        )
        val out = Buffer()
        assertTrue(lazyAfter.read(out, 64) > 0)
        lazyAfter.close()
        assertTrue(rawClosedAfter.get())
        assertTrue(decoderClosedAfter.get())
    }

    test("ordinary Responses and remote compaction v2 send independently verifiable zstd/gzip JSON bodies, headers, and telemetry without leaking secrets or affecting non-Responses calls") {
        val captured = CopyOnWriteArrayList<CapturedWireRequest>()
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    val req = captureWireRequest(call, raw)
                    captured += req
                    call.response.header("x-oai-request-id", "oai_req_${captured.size}")
                    call.response.header("x-codex-turn-state", SyntheticTurnStateDecoy)
                    val isCompaction = req.betaFeatures == "remote_compaction_v2"
                    val sse = buildString {
                        if (isCompaction) append(openAiSseCompactionDoneFrame("enc_wire_ok"))
                        append(openAiSseCompletedFrame("resp_wire_${captured.size}"))
                    }
                    call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Zstd)
                    call.respondBytes(
                        bytes = zstdCompressForTest(sse.encodeToByteArray()),
                        contentType = ContentType.Text.EventStream,
                        status = HttpStatusCode.OK,
                    )
                }
                get("/models") {
                    captured += captureWireRequest(call, ByteArray(0))
                    call.respondText("""{"models":[]}""", ContentType.Application.Json)
                }
                post("/images/generations") {
                    val raw = call.receiveChannel().toByteArray()
                    captured += captureWireRequest(call, raw)
                    call.respondText("""{"created":1,"data":[{"b64_json":"Z2Vu"}]}""", ContentType.Application.Json)
                }
            }
        }
        try {
            server.startSuspend()
            val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(baseUrl)
            for (compression in listOf(OpenAiRequestCompression.Zstd, OpenAiRequestCompression.Gzip)) {
                captured.clear()
                val observer = CompressionRecordingTransportObserver()
                val mutableOverrides = mutableMapOf(endpoint to compression)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noCompressionRetry,
                        requestCompressionOverrides = mutableOverrides,
                    ),
                    transportObserver = observer,
                ).use { client ->
                    // Mutating the caller's map after client creation must not affect the client's snapshot.
                    mutableOverrides[endpoint] = OpenAiRequestCompression.Identity
                    var headersSeen: OpenAiResponseHeaders? = null
                    val ordinaryEvents = withTimeout(15_000) {
                        client.createResponse(
                            model = OpenAiModelId("gpt-5.4"),
                            input = listOf(
                                ResponseItem.Message(
                                    role = MessageRole.User,
                                    content = listOf(ContentItem.InputText(compressibleText("ordinary-$SyntheticPrivatePromptDecoy"))),
                                ),
                            ),
                            serviceTier = ServiceTier.Ultrafast,
                            installationId = "inst-1",
                            threadId = "thread-1",
                            windowId = "thread-1:0",
                            turnState = SyntheticTurnStateDecoy,
                            onResponseHeaders = { headersSeen = it },
                            target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_ok"),
                        ).toList()
                    }
                    assertIs<ResponsesStreamEvent.Completed>(ordinaryEvents.single())
                    assertEquals(SyntheticTurnStateDecoy, headersSeen?.turnState)
                    assertEquals("oai_req_1", headersSeen?.requestId)

                    val ordinaryWire = captured[0]
                    assertEquals("/responses", ordinaryWire.path)
                    assertFalse(ordinaryWire.hasInternalMarker)
                    assertEquals(compression.headerValue, ordinaryWire.contentEncoding)
                    assertEquals("zstd, gzip", ordinaryWire.acceptEncoding)
                    assertTrue(ordinaryWire.contentType?.startsWith("application/json") == true)
                    assertEquals(ordinaryWire.rawBody.size.toString(), ordinaryWire.contentLength)
                    assertEquals("Bearer $SyntheticCompressionToken", ordinaryWire.authorization)
                    assertEquals(SyntheticTurnStateDecoy, ordinaryWire.turnState)
                    assertEquals("thread-1:0", ordinaryWire.windowId)
                    assertEquals("model=gpt-5.4;tier=ultrafast", ordinaryWire.routingHint)
                    val ordinaryDecoded = decompressWireBody(ordinaryWire.rawBody, ordinaryWire.contentEncoding)
                    assertTrue(ordinaryWire.rawBody.size < ordinaryDecoded.size)
                    val parsedOrdinary = OpenAiJsonCodec.decodeFromString(
                        ResponsesApiRequest.serializer(),
                        ordinaryDecoded.decodeToString(),
                    )
                    assertEquals(OpenAiModelId("gpt-5.4"), parsedOrdinary.model)
                    assertEquals(ServiceTier.Ultrafast, parsedOrdinary.serviceTier)

                    // Remote compaction v2
                    val compactionRequest = compressibleRequest("compaction-$SyntheticPrivatePromptDecoy").copy(
                        serviceTier = ServiceTier.Ultrafast,
                    )
                    val compacted = withTimeout(15_000) {
                        client.createRemoteCompactionV2Response(compactionRequest, target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_ok"))
                    }
                    assertEquals("enc_wire_ok", compacted.compactionOutput.encryptedContent)
                    val v2Wire = captured[1]
                    assertEquals("/responses", v2Wire.path)
                    assertFalse(v2Wire.hasInternalMarker)
                    assertEquals(compression.headerValue, v2Wire.contentEncoding)
                    assertEquals("zstd, gzip", v2Wire.acceptEncoding)
                    assertEquals("remote_compaction_v2", v2Wire.betaFeatures)
                    assertTrue(v2Wire.contentType?.startsWith("application/json") == true)
                    assertEquals(v2Wire.rawBody.size.toString(), v2Wire.contentLength)
                    val v2Decoded = decompressWireBody(v2Wire.rawBody, v2Wire.contentEncoding)
                    assertTrue(v2Wire.rawBody.size < v2Decoded.size)
                    val parsedV2 = OpenAiJsonCodec.decodeFromString(
                        ResponsesApiRequest.serializer(),
                        v2Decoded.decodeToString(),
                    )
                    assertEquals(compactionRequest.model, parsedV2.model)

                    // Non-Responses endpoints must not be compressed or carry internal marker
                    assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog(ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_ok")))
                    assertIs<OpenAiResult.Success<*>>(
                        client.generateImage(ImageGenerationRequest("draw", OpenAiModelId("gpt-image-1")), target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_ok")),
                    )
                    val modelsWire = captured[2]
                    val imageWire = captured[3]
                    assertEquals("/models", modelsWire.path)
                    assertEquals("/images/generations", imageWire.path)
                    assertNull(modelsWire.contentEncoding)
                    assertFalse(modelsWire.hasInternalMarker)
                    assertNull(imageWire.contentEncoding)
                    assertFalse(imageWire.hasInternalMarker)

                    // Attempt telemetry assertions & zero secret/content leakage
                    assertEquals(2, observer.attempts.size)
                    val ordinaryAttempt = observer.attempts[0]
                    assertEquals(OpenAiCallOutcome.Success, ordinaryAttempt.outcome)
                    assertEquals(ordinaryDecoded.size.toLong(), ordinaryAttempt.requestRawBytes)
                    assertEquals(ordinaryWire.rawBody.size.toLong(), ordinaryAttempt.requestEncodedBytes)
                    assertEquals(compression.wireName, ordinaryAttempt.requestEncoding)
                    assertEquals(OpenAiHttpEncoding.Zstd, ordinaryAttempt.responseEncoding)
                    assertNull(ordinaryAttempt.compressionDowngradeReason)

                    val v2Attempt = observer.attempts[1]
                    assertEquals(OpenAiCallOutcome.Success, v2Attempt.outcome)
                    assertEquals(v2Decoded.size.toLong(), v2Attempt.requestRawBytes)
                    assertEquals(v2Wire.rawBody.size.toLong(), v2Attempt.requestEncodedBytes)
                    assertEquals(compression.wireName, v2Attempt.requestEncoding)
                    assertEquals(OpenAiHttpEncoding.Zstd, v2Attempt.responseEncoding)
                    assertNull(v2Attempt.compressionDowngradeReason)

                    for (attempt in observer.attempts) {
                        val rendered = attempt.toString()
                        assertFalse(rendered.contains(SyntheticCompressionToken))
                        assertFalse(rendered.contains(SyntheticPrivatePromptDecoy))
                        assertFalse(rendered.contains(SyntheticTurnStateDecoy))
                        assertFalse(rendered.contains("127.0.0.1"))
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { server.stopSuspend() }
        }
    }

    test("429/5xx HTTP retries and v2 outer transport retries replay identical compressed bytes with isolated per-attempt telemetry") {
        val ordinaryPayloads = CopyOnWriteArrayList<ByteArray>()
        val v2Payloads = CopyOnWriteArrayList<ByteArray>()
        val mode = AtomicInteger(0) // 0 = ordinary, 1 = v2
        val attemptCounter = AtomicInteger(0)

        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    val hit = attemptCounter.incrementAndGet()
                    call.response.header("x-request-id", "req_retry_$hit")
                    if (mode.get() == 0) {
                        ordinaryPayloads += raw
                        when (hit) {
                            1 -> {
                                call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Gzip)
                                call.respondBytes(
                                    bytes = gzipCompressForTest("""{"error":{"code":"rate_limit_exceeded","message":"slow down"}}""".encodeToByteArray()),
                                    contentType = ContentType.Application.Json,
                                    status = HttpStatusCode.TooManyRequests,
                                )
                            }
                            2 -> {
                                call.respondText(
                                    """{"error":{"code":"server_error","message":"transient"}}""",
                                    ContentType.Application.Json,
                                    HttpStatusCode.ServiceUnavailable,
                                )
                            }
                            else -> {
                                call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Zstd)
                                call.respondBytes(
                                    bytes = zstdCompressForTest(openAiSseCompletedFrame("resp_retry_ok").encodeToByteArray()),
                                    contentType = ContentType.Text.EventStream,
                                    status = HttpStatusCode.OK,
                                )
                            }
                        }
                    } else {
                        v2Payloads += raw
                        when (hit) {
                            1 -> {
                                // HTTP 503 retried inside HttpRequestRetry
                                call.respondText(
                                    """{"error":{"code":"server_error","message":"v2 transient"}}""",
                                    ContentType.Application.Json,
                                    HttpStatusCode.ServiceUnavailable,
                                )
                            }
                            2 -> {
                                // 200 stream ends without response.completed -> retried by outer retryOpenAiStreamingTransportWithBudget
                                call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Gzip)
                                call.respondBytes(
                                    bytes = gzipCompressForTest(openAiSseDeltaFrame("partial").encodeToByteArray()),
                                    contentType = ContentType.Text.EventStream,
                                    status = HttpStatusCode.OK,
                                )
                            }
                            else -> {
                                val sse = openAiSseCompactionDoneFrame("enc_retry_ok") + openAiSseCompletedFrame("resp_v2_retry_ok")
                                call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Zstd)
                                call.respondBytes(
                                    bytes = zstdCompressForTest(sse.encodeToByteArray()),
                                    contentType = ContentType.Text.EventStream,
                                    status = HttpStatusCode.OK,
                                )
                            }
                        }
                    }
                }
            }
        }
        try {
            server.startSuspend()
            val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(baseUrl)
            val observer = CompressionRecordingTransportObserver()
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = fastCompressionRetry,
                    remoteCompactionMaxRetries = 3,
                    requestCompressionOverrides = mapOf(endpoint to OpenAiRequestCompression.Zstd),
                ),
                transportObserver = observer,
            ).use { client ->
                val events = withTimeout(15_000) {
                    client.createResponse(
                        model = OpenAiModelId("gpt-5.4"),
                        input = listOf(
                            ResponseItem.Message(
                                role = MessageRole.User,
                                content = listOf(ContentItem.InputText(compressibleText("retry-ordinary"))),
                            ),
                        ),
                        target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_retry"),
                    ).toList()
                }
                assertIs<ResponsesStreamEvent.Completed>(events.single())
                assertEquals(3, ordinaryPayloads.size)
                assertContentEquals(ordinaryPayloads[0], ordinaryPayloads[1])
                assertContentEquals(ordinaryPayloads[0], ordinaryPayloads[2])

                assertEquals(3, observer.attempts.size)
                assertEquals(429, observer.attempts[0].status)
                assertEquals(OpenAiHttpEncoding.Gzip, observer.attempts[0].responseEncoding)
                assertEquals("req_retry_1", observer.attempts[0].requestId)
                assertEquals(503, observer.attempts[1].status)
                assertEquals(OpenAiHttpEncoding.Identity, observer.attempts[1].responseEncoding)
                assertEquals("req_retry_2", observer.attempts[1].requestId)
                assertEquals(200, observer.attempts[2].status)
                assertEquals(OpenAiHttpEncoding.Zstd, observer.attempts[2].responseEncoding)
                assertEquals("req_retry_3", observer.attempts[2].requestId)

                // Now test v2 snapshot reuse across both HTTP retry and outer compaction budget retry
                observer.attempts.clear()
                mode.set(1)
                attemptCounter.set(0)
                val v2 = withTimeout(15_000) {
                    client.createRemoteCompactionV2Response(compressibleRequest("retry-v2"), target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_retry"))
                }
                assertEquals("enc_retry_ok", v2.compactionOutput.encryptedContent)
                assertEquals(3, v2Payloads.size)
                assertContentEquals(v2Payloads[0], v2Payloads[1])
                assertContentEquals(v2Payloads[0], v2Payloads[2])
                assertEquals(3, observer.attempts.size)
                assertEquals(OpenAiHttpEncoding.Identity, observer.attempts[0].responseEncoding)
                assertEquals(OpenAiHttpEncoding.Gzip, observer.attempts[1].responseEncoding)
                assertEquals(OpenAiHttpEncoding.Zstd, observer.attempts[2].responseEncoding)
            }
        } finally {
            withContext(NonCancellable) { server.stopSuspend() }
        }
    }

    test("415 and structured 400 unsupported_content_encoding fail once without blind retry, downgrade next call only for that endpoint, and ignore non-qualifying errors") {
        val primaryHits = CopyOnWriteArrayList<CapturedWireRequest>()
        val secondaryHits = CopyOnWriteArrayList<CapturedWireRequest>()
        val primaryBehavior = AtomicInteger(0)
        // 0 = 415, 1 = 200 ok, 2 = structured 400 unsupported_content_encoding (gzip body),
        // 3 = 400 message-only (must NOT downgrade), 4 = 400 plain-text (must NOT downgrade),
        // 5 = 500 server error (must NOT downgrade)

        val primaryServer = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    primaryHits += captureWireRequest(call, raw)
                    when (primaryBehavior.get()) {
                        0 -> call.respondText(
                            """{"error":{"code":"unsupported_media_type","message":"no zstd"}}""",
                            ContentType.Application.Json,
                            HttpStatusCode.UnsupportedMediaType,
                        )
                        1 -> {
                            val isCompaction = call.request.headers["x-codex-beta-features"] == "remote_compaction_v2"
                            val body = if (isCompaction) {
                                openAiSseCompactionDoneFrame("enc_downgraded") + openAiSseCompletedFrame("resp_after_downgrade")
                            } else {
                                openAiSseCompletedFrame("resp_after_downgrade")
                            }
                            call.respondText(body, ContentType.Text.EventStream)
                        }
                        2 -> {
                            call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Gzip)
                            call.respondBytes(
                                bytes = gzipCompressForTest(
                                    """{"error":{"code":"unsupported_content_encoding","message":"rejected"}}""".encodeToByteArray(),
                                ),
                                contentType = ContentType.Application.Json,
                                status = HttpStatusCode.BadRequest,
                            )
                        }
                        3 -> call.respondText(
                            """{"error":{"code":"invalid_request_error","message":"unsupported_content_encoding"}}""",
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest,
                        )
                        4 -> call.respondText(
                            "unsupported_content_encoding",
                            ContentType.Text.Plain,
                            HttpStatusCode.BadRequest,
                        )
                        else -> call.respondText(
                            """{"error":{"code":"server_error","message":"boom"}}""",
                            ContentType.Application.Json,
                            HttpStatusCode.InternalServerError,
                        )
                    }
                }
            }
        }
        val secondaryServer = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    secondaryHits += captureWireRequest(call, raw)
                    call.respondText(openAiSseCompletedFrame("resp_secondary"), ContentType.Text.EventStream)
                }
            }
        }
        try {
            primaryServer.startSuspend()
            secondaryServer.startSuspend()
            val primaryUrl = "http://127.0.0.1:${primaryServer.engine.resolvedConnectors().single().port}"
            val secondaryUrl = "http://127.0.0.1:${secondaryServer.engine.resolvedConnectors().single().port}"
            val primaryEndpoint = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(primaryUrl)
            val secondaryEndpoint = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(secondaryUrl)
            val secondaryTarget = ProviderTarget(secondaryUrl, SyntheticCompressionToken)

            // Part 1: 415 triggers single-POST failure -> next call sends identity; secondary endpoint unaffected
            val observer415 = CompressionRecordingTransportObserver()
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = primaryUrl,
                    retry = fastCompressionRetry,
                    requestCompressionOverrides = mapOf(
                        primaryEndpoint to OpenAiRequestCompression.Zstd,
                        secondaryEndpoint to OpenAiRequestCompression.Zstd,
                    ),
                ),
                transportObserver = observer415,
            ).use { client ->
                val coldFlow = client.createResponse(
                    model = OpenAiModelId("gpt-5.4"),
                    input = listOf(
                        ResponseItem.Message(
                            role = MessageRole.User,
                            content = listOf(ContentItem.InputText(compressibleText("415-test"))),
                        ),
                    ),
                    target = ProviderTarget(primaryUrl, SyntheticCompressionToken, "acct_415"),
                )
                primaryBehavior.set(0)
                val failure = assertFailsWith<OpenAiHttpStreamException> { coldFlow.toList() }
                assertEquals(415, failure.status)
                assertEquals(1, primaryHits.size)
                assertEquals(OpenAiHttpEncoding.Zstd, primaryHits[0].contentEncoding)
                assertEquals(OpenAiCompressionDowngradeReason.Http415, observer415.attempts.last().compressionDowngradeReason)

                // Identity 415 does NOT recurse or retry
                val second415 = assertFailsWith<OpenAiHttpStreamException> { coldFlow.toList() }
                assertEquals(415, second415.status)
                assertEquals(2, primaryHits.size)
                assertNull(primaryHits[1].contentEncoding)
                assertEquals(OpenAiCompressionDowngradeReason.EndpointRejected, observer415.attempts.last().compressionDowngradeReason)

                // Subsequent independent call (and v2) automatically sends identity and succeeds
                primaryBehavior.set(1)
                val recovered = client.createRemoteCompactionV2Response(compressibleRequest("415-v2-recover"), target = ProviderTarget(primaryUrl, SyntheticCompressionToken, "acct_415"))
                assertEquals("enc_downgraded", recovered.compactionOutput.encryptedContent)
                assertEquals(3, primaryHits.size)
                assertNull(primaryHits[2].contentEncoding)
                assertEquals(OpenAiHttpEncoding.Identity, observer415.attempts.last().requestEncoding)
                assertEquals(OpenAiCompressionDowngradeReason.EndpointRejected, observer415.attempts.last().compressionDowngradeReason)

                // Secondary endpoint on the SAME client is unaffected and still compresses
                val secondaryEvents = client.createResponse(
                    model = OpenAiModelId("gpt-5.4"),
                    input = listOf(
                        ResponseItem.Message(
                            role = MessageRole.User,
                            content = listOf(ContentItem.InputText(compressibleText("secondary-ok"))),
                        ),
                    ),
                    target = secondaryTarget,
                ).toList()
                assertIs<ResponsesStreamEvent.Completed>(secondaryEvents.single())
                assertEquals(1, secondaryHits.size)
                assertEquals(OpenAiHttpEncoding.Zstd, secondaryHits[0].contentEncoding)
            }

            // Part 2: structured 400 unsupported_content_encoding downgrades on a fresh client; message-only/plain/500 do NOT
            primaryHits.clear()
            val observer400 = CompressionRecordingTransportObserver()
            val thresholdZstdSupport = object : OpenAiZstdSupport {
                override fun isAvailable(): Boolean = ProcessOpenAiZstdSupport.isAvailable()
                override fun compress(bytes: ByteArray, level: Int): ByteArray =
                    if (bytes.size < 512) bytes + byteArrayOf(0) else ProcessOpenAiZstdSupport.compress(bytes, level)
                override fun openDecompressingStream(input: InputStream): InputStream =
                    ProcessOpenAiZstdSupport.openDecompressingStream(input)
            }
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = primaryUrl,
                    retry = noCompressionRetry,
                    requestCompressionOverrides = mapOf(primaryEndpoint to OpenAiRequestCompression.Zstd),
                ),
                transportObserver = observer400,
                zstdSupport = thresholdZstdSupport,
            ).use { client ->
                // Non-qualifying 400 (message-only), plain-text 400, and 500 must NOT disable compression
                for (behavior in listOf(3, 4, 5)) {
                    primaryBehavior.set(behavior)
                    assertFailsWith<OpenAiHttpStreamException> {
                        client.createRemoteCompactionV2Response(compressibleRequest("neg-$behavior"), target = ProviderTarget(primaryUrl, SyntheticCompressionToken, "acct_400"))
                    }
                    assertEquals(OpenAiHttpEncoding.Zstd, primaryHits.last().contentEncoding)
                    assertNull(observer400.attempts.last().compressionDowngradeReason)
                }

                // Small payload (fell back to identity via not_smaller) receiving 415 must NOT disable compression for large payloads
                primaryBehavior.set(0)
                assertFailsWith<OpenAiHttpStreamException> {
                    client.createRemoteCompactionV2Response(
                        ResponsesApiRequest(model = OpenAiModelId("m"), input = emptyList()),
                        target = ProviderTarget(primaryUrl, SyntheticCompressionToken, "acct_400"),
                    )
                }
                assertNull(primaryHits.last().contentEncoding)
                assertEquals(OpenAiCompressionDowngradeReason.NotSmaller, observer400.attempts.last().compressionDowngradeReason)

                // Structured 400 with error.code == "unsupported_content_encoding" disables compression on next call
                primaryBehavior.set(2)
                val hitsBefore = primaryHits.size
                val structured400 = assertFailsWith<OpenAiHttpStreamException> {
                    client.createRemoteCompactionV2Response(compressibleRequest("structured-400"), target = ProviderTarget(primaryUrl, SyntheticCompressionToken, "acct_400"))
                }
                assertEquals(400, structured400.status)
                assertEquals(UnsupportedContentEncodingErrorCode, structured400.failureDiagnostic?.errorCode)
                assertEquals(hitsBefore + 1, primaryHits.size)
                assertEquals(OpenAiHttpEncoding.Zstd, primaryHits.last().contentEncoding)
                assertEquals(
                    OpenAiCompressionDowngradeReason.UnsupportedContentEncoding,
                    observer400.attempts.last().compressionDowngradeReason,
                )

                // Next call sends identity
                primaryBehavior.set(1)
                val ok = client.createRemoteCompactionV2Response(compressibleRequest("after-structured-400"), target = ProviderTarget(primaryUrl, SyntheticCompressionToken, "acct_400"))
                assertEquals("enc_downgraded", ok.compactionOutput.encryptedContent)
                assertNull(primaryHits.last().contentEncoding)
                assertEquals(OpenAiHttpEncoding.Identity, observer400.attempts.last().requestEncoding)
                assertEquals(OpenAiCompressionDowngradeReason.EndpointRejected, observer400.attempts.last().compressionDowngradeReason)
            }
        } finally {
            withContext(NonCancellable) {
                primaryServer.stopSuspend()
                secondaryServer.stopSuspend()
            }
        }
    }

    test("concurrent calls to different endpoints on one client keep request/response encodings and attempt telemetry isolated") {
        val serverA = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    assertEquals(OpenAiHttpEncoding.Gzip, call.request.headers[HttpHeaders.ContentEncoding])
                    val decoded = decompressWireBody(raw, OpenAiHttpEncoding.Gzip).decodeToString()
                    assertTrue(decoded.contains("concurrent-A"))
                    delay(40)
                    call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Gzip)
                    call.respondBytes(
                        bytes = gzipCompressForTest(openAiSseCompletedFrame("resp_A").encodeToByteArray()),
                        contentType = ContentType.Text.EventStream,
                        status = HttpStatusCode.OK,
                    )
                }
            }
        }
        val serverB = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    assertEquals(OpenAiHttpEncoding.Zstd, call.request.headers[HttpHeaders.ContentEncoding])
                    val decoded = decompressWireBody(raw, OpenAiHttpEncoding.Zstd).decodeToString()
                    assertTrue(decoded.contains("concurrent-B"))
                    delay(20)
                    call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Zstd)
                    call.respondBytes(
                        bytes = zstdCompressForTest(openAiSseCompletedFrame("resp_B").encodeToByteArray()),
                        contentType = ContentType.Text.EventStream,
                        status = HttpStatusCode.OK,
                    )
                }
            }
        }
        try {
            serverA.startSuspend()
            serverB.startSuspend()
            val urlA = "http://127.0.0.1:${serverA.engine.resolvedConnectors().single().port}"
            val urlB = "http://127.0.0.1:${serverB.engine.resolvedConnectors().single().port}"
            val epA = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(urlA)
            val epB = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(urlB)
            val observer = CompressionRecordingTransportObserver()

            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = urlA,
                    retry = noCompressionRetry,
                    requestCompressionOverrides = mapOf(
                        epA to OpenAiRequestCompression.Gzip,
                        epB to OpenAiRequestCompression.Zstd,
                    ),
                ),
                transportObserver = observer,
            ).use { client ->
                coroutineScope {
                    val jobs = listOf(
                        async {
                            val events = client.createResponse(
                                model = OpenAiModelId("gpt-5.4"),
                                input = listOf(
                                    ResponseItem.Message(
                                        role = MessageRole.User,
                                        content = listOf(ContentItem.InputText(compressibleText("concurrent-A"))),
                                    ),
                                ),
                                target = ProviderTarget(urlA, SyntheticCompressionToken),
                            ).toList()
                            assertEquals("resp_A", assertIs<ResponsesStreamEvent.Completed>(events.single()).response.id)
                        },
                        async {
                            val events = client.createResponse(
                                model = OpenAiModelId("gpt-5.4"),
                                input = listOf(
                                    ResponseItem.Message(
                                        role = MessageRole.User,
                                        content = listOf(ContentItem.InputText(compressibleText("concurrent-B"))),
                                    ),
                                ),
                                target = ProviderTarget(urlB, SyntheticCompressionToken),
                            ).toList()
                            assertEquals("resp_B", assertIs<ResponsesStreamEvent.Completed>(events.single()).response.id)
                        },
                    )
                    withTimeout(15_000) { jobs.awaitAll() }
                }
                assertEquals(2, observer.attempts.size)
                val pairs = observer.attempts.map { it.requestEncoding to it.responseEncoding }.toSet()
                assertEquals(
                    setOf(
                        OpenAiHttpEncoding.Gzip to OpenAiHttpEncoding.Gzip,
                        OpenAiHttpEncoding.Zstd to OpenAiHttpEncoding.Zstd,
                    ),
                    pairs,
                )
            }
        } finally {
            withContext(NonCancellable) {
                serverA.stopSuspend()
                serverB.stopSuspend()
            }
        }
    }

    test("missing JNI falls back to identity outbound, negotiates gzip-only, decodes gzip SSE, and fails cleanly on zstd response") {
        val captured = CopyOnWriteArrayList<CapturedWireRequest>()
        val serverMode = AtomicInteger(0) // 0 = gzip response, 1 = zstd response
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/responses") {
                    val raw = call.receiveChannel().toByteArray()
                    captured += captureWireRequest(call, raw)
                    val sse = openAiSseCompletedFrame("resp_no_jni").encodeToByteArray()
                    if (serverMode.get() == 0) {
                        call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Gzip)
                        call.respondBytes(gzipCompressForTest(sse), ContentType.Text.EventStream, HttpStatusCode.OK)
                    } else {
                        call.response.header("x-request-id", "req_zstd_unavail")
                        call.response.header(HttpHeaders.ContentEncoding, OpenAiHttpEncoding.Zstd)
                        call.respondBytes(zstdCompressForTest(sse), ContentType.Text.EventStream, HttpStatusCode.OK)
                    }
                }
            }
        }
        try {
            server.startSuspend()
            val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(baseUrl)
            val observer = CompressionRecordingTransportObserver()
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = fastCompressionRetry,
                    requestCompressionOverrides = mapOf(endpoint to OpenAiRequestCompression.Zstd),
                ),
                transportObserver = observer,
                zstdSupport = unavailableZstdSupport(),
            ).use { client ->
                serverMode.set(0)
                val events = client.createResponse(
                    model = OpenAiModelId("gpt-5.4"),
                    input = listOf(
                        ResponseItem.Message(
                            role = MessageRole.User,
                            content = listOf(ContentItem.InputText(compressibleText("no-jni-gzip"))),
                        ),
                    ),
                    target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_nojni"),
                ).toList()
                assertEquals("resp_no_jni", assertIs<ResponsesStreamEvent.Completed>(events.single()).response.id)
                assertNull(captured[0].contentEncoding)
                assertEquals(OpenAiHttpEncoding.Gzip, captured[0].acceptEncoding)
                assertEquals(OpenAiHttpEncoding.Identity, observer.attempts[0].requestEncoding)
                assertEquals(OpenAiHttpEncoding.Gzip, observer.attempts[0].responseEncoding)
                assertEquals(OpenAiCompressionDowngradeReason.ZstdUnavailable, observer.attempts[0].compressionDowngradeReason)

                serverMode.set(1)
                val failure = assertFailsWith<OpenAiStreamException> {
                    client.createResponse(
                        model = OpenAiModelId("gpt-5.4"),
                        input = listOf(
                            ResponseItem.Message(
                                role = MessageRole.User,
                                content = listOf(ContentItem.InputText(compressibleText("no-jni-zstd-resp"))),
                            ),
                        ),
                        target = ProviderTarget(baseUrl, SyntheticCompressionToken, "acct_nojni"),
                    ).toList()
                }
                assertEquals(2, captured.size) // 0 retries on encoding error
                val encError = assertNotNull(failure.findResponseEncodingException())
                assertEquals(200, encError.httpStatus)
                assertEquals(OpenAiResponseEncodingErrorReason.ZstdUnavailable, encError.reason)
                assertEquals(200, failure.failureDiagnostic?.httpStatus)
                assertEquals("req_zstd_unavail", failure.failureDiagnostic?.requestId)
                assertEquals(200, observer.attempts[1].status)
                assertEquals(OpenAiCallOutcome.StreamError, observer.attempts[1].outcome)
                assertEquals(OpenAiHttpEncoding.Zstd, observer.attempts[1].responseEncoding)
            }
        } finally {
            withContext(NonCancellable) { server.stopSuspend() }
        }
    }

    test("real OkHttp + Ktor SSE flushes first frame before server sends second for gzip, zstd, and identity, preserves headers, strips spoofed internal header, and handles missing Content-Type") {
        for (encoding in listOf(OpenAiHttpEncoding.Gzip, OpenAiHttpEncoding.Zstd, OpenAiHttpEncoding.Identity)) {
            for (omitContentType in listOf(false, true)) {
                val releaseSecond = CompletableDeferred<Unit>()
                val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                    routing {
                        post("/responses") {
                            call.receiveChannel().toByteArray()
                            if (encoding != OpenAiHttpEncoding.Identity) {
                                call.response.header(HttpHeaders.ContentEncoding, encoding.uppercase())
                            }
                            // Attempt upstream spoofing of internal response encoding marker
                            call.response.header(InternalResponseEncodingMarkerHeader, OpenAiHttpEncoding.Gzip)
                            call.response.header("x-request-id", "req_stream_$encoding")
                            call.response.header("x-oai-request-id", "oai_stream_$encoding")
                            call.response.header("x-codex-turn-state", "ts_$encoding")
                            call.response.header(HttpHeaders.RetryAfter, "7")
                            val responseContentType = if (omitContentType) null else ContentType.Text.EventStream
                            call.respond(
                                object : OutgoingContent.WriteChannelContent() {
                                    override val contentType: ContentType? = responseContentType
                                    override val status: HttpStatusCode = HttpStatusCode.OK
                                    override suspend fun writeTo(channel: ByteWriteChannel) {
                                        channel.writeCompressedChunkedSse(
                                            encoding = encoding,
                                            firstChunk = openAiSseDeltaFrame("first-$encoding"),
                                            secondChunk = openAiSseDeltaFrame("second-$encoding") + openAiSseCompletedFrame("resp_$encoding"),
                                            beforeSecond = { releaseSecond.await() },
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                try {
                    server.startSuspend()
                    val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
                    val observer = CompressionRecordingTransportObserver()
                    OpenAiClient(
                        config = OpenAiClientConfig(baseUrl = baseUrl, retry = noCompressionRetry),
                        transportObserver = observer,
                    ).use { client ->
                        var responseHeaders: OpenAiResponseHeaders? = null
                        val seenEvents = mutableListOf<ResponsesStreamEvent>()
                        val events = try {
                            withTimeout(15_000) {
                                client.createResponse(
                                    model = OpenAiModelId("gpt-5.4"),
                                    input = emptyList(),
                                    onResponseHeaders = { responseHeaders = it },
                                    target = ProviderTarget(baseUrl, SyntheticCompressionToken, null),
                                ).onEach { event ->
                                    seenEvents += event
                                    if (event is ResponsesStreamEvent.OutputTextDelta && event.delta == "first-$encoding") {
                                        releaseSecond.complete(Unit)
                                    }
                                }.toList()
                            }
                        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                            throw AssertionError(
                                "Timed out on encoding=$encoding omitContentType=$omitContentType " +
                                    "headers=$responseHeaders seenEvents=$seenEvents",
                                timeout,
                            )
                        }
                        assertEquals(
                            listOf("first-$encoding", "second-$encoding"),
                            events.filterIsInstance<ResponsesStreamEvent.OutputTextDelta>().map { it.delta },
                        )
                        assertEquals("resp_$encoding", assertIs<ResponsesStreamEvent.Completed>(events.last()).response.id)
                        assertEquals("oai_stream_$encoding", responseHeaders?.requestId)
                        assertEquals("req_stream_$encoding", observer.attempts.single().requestId)
                        assertEquals("oai_stream_$encoding", observer.attempts.single().oaiRequestId)
                        assertEquals("ts_$encoding", responseHeaders?.turnState)
                        assertEquals(200, responseHeaders?.httpStatus)
                        assertEquals(OpenAiRetryAfter.Delay(7.seconds), responseHeaders?.retryAfter)
                        assertEquals(encoding, observer.attempts.single().responseEncoding)
                    }
                } finally {
                    withContext(NonCancellable) {
                        releaseSecond.complete(Unit)
                        server.stopSuspend()
                    }
                }
            }
        }
    }

    test("compressed streams preserve keepalive non-progress idle timeout and slow consumer immunity") {
        for (encoding in listOf(OpenAiHttpEncoding.Gzip, OpenAiHttpEncoding.Zstd)) {
            val mode = AtomicInteger(0) // 0 = keepalive timeout, 1 = slow consumer
            val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                routing {
                    post("/responses") {
                        call.receiveChannel().toByteArray()
                        call.response.header(HttpHeaders.ContentEncoding, encoding)
                        call.respondBytesWriter(contentType = ContentType.Text.EventStream, status = HttpStatusCode.OK) {
                            if (mode.get() == 0) {
                                // Send created, then repeated SSE comment + Other keepalives that must not reset idle timeout
                                val keepaliveChunk = ": keepalive\n\ndata: {\"type\":\"keepalive\"}\n\n"
                                writeCompressedStreamingChunks(encoding) { emit ->
                                    emit(openAiSseCreatedFrame("resp_idle_$encoding"))
                                    emit(keepaliveChunk)
                                    repeat(14) {
                                        delay(35)
                                        emit(keepaliveChunk)
                                    }
                                }
                            } else {
                                writeCompressedChunkedSse(
                                    encoding = encoding,
                                    firstChunk = openAiSseDeltaFrame("slow-1"),
                                    secondChunk = openAiSseCompletedFrame("resp_slow_$encoding"),
                                    beforeSecond = { delay(10) },
                                )
                            }
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noCompressionRetry,
                        sseIdleTimeoutMillis = 250,
                    ),
                ).use { client ->
                    mode.set(0)
                    val seenBeforeTimeout = mutableListOf<ResponsesStreamEvent>()
                    val idleFailure = withTimeout(10_000) {
                        assertFailsWith<OpenAiRetryableStreamException> {
                            client.createResponse(OpenAiModelId("gpt-5.4"), emptyList(), target = ProviderTarget(baseUrl, SyntheticCompressionToken, null))
                                .onEach { seenBeforeTimeout += it }
                                .toList()
                        }
                    }
                    assertTrue(idleFailure.cause is OpenAiSseIdleTimeoutException)
                    assertTrue(seenBeforeTimeout.any { it is ResponsesStreamEvent.Created })
                    assertTrue(seenBeforeTimeout.any { it is ResponsesStreamEvent.Other })

                    // Slow consumer delays longer than sseIdleTimeoutMillis during downstream handling
                    mode.set(1)
                    val events = withTimeout(10_000) {
                        client.createResponse(OpenAiModelId("gpt-5.4"), emptyList(), target = ProviderTarget(baseUrl, SyntheticCompressionToken, null))
                            .onEach { delay(360) }
                            .toList()
                    }
                    assertEquals("resp_slow_$encoding", assertIs<ResponsesStreamEvent.Completed>(events.last()).response.id)
                }
            } finally {
                withContext(NonCancellable) {
                    server.stopSuspend()
                }
            }
        }
    }

    test("remote compaction v2 succeeds over gzip and zstd with silent tail or trailing error frame after response.completed") {
        for (encoding in listOf(OpenAiHttpEncoding.Gzip, OpenAiHttpEncoding.Zstd)) {
            for (trailingError in listOf(false, true)) {
                val silentHold = CompletableDeferred<Unit>()
                val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                    routing {
                        post("/responses") {
                            call.receiveChannel().toByteArray()
                            call.response.header(HttpHeaders.ContentEncoding, encoding)
                            call.respondBytesWriter(contentType = ContentType.Text.EventStream, status = HttpStatusCode.OK) {
                                val firstPart = openAiSseCompactionDoneFrame("enc_v2_$encoding") +
                                    openAiSseCompletedFrame("resp_v2_$encoding")
                                val trailingPart = if (trailingError) {
                                    "event: error\ndata: {\"type\":\"error\",\"code\":\"Outbound.EmptyResponse\",\"message\":\"empty\"}\n\n"
                                } else {
                                    ""
                                }
                                writeCompressedChunkedSse(
                                    encoding = encoding,
                                    firstChunk = firstPart,
                                    secondChunk = trailingPart,
                                    beforeSecond = {
                                        if (!trailingError) {
                                            silentHold.await()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                try {
                    server.startSuspend()
                    val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
                    val observer = CompressionRecordingTransportObserver()
                    OpenAiClient(
                        config = OpenAiClientConfig(baseUrl = baseUrl, retry = fastCompressionRetry),
                        transportObserver = observer,
                    ).use { client ->
                        val result = withTimeout(10_000) {
                            client.createRemoteCompactionV2Response(
                                ResponsesApiRequest(model = OpenAiModelId("gpt-5.4"), input = listOf(ResponseItem.CompactionTrigger)),
                                target = ProviderTarget(baseUrl, SyntheticCompressionToken, null),
                            )
                        }
                        assertEquals("enc_v2_$encoding", result.compactionOutput.encryptedContent)
                        assertEquals(1, observer.attempts.size)
                        assertEquals(OpenAiCallOutcome.Success, observer.attempts.single().outcome)
                        assertEquals(encoding, observer.attempts.single().responseEncoding)
                    }
                } finally {
                    withContext(NonCancellable) {
                        silentHold.complete(Unit)
                        server.stopSuspend()
                    }
                }
            }
        }
    }

    test("mid-stream cancellation closes underlying socket for gzip and zstd streams without retrying") {
        for (encoding in listOf(OpenAiHttpEncoding.Gzip, OpenAiHttpEncoding.Zstd)) {
            coroutineScope {
                val firstFrameReceived = CompletableDeferred<Unit>()
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    server.soTimeout = 10_000
                    val disconnected = async(Dispatchers.IO) {
                        server.accept().use { socket ->
                            socket.soTimeout = 10_000
                            val input = socket.getInputStream()
                            readRawHttpRequest(input)
                            val chunkBytes = compressFirstChunkOnly(encoding, openAiSseDeltaFrame("cancel-first"))
                            val out = socket.getOutputStream()
                            val headerText = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/event-stream\r\n" +
                                "Content-Encoding: $encoding\r\n" +
                                "Transfer-Encoding: chunked\r\n\r\n" +
                                "${chunkBytes.size.toString(16)}\r\n"
                            out.write(headerText.toByteArray(Charsets.US_ASCII))
                            out.write(chunkBytes)
                            out.write("\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            try {
                                input.read() == -1
                            } catch (_: SocketException) {
                                true
                            }
                        }
                    }
                    val baseUrl = "http://127.0.0.1:${server.localPort}"
                    val observer = CompressionRecordingTransportObserver()
                    OpenAiClient(
                        config = OpenAiClientConfig(baseUrl = baseUrl, retry = fastCompressionRetry),
                        transportObserver = observer,
                    ).use { client ->
                        val job = launch {
                            client.createResponse(OpenAiModelId("gpt-5.4"), emptyList(), target = ProviderTarget(baseUrl, SyntheticCompressionToken, null))
                                .onEach { firstFrameReceived.complete(Unit) }
                                .toList()
                        }
                        withTimeout(10_000) { firstFrameReceived.await() }
                        job.cancelAndJoin()
                        assertTrue(job.isCancelled)
                        assertTrue(withTimeout(10_000) { disconnected.await() })
                        assertEquals(1, observer.attempts.size)
                        assertEquals(OpenAiCallOutcome.Cancelled, observer.attempts.single().outcome)
                        assertEquals(encoding, observer.attempts.single().responseEncoding)
                    }
                }
            }
        }
    }

    test("corrupted, truncated, unknown, and stacked response encodings fail cleanly with HTTP status preserved and zero extra retries") {
        // Part 1: corrupted and truncated gzip/zstd SSE streams
        for (encoding in listOf(OpenAiHttpEncoding.Gzip, OpenAiHttpEncoding.Zstd)) {
            val validPayload = if (encoding == OpenAiHttpEncoding.Gzip) {
                gzipCompressForTest((openAiSseDeltaFrame("partial") + openAiSseCompletedFrame()).encodeToByteArray())
            } else {
                zstdCompressForTest((openAiSseDeltaFrame("partial") + openAiSseCompletedFrame()).encodeToByteArray())
            }
            val truncatedPayload = validPayload.copyOf((validPayload.size / 2).coerceAtLeast(4))
            val corruptedPayload = "definitely-not-valid-$encoding-stream-bytes".encodeToByteArray()

            for (badPayload in listOf(corruptedPayload, truncatedPayload)) {
                val hits = AtomicInteger(0)
                val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                    routing {
                        post("/responses") {
                            hits.incrementAndGet()
                            call.receiveChannel().toByteArray()
                            call.response.header("x-request-id", "req_bad_$encoding")
                            call.response.header(HttpHeaders.ContentEncoding, encoding)
                            call.respondBytes(badPayload, ContentType.Text.EventStream, HttpStatusCode.OK)
                        }
                    }
                }
                try {
                    server.startSuspend()
                    val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
                    val observer = CompressionRecordingTransportObserver()
                    OpenAiClient(
                        config = OpenAiClientConfig(baseUrl = baseUrl, retry = fastCompressionRetry),
                        transportObserver = observer,
                    ).use { client ->
                        val failure = assertFailsWith<OpenAiStreamException> {
                            client.createResponse(OpenAiModelId("gpt-5.4"), emptyList(), target = ProviderTarget(baseUrl, SyntheticCompressionToken, null)).toList()
                        }
                        assertEquals(1, hits.get())
                        assertEquals(200, failure.failureDiagnostic?.httpStatus)
                        val encError = assertNotNull(failure.findResponseEncodingException())
                        assertEquals(200, encError.httpStatus)
                        assertEquals(OpenAiResponseEncodingErrorReason.DecodeFailed, encError.reason)
                        assertEquals(1, observer.attempts.size)
                        assertEquals(OpenAiCallOutcome.StreamError, observer.attempts.single().outcome)
                        assertEquals(encoding, observer.attempts.single().responseEncoding)

                        // Remote compaction v2 also fails cleanly on corrupted/truncated streams with 0 retries
                        val hitsBeforeV2 = hits.get()
                        val v2Failure = assertFailsWith<OpenAiStreamException> {
                            client.createRemoteCompactionV2Response(
                                ResponsesApiRequest(
                                    model = OpenAiModelId("gpt-5.4"),
                                    input = listOf(ResponseItem.CompactionTrigger),
                                ),
                                target = ProviderTarget(baseUrl, SyntheticCompressionToken, null),
                            )
                        }
                        assertEquals(hitsBeforeV2 + 1, hits.get())
                        assertEquals(200, v2Failure.failureDiagnostic?.httpStatus)
                        val v2EncError = assertNotNull(v2Failure.findResponseEncodingException())
                        assertEquals(200, v2EncError.httpStatus)
                        assertEquals(OpenAiResponseEncodingErrorReason.DecodeFailed, v2EncError.reason)
                        assertEquals(2, observer.attempts.size)
                        assertEquals(OpenAiCallOutcome.StreamError, observer.attempts[1].outcome)
                        assertEquals(encoding, observer.attempts[1].responseEncoding)
                    }
                } finally {
                    withContext(NonCancellable) { server.stopSuspend() }
                }
            }
        }

        // Part 2: unknown (br) and stacked (gzip, zstd and repeated headers) encodings on 200 and 503
        val headerCases = listOf(
            EncodingHeaderCase(listOf("br"), OpenAiResponseEncodingErrorReason.Unsupported),
            EncodingHeaderCase(listOf("gzip, zstd"), OpenAiResponseEncodingErrorReason.Stacked),
            EncodingHeaderCase(listOf("gzip", "zstd"), OpenAiResponseEncodingErrorReason.Stacked),
        )
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.ServiceUnavailable)) {
            for (case in headerCases) {
                val hits = AtomicInteger(0)
                val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                    routing {
                        post("/responses") {
                            hits.incrementAndGet()
                            call.receiveChannel().toByteArray()
                            call.response.header("x-request-id", "req_hdr_${status.value}")
                            call.response.header("x-oai-request-id", "oai_hdr_${status.value}")
                            for (value in case.headers) {
                                call.response.headers.append(HttpHeaders.ContentEncoding, value)
                            }
                            // Send raw non-JSON bytes; client must fail with protocol error and never parse as JSON
                            call.respondBytes(
                                byteArrayOf(0x01, 0x02, 0x03, 0x04),
                                ContentType.Application.Json,
                                status,
                            )
                        }
                    }
                }
                try {
                    server.startSuspend()
                    val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
                    val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttpForTest(baseUrl)
                    val observer = CompressionRecordingTransportObserver()
                    OpenAiClient(
                        config = OpenAiClientConfig(
                            baseUrl = baseUrl,
                            retry = fastCompressionRetry,
                            requestCompressionOverrides = mapOf(endpoint to OpenAiRequestCompression.Zstd),
                        ),
                        transportObserver = observer,
                    ).use { client ->
                        val failure = assertFailsWith<OpenAiStreamException> {
                            client.createResponse(
                                model = OpenAiModelId("gpt-5.4"),
                                input = listOf(
                                    ResponseItem.Message(
                                        role = MessageRole.User,
                                        content = listOf(ContentItem.InputText(compressibleText("bad-resp-enc"))),
                                    ),
                                ),
                                target = ProviderTarget(baseUrl, SyntheticCompressionToken, null),
                            ).toList()
                        }
                        assertEquals(1, hits.get()) // ZERO extra retries even for HTTP 503
                        val encError = assertNotNull(failure.findResponseEncodingException())
                        assertEquals(status.value, encError.httpStatus)
                        assertEquals(case.expectedReason, encError.reason)
                        assertEquals(status.value, failure.failureDiagnostic?.httpStatus)
                        assertEquals("oai_hdr_${status.value}", failure.failureDiagnostic?.requestId)
                        assertEquals("req_hdr_${status.value}", encError.requestId)
                        assertEquals("oai_hdr_${status.value}", encError.oaiRequestId)

                        assertEquals(1, observer.attempts.size)
                        assertEquals(status.value, observer.attempts.single().status)
                        assertEquals("req_hdr_${status.value}", observer.attempts.single().requestId)
                        assertEquals("oai_hdr_${status.value}", observer.attempts.single().oaiRequestId)
                        assertNull(observer.attempts.single().responseEncoding)
                        assertEquals(
                            if (status.value in 200..299) OpenAiCallOutcome.StreamError else OpenAiCallOutcome.HttpError,
                            observer.attempts.single().outcome,
                        )
                        // Response encoding failure must NOT trigger outbound request compression downgrade
                        assertNull(observer.attempts.single().compressionDowngradeReason)
                    }
                } finally {
                    withContext(NonCancellable) { server.stopSuspend() }
                }
            }
        }
    }

    test("compressed HTTP error JSON decodes cleanly and enforces the 1 MiB limit on decompressed bytes without waiting for EOF") {
        for (encoding in listOf(OpenAiHttpEncoding.Gzip, OpenAiHttpEncoding.Zstd)) {
            val mode = AtomicInteger(0) // 0 = compressed 400 JSON, 1 = >1 MiB decompressed bomb (unfinished)
            val hits = AtomicInteger(0)
            val bombHold = CompletableDeferred<Unit>()
            val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                routing {
                    post("/responses") {
                        hits.incrementAndGet()
                        call.receiveChannel().toByteArray()
                        call.response.header("x-request-id", "req_err_$encoding")
                        call.response.header(HttpHeaders.RetryAfter, "9")
                        call.response.header(HttpHeaders.ContentEncoding, encoding)
                        if (mode.get() == 0) {
                            val json = """{"error":{"code":"context_length_exceeded","type":"invalid_request_error","message":"Too many tokens ($SyntheticCompressionToken)"}}"""
                            val compressed = if (encoding == OpenAiHttpEncoding.Gzip) {
                                gzipCompressForTest(json.encodeToByteArray())
                            } else {
                                zstdCompressForTest(json.encodeToByteArray())
                            }
                            call.respondBytes(compressed, ContentType.Application.Json, HttpStatusCode.BadRequest)
                        } else {
                            // Highly compressible payload: compressed < 16 KiB, decompressed > 1 MiB, never closes!
                            val oversizedPlain = "{\"error\":{\"message\":\"$SyntheticPrivatePromptDecoy" +
                                "a".repeat(MaxOpenAiErrorBodyBytes.toInt() + 4096) + "\"}}"
                            val chunk = compressFirstChunkOnly(encoding, oversizedPlain)
                            assertTrue(chunk.size < 64 * 1024, "Expected small compressed bomb chunk, got ${chunk.size}")
                            call.respondBytesWriter(
                                contentType = ContentType.Application.Json,
                                status = HttpStatusCode.ServiceUnavailable,
                            ) {
                                writeFully(chunk)
                                flush()
                                bombHold.await()
                            }
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
                val observer = CompressionRecordingTransportObserver()
                OpenAiClient(
                    config = OpenAiClientConfig(baseUrl = baseUrl, retry = fastCompressionRetry),
                    transportObserver = observer,
                ).use { client ->
                    mode.set(0)
                    val err400 = assertFailsWith<OpenAiHttpStreamException> {
                        client.createResponse(OpenAiModelId("gpt-5.4"), emptyList(), target = ProviderTarget(baseUrl, SyntheticCompressionToken, null)).toList()
                    }
                    assertEquals(400, err400.status)
                    assertEquals("context_length_exceeded", err400.failureDiagnostic?.errorCode)
                    assertEquals("invalid_request_error", err400.failureDiagnostic?.errorType)
                    assertEquals("req_err_$encoding", err400.failureDiagnostic?.requestId)
                    assertEquals(OpenAiRetryAfter.Delay(9.seconds), err400.retryAfter)
                    assertFalse(err400.failureDiagnostic.toString().contains(SyntheticCompressionToken))
                    assertEquals(encoding, observer.attempts.last().responseEncoding)

                    mode.set(1)
                    hits.set(0)
                    val errBomb = withTimeout(10_000) {
                        assertFailsWith<OpenAiHttpStreamException> {
                            client.createResponse(OpenAiModelId("gpt-5.4"), emptyList(), target = ProviderTarget(baseUrl, SyntheticCompressionToken, null)).toList()
                        }
                    }
                    assertEquals(503, errBomb.status)
                    assertTrue(errBomb.bodyLimitExceeded)
                    assertEquals(1, hits.get()) // bodyLimitExceeded is non-retryable
                    assertEquals(encoding, observer.attempts.last().responseEncoding)
                    assertFalse(errBomb.toString().contains(SyntheticPrivatePromptDecoy))
                }
            } finally {
                withContext(NonCancellable) {
                    bombHold.complete(Unit)
                    server.stopSuspend()
                }
            }
        }
    }
}

private data class EncodingHeaderCase(
    val headers: List<String>,
    val expectedReason: String,
)

private class CapturedWireRequest(
    val path: String,
    val rawBody: ByteArray,
    val contentEncoding: String?,
    val contentType: String?,
    val contentLength: String?,
    val acceptEncoding: String?,
    val authorization: String?,
    val betaFeatures: String?,
    val turnState: String?,
    val windowId: String?,
    val routingHint: String?,
    val hasInternalMarker: Boolean,
)

private fun captureWireRequest(
    call: io.ktor.server.application.ApplicationCall,
    rawBody: ByteArray,
): CapturedWireRequest = CapturedWireRequest(
    path = call.request.path(),
    rawBody = rawBody,
    contentEncoding = call.request.headers[HttpHeaders.ContentEncoding],
    contentType = call.request.headers[HttpHeaders.ContentType],
    contentLength = call.request.headers[HttpHeaders.ContentLength],
    acceptEncoding = call.request.headers[HttpHeaders.AcceptEncoding],
    authorization = call.request.headers[HttpHeaders.Authorization],
    betaFeatures = call.request.headers["x-codex-beta-features"],
    turnState = call.request.headers["x-codex-turn-state"],
    windowId = call.request.headers["x-codex-window-id"],
    routingHint = call.request.headers["x-codex-routing-hint"],
    hasInternalMarker = call.request.headers[InternalResponsesCompressionMarkerHeader] != null,
)

private class CompressionRecordingTransportObserver : OpenAiTransportObserver {
    val attempts = CopyOnWriteArrayList<OpenAiAttemptResult>()

    override fun start(request: OpenAiRequestShape): OpenAiCallObservation = object : OpenAiCallObservation {
        override fun startAttempt(number: Int): OpenAiAttemptObservation = object : OpenAiAttemptObservation {
            override fun stage(stage: OpenAiAttemptStage) = Unit
            override fun finish(result: OpenAiAttemptResult) {
                attempts += result
            }
        }

        override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) = Unit
    }
}

private fun unavailableZstdSupport(): OpenAiZstdSupport = object : OpenAiZstdSupport {
    override fun isAvailable(): Boolean = false
    override fun compress(bytes: ByteArray, level: Int): ByteArray = error("zstd unavailable")
    override fun openDecompressingStream(input: InputStream): InputStream = error("zstd unavailable")
}

private fun compressibleText(label: String): String =
    buildString(2048) {
        repeat(48) { index ->
            append("[$label] repeated structured reasoning context segment #$index for HTTP compression testing.\n")
        }
    }

private fun compressibleRequest(label: String): ResponsesApiRequest = ResponsesApiRequest(
    model = OpenAiModelId("gpt-5.4"),
    instructions = compressibleText("instructions-$label"),
    input = listOf(
        ResponseItem.Message(
            role = MessageRole.User,
            content = listOf(ContentItem.InputText(compressibleText("input-$label"))),
        ),
    ),
)

private fun decompressWireBody(rawBytes: ByteArray, contentEncoding: String?): ByteArray = when (contentEncoding?.lowercase()) {
    null, "", OpenAiHttpEncoding.Identity -> rawBytes
    OpenAiHttpEncoding.Gzip -> GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readAllBytes() }
    OpenAiHttpEncoding.Zstd -> ZstdInputStream(ByteArrayInputStream(rawBytes)).use { it.readAllBytes() }
    else -> error("Unexpected encoding: $contentEncoding")
}

private fun gzipCompressForTest(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

private fun zstdCompressForTest(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    ZstdOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

private fun compressFirstChunkOnly(encoding: String, text: String): ByteArray {
    val out = ByteArrayOutputStream()
    val payload = text.encodeToByteArray()
    return when (encoding) {
        OpenAiHttpEncoding.Gzip -> {
            val gzip = GZIPOutputStream(out, true)
            try {
                gzip.write(payload)
                gzip.flush()
                out.toByteArray()
            } finally {
                gzip.close()
            }
        }
        OpenAiHttpEncoding.Zstd -> {
            val zstd = ZstdOutputStream(out)
            try {
                zstd.write(payload)
                zstd.flush()
                out.toByteArray()
            } finally {
                zstd.close()
            }
        }
        else -> payload
    }
}

private suspend fun ByteWriteChannel.writeCompressedStreamingChunks(
    encoding: String,
    produce: suspend (emit: suspend (String) -> Unit) -> Unit,
) {
    when (encoding) {
        OpenAiHttpEncoding.Identity -> produce { chunk ->
            if (chunk.isNotEmpty()) {
                writeStringUtf8(chunk)
                flush()
            }
        }
        OpenAiHttpEncoding.Gzip -> {
            val buffer = ByteArrayOutputStream()
            val gzip = GZIPOutputStream(buffer, true)
            try {
                produce { chunk ->
                    if (chunk.isNotEmpty()) {
                        gzip.write(chunk.encodeToByteArray())
                        gzip.flush()
                        writeFully(buffer.toByteArray())
                        buffer.reset()
                        flush()
                    }
                }
                gzip.close()
                if (buffer.size() > 0) {
                    writeFully(buffer.toByteArray())
                    flush()
                }
            } finally {
                runCatching { gzip.close() }
            }
        }
        OpenAiHttpEncoding.Zstd -> {
            val buffer = ByteArrayOutputStream()
            val zstd = ZstdOutputStream(buffer)
            try {
                produce { chunk ->
                    if (chunk.isNotEmpty()) {
                        zstd.write(chunk.encodeToByteArray())
                        zstd.flush()
                        writeFully(buffer.toByteArray())
                        buffer.reset()
                        flush()
                    }
                }
                zstd.close()
                if (buffer.size() > 0) {
                    writeFully(buffer.toByteArray())
                    flush()
                }
            } finally {
                runCatching { zstd.close() }
            }
        }
        else -> error("Unsupported test encoding: $encoding")
    }
}

private suspend fun ByteWriteChannel.writeCompressedChunkedSse(
    encoding: String,
    firstChunk: String,
    secondChunk: String,
    beforeSecond: suspend () -> Unit,
) {
    writeCompressedStreamingChunks(encoding) { emit ->
        emit(firstChunk)
        beforeSecond()
        if (secondChunk.isNotEmpty()) {
            emit(secondChunk)
        }
    }
}

private fun openAiSseCreatedFrame(responseId: String): String =
    "event: response.created\ndata: " +
        OpenAiJsonCodec.encodeToString(
            ResponsesStreamEvent.serializer(),
            ResponsesStreamEvent.Created(Response(id = responseId)),
        ) + "\n\n"

private fun openAiSseDeltaFrame(delta: String): String =
    """data: {"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"$delta"}""" + "\n\n"

private fun openAiSseCompactionDoneFrame(encryptedContent: String): String =
    "event: response.output_item.done\ndata: " +
        OpenAiJsonCodec.encodeToString(
            ResponsesStreamEvent.serializer(),
            ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Compaction(encryptedContent = encryptedContent)),
        ) + "\n\n"

private fun openAiSseCompletedFrame(responseId: String = "resp_ok"): String =
    "event: response.completed\ndata: " +
        OpenAiJsonCodec.encodeToString(
            ResponsesStreamEvent.serializer(),
            ResponsesStreamEvent.Completed(Response(id = responseId)),
        ) + "\n\n"

private fun readRawHttpRequest(input: InputStream) {
    val headerBytes = ByteArrayOutputStream()
    var prev3 = -1
    var prev2 = -1
    var prev1 = -1
    while (true) {
        val b = input.read()
        if (b == -1) return
        headerBytes.write(b)
        if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
            break
        }
        prev3 = prev2
        prev2 = prev1
        prev1 = b
    }
    val headersText = headerBytes.toByteArray().decodeToString()
    val contentLength = headersText.lineSequence()
        .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.toIntOrNull()
        ?: 0
    var remaining = contentLength
    val drain = ByteArray(1024)
    while (remaining > 0) {
        val read = input.read(drain, 0, minOf(remaining, drain.size))
        if (read <= 0) break
        remaining -= read
    }
}
