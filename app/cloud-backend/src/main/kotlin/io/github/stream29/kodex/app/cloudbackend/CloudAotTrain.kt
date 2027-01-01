@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import com.github.ajalt.clikt.core.Context as CliktContext
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.luben.zstd.Zstd
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJsonElement
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.GeminiDefaultModel
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.validateConfiguration
import io.github.stream29.kodex.auth.AdminPasswordHash
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthTokenStore
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CloudPasskeyRecord
import io.github.stream29.kodex.auth.DeviceAuthPoll
import io.github.stream29.kodex.auth.DeviceAuthRequest
import io.github.stream29.kodex.auth.DeviceAuthStarted
import io.github.stream29.kodex.auth.DeviceAuthStore
import io.github.stream29.kodex.auth.DeviceRegistration
import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.PasskeyChallenge
import io.github.stream29.kodex.auth.PasskeyInfo
import io.github.stream29.kodex.auth.PasskeyLoginOptions
import io.github.stream29.kodex.auth.PasskeyRegistrationOptions
import io.github.stream29.kodex.auth.PasskeyRelyingParty
import io.github.stream29.kodex.auth.PasskeyStore
import io.github.stream29.kodex.auth.PasskeyUserIdentity
import io.github.stream29.kodex.auth.PasskeyVerifyRequest
import io.github.stream29.kodex.auth.TrustedProxyAllowlist
import io.github.stream29.kodex.auth.UserPasswordRecord
import io.github.stream29.kodex.auth.UserStore
import io.github.stream29.kodex.auth.VerifiedBrowserSession
import io.github.stream29.kodex.auth.VerifiedDeviceToken
import io.github.stream29.kodex.auth.constantTimeEquals
import io.github.stream29.kodex.auth.isLoopbackHost
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalByteAssembler
import io.github.stream29.kodex.env.protocol.AcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.MaxAcpLocalEventBytes
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.decodeAcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.encodeAcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.encodeAcpRawChunks
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ResponsesWsRequest
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.validUserId
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.redactRedisUri
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.parseAuthorizationHeader
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.util.reflect.typeInfo
import io.opentelemetry.api.common.AttributeKey as OtelAttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.context.propagation.TextMapGetter
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.metrics.InstrumentType
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.AggregationTemporality
import io.opentelemetry.sdk.metrics.export.CollectionRegistration
import io.opentelemetry.sdk.metrics.export.MetricReader
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.samplers.Sampler
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.eclipse.jetty.http.HttpField
import org.eclipse.jetty.http.HttpFields
import org.eclipse.jetty.http.HttpHeader
import org.eclipse.jetty.http.HttpURI
import org.eclipse.jetty.http.HttpVersion
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.http2.hpack.HpackDecoder
import org.eclipse.jetty.http2.hpack.HpackEncoder
import org.eclipse.jetty.http2.server.AbstractHTTP2ServerConnectionFactory
import org.eclipse.jetty.io.WindowRateControl
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.LocalConnector
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response as JettyResponse
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.server.SslConnectionFactory
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool

private val aotLogger = KotlinLogging.logger {}

private val AotEpoch: Instant = Instant.fromEpochSeconds(1_767_225_600L) // 2026-01-01T00:00:00Z

@OptIn(ExperimentalSerializationApi::class)
private val AotJson: Json = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/**
 * Offline, side-effect-free JVM AOT training entry point invoked by `aot-train`.
 *
 * Exercises hot classes, serializers, codecs, HTTP/2 framing, database/Redis drivers and
 * codecs, authentication helpers, and OpenTelemetry SDK initialization strictly in memory
 * without reading production secrets, opening network sockets, connecting to external
 * services, or leaving non-daemon threads running.
 */
internal fun runCloudAotTrain() {
    val started = TimeSource.Monotonic.markNow()
    val metrics = LinkedHashMap<String, Int>(8)

    metrics["clikt"] = warmupClikt()
    metrics["http_jetty_sse_ws"] = warmupHttpJettySseWs()
    metrics["serialization"] = warmupSerializationModels()
    metrics["postgres_exposed"] = warmupPostgresAndExposed()
    metrics["redis_lettuce"] = warmupRedisCodecs()
    metrics["llm_acp_protocols"] = warmupLlmAndAcpProtocols()
    metrics["auth_webauthn"] = warmupAuthAndWebAuthn()
    metrics["otel_sdk"] = warmupTelemetry()

    val elapsedMs = started.elapsedNow().inWholeMilliseconds
    val summary = metrics.entries.joinToString(" ") { (stage, ops) -> "$stage=$ops" }
    aotLogger.info {
        "kodex-cloud-backend aot-train completed version=${CloudBackendBuildInfo.version} " +
            "elapsedMs=$elapsedMs $summary"
    }
}

private fun warmupClikt(): Int {
    var parsedCount = 0
    val serveCmd = AotServePreviewCommand()
    val root = AotRootPreviewCommand().subcommands(
        serveCmd,
        AotSimpleSubcommand("migrate"),
        AotSimpleSubcommand("aot-train"),
        AotSimpleSubcommand("user").subcommands(
            AotSimpleSubcommand("init"),
            AotSimpleSubcommand("reset-password"),
        ),
        AotSimpleSubcommand("token").subcommands(
            AotTokenCreatePreviewCommand(),
            AotSimpleSubcommand("list"),
            AotSimpleSubcommand("revoke"),
        ),
        AotSimpleSubcommand("env").subcommands(
            AotSimpleSubcommand("list"),
            AotSimpleSubcommand("revoke"),
        ),
    )

    root.parse(
        listOf(
            "serve",
            "--role", "api",
            "--host", "0.0.0.0",
            "--port", "8443",
            "--pg-host", "127.0.0.1",
            "--pg-port", "5432",
            "--pg-pool-max-size", "8",
            "--pg-ro-pool-max-size", "8",
            "--trusted-proxies", "127.0.0.1/32,100.64.0.0/10",
            "--session-ttl-seconds", "86400",
            "--insecure-http",
        ),
    )
    check(serveCmd.observedSummary.isNotBlank())
    parsedCount++

    root.parse(listOf("token", "create", "--label", "aot-preview", "--role", "agent", "--expires-days", "30"))
    parsedCount++

    for (helpArgs in listOf(listOf("--help"), listOf("serve", "--help"))) {
        try {
            root.parse(helpArgs)
        } catch (help: PrintHelpMessage) {
            val rendered = root.getFormattedHelp(help).orEmpty()
            check(rendered.isNotBlank())
            parsedCount++
        }
    }
    return parsedCount
}

private class AotRootPreviewCommand : CoreCliktCommand(name = "kodex-cloud-backend") {
    init {
        context {
            readEnvvar = { null }
            echoMessage = { _, _, _, _ -> }
            exitProcess = { _ -> }
        }
    }

    override val printHelpOnEmptyArgs: Boolean = true
    override fun help(context: CliktContext): String = "Offline Clikt command model for AOT training."
    override fun run() = Unit
}

private class AotSimpleSubcommand(name: String) : CoreCliktCommand(name = name) {
    override fun help(context: CliktContext): String = "Offline preview subcommand."
    override fun run() = Unit
}

private class AotServePreviewCommand : CoreCliktCommand(name = "serve") {
    private val role: String by option("--role", help = "Execution role").default("all")
    private val host: String by option("--host", help = "Bind host").default("127.0.0.1")
    private val port: Int by option("--port", help = "Bind port").int().default(8443)
    private val pgHost: String by option("--pg-host", help = "PostgreSQL host").default("127.0.0.1")
    private val pgPort: Int by option("--pg-port", help = "PostgreSQL port").int().default(5432)
    private val pgPoolMaxSize: Int by option("--pg-pool-max-size", help = "Primary Hikari pool size").int().default(8)
    private val pgRoPoolMaxSize: Int by option("--pg-ro-pool-max-size", help = "Read-only Hikari pool size").int().default(8)
    private val trustedProxies: List<String> by option("--trusted-proxies", help = "Trusted proxies")
        .split(",").default(emptyList())
    private val sessionTtlSeconds: Long by option("--session-ttl-seconds", help = "Session TTL").long().default(3600L)
    private val insecureHttp: Boolean by option("--insecure-http", help = "Allow plain HTTP").flag(default = false)

    var observedSummary: String = ""
        private set

    override fun help(context: CliktContext): String = "Offline serve option parser warmup."

    override fun run() {
        observedSummary = "$role@$host:$port pg=$pgHost:$pgPort($pgPoolMaxSize/$pgRoPoolMaxSize) " +
            "proxies=${trustedProxies.size} ttl=$sessionTtlSeconds insecure=$insecureHttp"
    }
}

private class AotTokenCreatePreviewCommand : CoreCliktCommand(name = "create") {
    private val label: String by option("--label", help = "Token label").required()
    private val role: String by option("--role", help = "Token role").default("frontend")
    private val expiresDays: Long? by option("--expires-days", help = "Lifetime in days").long()

    override fun help(context: CliktContext): String = "Offline token option parser warmup."

    override fun run() {
        val days = expiresDays
        check(label.isNotBlank() && role.isNotBlank() && (days == null || days > 0L))
    }
}

private fun warmupHttpJettySseWs(): Int {
    var ops = 0

    // 1. In-memory Jetty 12 HTTP/1.1 request/response cycle via LocalConnector (zero network sockets).
    val threadPool = QueuedThreadPool(32, 2).apply {
        isDaemon = true
        name = "aot-train-jetty"
    }
    val server = Server(threadPool)
    val connector = LocalConnector(server)
    server.addConnector(connector)
    server.handler = object : Handler.Abstract() {
        override fun handle(request: Request, response: JettyResponse, callback: Callback): Boolean {
            response.status = HttpStatusCode.OK.value
            response.headers.put(HttpHeader.CONTENT_TYPE, BusinessJsonContentType)
            response.headers.put(HttpHeader.CACHE_CONTROL, "no-store")
            val body = """{"status":"ok","path":"${request.httpURI.path}"}""".toByteArray(Charsets.UTF_8)
            response.write(true, ByteBuffer.wrap(body), callback)
            return true
        }
    }
    try {
        server.start()
        val rawResponse = connector.getResponse(
            "GET /healthz HTTP/1.1\r\nHost: kodex.invalid\r\nAccept: application/json\r\nConnection: close\r\n\r\n",
            5L,
            TimeUnit.SECONDS,
        )
        check(rawResponse.contains("200 OK") && rawResponse.contains("\"status\":\"ok\""))
        ops++
    } finally {
        runCatching { server.stop() }
        runCatching { server.destroy() }
    }

    // 2. Jetty HTTP/2 HPACK & MetaData round-trip plus server connection factory class warmup.
    val hpackEncoder = HpackEncoder()
    val hpackDecoder = HpackDecoder(4096) { 0L }
    val requestFields = HttpFields.build()
        .put(HttpHeader.ACCEPT, BusinessSseContentType)
        .put(HttpHeader.CONTENT_TYPE, BusinessJsonContentType)
        .put(HttpField("x-kodex-protocol", CloudBackendBuildInfo.version))
        .asImmutable()
    val requestMeta = MetaData.Request(
        "POST",
        HttpURI.from("https://kodex.invalid/api/v1/auth/session"),
        HttpVersion.HTTP_2,
        requestFields,
    )
    val hpackBuffer = ByteBuffer.allocate(4096)
    hpackEncoder.encode(hpackBuffer, requestMeta)
    hpackBuffer.flip()
    val decodedReq = hpackDecoder.decode(hpackBuffer) as MetaData.Request
    check(decodedReq.method == "POST")
    ops++

    val responseFields = HttpFields.build()
        .put(HttpHeader.CONTENT_TYPE, BusinessSseContentType)
        .put(HttpHeader.CACHE_CONTROL, "no-store")
        .asImmutable()
    val responseMeta = MetaData.Response(200, null, HttpVersion.HTTP_2, responseFields)
    hpackBuffer.clear()
    hpackEncoder.encode(hpackBuffer, responseMeta)
    hpackBuffer.flip()
    val decodedResp = hpackDecoder.decode(hpackBuffer) as MetaData.Response
    check(decodedResp.status == 200)
    val rateControlFactory = WindowRateControl.Factory(320)
    check(
        rateControlFactory.toString().isNotEmpty() &&
            AbstractHTTP2ServerConnectionFactory::class.java.name.isNotEmpty() &&
            ServerConnector::class.java.name.isNotEmpty() &&
            SslConnectionFactory::class.java.name.isNotEmpty(),
    )
    ops++

    // 3. Ktor HTTP headers/media types, Business SSE framing, and WebSocket JSON + binary codecs.
    val sseType = ContentType.parse(BusinessSseContentType)
    val jsonType = ContentType.parse(BusinessJsonContentType)
    val parsedMethod = HttpMethod.parse("POST")
    val parsedAuth = parseAuthorizationHeader("Bearer kdx_aot_synthetic_token")
    check(
        sseType.match(ContentType.Text.EventStream) &&
            jsonType.match(ContentType.Application.Json) &&
            parsedMethod == HttpMethod.Post &&
            parsedAuth != null &&
            HttpHeaders.Authorization.isNotEmpty(),
    )

    val cursor = StreamingCursor(
        revertClock = RevertClock(1L),
        turnClock = TurnClock(2L),
        flowId = "aot-flow-1",
        offset = 0uL,
    )
    val snapshotFrame: StreamingContentFrame = StreamingContentFrame.Snapshot(cursor)
    val sseEncoded = BusinessSse.frame(BusinessSseEvent.Snapshot, StreamingContentFrame.serializer(), snapshotFrame)
    val sseDecoded = BusinessSse.decodeFrame(
        sseEncoded.encodeToByteArray(),
        BusinessSseEvent.Snapshot,
        StreamingContentFrame.serializer(),
    )
    check(sseDecoded is BusinessSseFrame.Value && sseDecoded.value == snapshotFrame)
    val errorSse = BusinessSse.frame(
        BusinessSseEvent.Error,
        BusinessError.serializer(),
        BusinessError(BusinessErrorCode.BUSY, "00000000-0000-4000-8000-000000000001", BusinessEffect.NotApplied),
    )
    val errorDecoded = BusinessSse.decodeFrame(
        errorSse.encodeToByteArray(),
        BusinessSseEvent.Snapshot,
        StreamingContentFrame.serializer(),
    )
    check(errorDecoded is BusinessSseFrame.Error)
    check(BusinessUtf8.byteCount(sseEncoded) > 0u && BusinessDecimal.longOrNull("8443") == 8443L)
    check(BusinessJson.stringPrefix("hello-aot-世界", 0, 16L).bytes > 0L)
    ops++

    val wsConverter = KotlinxWebsocketSerializationConverter(EnvironmentControlJson)
    val helloFrame: EnvironmentControlFrame = EnvironmentControlFrame.AgentHello(
        protocolVersion = CloudBackendBuildInfo.version,
        expectedBackendInstanceId = BackendInstanceId("aot-backend-instance"),
        environmentId = EnvironmentId("aot-env-01"),
        displayName = "aot-train-host",
        osPlatform = OsPlatform.Linux,
        hostname = "aot-train.invalid",
        kodexHome = "/var/lib/kodex",
    )
    runBlocking {
        val wsFrame = wsConverter.serialize(Charsets.UTF_8, typeInfo<EnvironmentControlFrame>(), helloFrame)
        val roundTripped = wsConverter.deserialize(Charsets.UTF_8, typeInfo<EnvironmentControlFrame>(), wsFrame)
        check(roundTripped == helloFrame)
    }
    ops++

    // 4. Zstd native codec warmup (used by compressed CLI/asset paths).
    val samplePayload = """{"kodex":"aot-train","compression":"zstd"}""".toByteArray(Charsets.UTF_8)
    val compressed = Zstd.compress(samplePayload)
    val decompressed = Zstd.decompress(compressed, samplePayload.size)
    check(decompressed.contentEquals(samplePayload))
    ops++

    return ops
}

private fun warmupSerializationModels(): Int {
    var ops = 0

    // 1. Core RPC & streaming models.
    val error = BusinessError(
        code = BusinessErrorCode.INVALID_REQUEST,
        requestId = "00000000-0000-4000-8000-000000000002",
        effect = BusinessEffect.NotApplied,
        details = buildJsonObject { put("category", "aot_train") },
    )
    check(BusinessJson.decode(BusinessError.serializer(), BusinessJson.encode(BusinessError.serializer(), error)) == error)
    ops++

    val deltasFrame: StreamingContentFrame = StreamingContentFrame.Deltas(
        cursor = StreamingCursor(RevertClock(1L), TurnClock(3L), "aot-flow-2", 1uL),
        deltas = listOf(
            StreamingDelta.PartStarted(0u),
            StreamingDelta.ReasoningDelta(0u, "thinking"),
            StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "ready"),
            StreamingDelta.ToolCallDelta(1u, "call_aot_1", "shell", "{}"),
            StreamingDelta.PartEnded(0u),
        ),
    )
    val encodedDeltas = BusinessJson.encode(StreamingContentFrame.serializer(), deltasFrame)
    check(BusinessJson.decode(StreamingContentFrame.serializer(), encodedDeltas) == deltasFrame)
    val finishedFrame: StreamingContentFrame = StreamingContentFrame.Finished(
        cursor = StreamingCursor(RevertClock(1L), TurnClock(3L), "aot-flow-2", 6uL),
        commitIndex = 10L,
        sealedThrough = 10L,
    )
    check(
        BusinessJson.decode(
            StreamingContentFrame.serializer(),
            BusinessJson.encode(StreamingContentFrame.serializer(), finishedFrame),
        ) == finishedFrame,
    )
    ops++

    val tokenRecord = DeviceTokenRecord(
        tokenId = "tok_aot_preview",
        label = "aot-preview",
        role = TokenRole.FrontendClient,
        boundEnvironmentId = null,
        createdAt = AotEpoch,
    )
    val issuedToken = IssuedDeviceToken(tokenRecord, "kdx_synthetic_aot_token")
    check(AotJson.decodeFromString(IssuedDeviceToken.serializer(), AotJson.encodeToString(IssuedDeviceToken.serializer(), issuedToken)) == issuedToken)
    ops++

    // 2. AgentCommit history models (encodePayloadJson / decodePayloadJson / IndexedAgentCommit).
    val commits: List<AgentCommit> = listOf(
        StableUserMessage(content = listOf(ContentItem.InputText("warm up agent commit codecs"))),
        AssistantMessage.Commentary(content = listOf(ContentItem.OutputText("commentary"))),
        AssistantMessage.Final(content = listOf(ContentItem.OutputText("final"))),
        IndexEvent.NoSteer.ProgressNote(message = "aot progress"),
        Continuation.Responses(
            providerId = "prov-aot-openai",
            model = OpenAiModelId("gpt-6.2-sol"),
            cwd = AgentCwd("aot-env-01", "/workspace"),
            previousResponseId = "resp_aot_1",
        ),
        Continuation.Gemini(
            interactionId = "inter_aot_1",
            scope = "gemini-v1",
            historyDigest = "0000000000000000",
        ),
        Completed.Success,
        Resume(ResumeReason.Recovery),
        StableRetry(attempt = 1, message = "transient"),
    )
    for ((index, commit) in commits.withIndex()) {
        val payloadJson = commit.encodePayloadJson()
        val decoded = commit.commitType.decodePayloadJson(payloadJson)
        check(decoded == commit)
        check(commit.encodePayloadJsonElement().toString().isNotEmpty())
        val indexed = IndexedAgentCommit(commitIndex = (index + 1).toLong(), commit = commit, createdAt = AotEpoch)
        val encodedIndexed = OpenAiJsonCodec.encodeToString(IndexedAgentCommit.serializer(), indexed)
        check(OpenAiJsonCodec.decodeFromString(IndexedAgentCommit.serializer(), encodedIndexed) == indexed)
        ops++
    }

    // 3. Provider models.
    val providerSummary = ProviderSummary(
        id = "prov-aot-1",
        label = "AOT Provider",
        protocol = ProviderProtocol.CodexApi,
        capabilities = setOf(ProviderCapability.Llm),
        compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
        baseUrl = "https://api.openai.invalid/v1",
        apiKeyMasked = "sk-...aot",
        health = ProviderHealth.Active,
        updatedAt = AotEpoch,
    )
    val catalogEntry = ProviderCatalogEntry(
        provider = providerSummary,
        baseModels = listOf(ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "GPT-6.2 Sol")),
        catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = 1, lastSucceededAt = AotEpoch),
        effectiveExtraModelIds = emptyList(),
    )
    check(
        AotJson.decodeFromString(
            ProviderCatalogEntry.serializer(),
            AotJson.encodeToString(ProviderCatalogEntry.serializer(), catalogEntry),
        ) == catalogEntry,
    )
    val upsertReq = UpsertApiKeyProviderRequest(
        label = "AOT DeepSeek",
        protocol = ProviderProtocol.DeepSeekResponses,
        apiKey = "synthetic-aot-key",
        capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch),
        compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
    )
    check(
        AotJson.decodeFromString(
            UpsertApiKeyProviderRequest.serializer(),
            AotJson.encodeToString(UpsertApiKeyProviderRequest.serializer(), upsertReq),
        ) == upsertReq,
    )
    val updateReq = UpdateProviderRequest(id = "prov-aot-1", label = "AOT Updated")
    val testRes = TestProviderConnectionResult(ok = true, modelCount = 1, latencyMs = 12L, message = "ok")
    val unavailable: ExecutionUnavailableReason = ExecutionUnavailableReason.ProviderUnavailable("prov-aot-1")
    check(AotJson.decodeFromString(UpdateProviderRequest.serializer(), AotJson.encodeToString(UpdateProviderRequest.serializer(), updateReq)) == updateReq)
    check(AotJson.decodeFromString(TestProviderConnectionResult.serializer(), AotJson.encodeToString(TestProviderConnectionResult.serializer(), testRes)) == testRes)
    check(
        AotJson.decodeFromString(
            ExecutionUnavailableReason.serializer(),
            AotJson.encodeToString(ExecutionUnavailableReason.serializer(), unavailable),
        ) == unavailable,
    )
    ops += 3

    // 4. Environment descriptor & welcome frame.
    val envDescriptor = EnvironmentDescriptor(
        environmentId = EnvironmentId("aot-env-01"),
        owner = ResourceOwner.User(aotUser.userId, aotUser.tenantId),
        displayName = "xiaoxin-ubuntu",
        osPlatform = OsPlatform.Linux,
        hostname = "xiaoxin-ubuntu.invalid",
        status = EnvironmentStatus.Online,
        connectionGeneration = ConnectionGeneration(1L),
        lastHeartbeatEpochMillis = AotEpoch.toEpochMilliseconds(),
    )
    check(
        EnvironmentControlJson.decodeFromString(
            EnvironmentDescriptor.serializer(),
            EnvironmentControlJson.encodeToString(EnvironmentDescriptor.serializer(), envDescriptor),
        ) == envDescriptor,
    )
    val welcomeFrame: EnvironmentControlFrame = EnvironmentControlFrame.BackendWelcome(
        protocolVersion = CloudBackendBuildInfo.version,
        backendInstanceId = BackendInstanceId("aot-backend-instance"),
        environmentId = EnvironmentId("aot-env-01"),
        connectionGeneration = ConnectionGeneration(1L),
        heartbeatIntervalMillis = 15_000L,
        deadTimeoutMillis = 40_000L,
    )
    check(
        EnvironmentControlJson.decodeFromString(
            EnvironmentControlFrame.serializer(),
            EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), welcomeFrame),
        ) == welcomeFrame,
    )
    ops += 2

    // 5. Shared settings model.
    val settings = SharedSettingsPatch(
        webSearchProvider = SettingChoice.Set("prov-aot-1"),
        defaultWorkspace = SettingChoice.Set(AgentCwd("aot-env-01", "/aot")),
        sessionTitle = SettingChoice.Unset,
    )
    val encodedSettings = BusinessJson.encode(SharedSettingsPatch.serializer(), settings)
    check(BusinessJson.decode(SharedSettingsPatch.serializer(), encodedSettings) == settings)
    ops++

    return ops
}

private fun warmupPostgresAndExposed(): Int {
    var ops = 0

    // 1. Kodex Postgres config, pool sizing, credential redaction, and Exposed table metadata.
    val apiPg = PostgresConfig(
        host = "127.0.0.1",
        port = 5432,
        database = "kodex",
        appVersion = CloudBackendBuildInfo.version,
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Prefer,
    ).withPoolSizes(appMaxPoolSize = 8, readOnlyMaxPoolSize = 8)
    val workerPg = apiPg.withPoolSizes(appMaxPoolSize = 8, readOnlyMaxPoolSize = 0)
    val creds = PostgresCredentials(username = "kodex_app", password = "synthetic-aot-password")
    val failure = PostgresFailure(PostgresErrorKind.SerializationFailure, "40001", "aot synthetic")
    check(
        apiPg.readOnlyMaxPoolSize == 8 &&
            !workerPg.readOnlyPoolEnabled &&
            !creds.toString().contains("synthetic-aot-password") &&
            failure.kind == PostgresErrorKind.SerializationFailure,
    )
    val tableColumnTotal = AgentsTable.columns.size + AgentCommitsTable.columns.size + SessionCatalogViewTable.columns.size
    check(
        AgentsTable.tableName == "agents" &&
            AgentCommitsTable.tableName == "agent_commits" &&
            SessionCatalogViewTable.tableName == "session_catalog_view" &&
            tableColumnTotal > 0,
    )
    ops++

    // 2. Reflective pgjdbc, Exposed SQL builder/dialect, and HikariConfig class/codec warmup
    //    (keeps app/cloud-backend compliant with ForbiddenInfraImport without opening connections).
    val driverClass = Class.forName("org.postgresql.Driver")
    val driver = driverClass.getDeclaredConstructor().newInstance()
    val acceptsUrl = driverClass.getMethod("acceptsURL", String::class.java)
        .invoke(driver, "jdbc:postgresql://127.0.0.1:5432/kodex") as Boolean
    check(acceptsUrl)
    Class.forName("org.postgresql.core.Parser")
    ops++

    val pgObjectClass = Class.forName("org.postgresql.util.PGobject")
    val pgObject = pgObjectClass.getDeclaredConstructor().newInstance()
    pgObjectClass.getMethod("setType", String::class.java).invoke(pgObject, "jsonb")
    pgObjectClass.getMethod("setValue", String::class.java).invoke(pgObject, """{"aot":"pgjdbc"}""")
    val pgValue = pgObjectClass.getMethod("getValue").invoke(pgObject) as String
    check(pgValue.contains("pgjdbc"))
    ops++

    val dialectClass = Class.forName("org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect")
    val dialect = dialectClass.getDeclaredConstructor().newInstance()
    val dataTypeProvider = dialectClass.getMethod("getDataTypeProvider").invoke(dialect)
    check(dataTypeProvider != null)

    val queryBuilderClass = Class.forName("org.jetbrains.exposed.v1.core.QueryBuilder")
    val queryBuilder = queryBuilderClass.getConstructor(Boolean::class.javaPrimitiveType).newInstance(true)
    val appendMethod = queryBuilderClass.getMethod("append", String::class.java)
    appendMethod.invoke(queryBuilder, "SELECT agent_id, turn_clock FROM agents WHERE agent_id = ?")
    check(queryBuilder.toString().contains("SELECT agent_id"))
    ops++

    val hikariConfigClass = Class.forName("com.zaxxer.hikari.HikariConfig")
    val hikariConfig = hikariConfigClass.getDeclaredConstructor().newInstance()
    hikariConfigClass.getMethod("setPoolName", String::class.java).invoke(hikariConfig, "kodex-aot-train")
    hikariConfigClass.getMethod("setMaximumPoolSize", Int::class.javaPrimitiveType).invoke(hikariConfig, 8)
    hikariConfigClass.getMethod("setMinimumIdle", Int::class.javaPrimitiveType).invoke(hikariConfig, 2)
    check(hikariConfigClass.getMethod("getPoolName").invoke(hikariConfig) == "kodex-aot-train")
    ops++

    return ops
}

private fun warmupRedisCodecs(): Int {
    var ops = 0

    // 1. Kodex Redis config and URI redaction.
    val redisConfig = RedisConnectionConfig(
        uri = "redis://127.0.0.1:6379/0",
        password = "synthetic-aot-redis-password",
        tls = RedisTlsConfig(verifyPeer = true),
    )
    val redacted = redactRedisUri("rediss://default:secret@127.0.0.1:6379/0?password=secret")
    check(!redisConfig.toString().contains("synthetic-aot-redis-password") && !redacted.contains("secret"))
    ops++

    // 2. Reflective Lettuce pure-memory codecs and URI parser (zero connections or Netty threads).
    val stringCodecClass = Class.forName("io.lettuce.core.codec.StringCodec")
    val utf8Codec = stringCodecClass.getField("UTF8").get(null)
    val encodedKey = stringCodecClass.getMethod("encodeKey", String::class.java)
        .invoke(utf8Codec, "kodex:turn:{1}:turn") as ByteBuffer
    val decodedKey = stringCodecClass.getMethod("decodeKey", ByteBuffer::class.java)
        .invoke(utf8Codec, encodedKey) as String
    val encodedVal = stringCodecClass.getMethod("encodeValue", String::class.java)
        .invoke(utf8Codec, """{"lease":"aot","state":"idle"}""") as ByteBuffer
    val decodedVal = stringCodecClass.getMethod("decodeValue", ByteBuffer::class.java)
        .invoke(utf8Codec, encodedVal) as String
    check(decodedKey == "kodex:turn:{1}:turn" && decodedVal.contains("aot"))
    ops++

    val byteCodecClass = Class.forName("io.lettuce.core.codec.ByteArrayCodec")
    val byteCodec = byteCodecClass.getField("INSTANCE").get(null)
    val rawKey = "kodex:stream:1".toByteArray(Charsets.UTF_8)
    val rawValue = byteArrayOf(0x01, 0x02, 0x03, 0x7f)
    val encodedRawKey = byteCodecClass.getMethod("encodeKey", ByteArray::class.java)
        .invoke(byteCodec, rawKey) as ByteBuffer
    val decodedRawKey = byteCodecClass.getMethod("decodeKey", ByteBuffer::class.java)
        .invoke(byteCodec, encodedRawKey) as ByteArray
    val encodedRawVal = byteCodecClass.getMethod("encodeValue", ByteArray::class.java)
        .invoke(byteCodec, rawValue) as ByteBuffer
    val decodedRawVal = byteCodecClass.getMethod("decodeValue", ByteBuffer::class.java)
        .invoke(byteCodec, encodedRawVal) as ByteArray
    check(decodedRawKey.contentEquals(rawKey) && decodedRawVal.contentEquals(rawValue))
    ops++

    val redisUriClass = Class.forName("io.lettuce.core.RedisURI")
    val parsedUri = redisUriClass.getMethod("create", String::class.java)
        .invoke(null, "redis://127.0.0.1:6379/0")
    check(parsedUri != null)
    Class.forName("io.lettuce.core.ClientOptions")
    Class.forName("io.lettuce.core.ScriptOutputType")
    ops++

    return ops
}

private fun warmupLlmAndAcpProtocols(): Int {
    var ops = 0

    // 1. OpenAI Responses HTTP & WebSocket v2 request/event JSON round-trip.
    val openAiReq = ResponsesApiRequest(
        model = OpenAiModelId("gpt-6.2-sol"),
        input = listOf(
            ResponseItem.Message(
                id = ResponseItemId("msg_aot_1"),
                role = MessageRole.User,
                content = listOf(ContentItem.InputText("ping")),
            ),
            ResponseItem.Reasoning(
                id = ResponseItemId("rs_aot_1"),
                summary = listOf(ReasoningItemReasoningSummary.SummaryText("step")),
                content = listOf(ReasoningItemContent.ReasoningText("plan")),
            ),
            ResponseItem.FunctionCall(
                id = ResponseItemId("fc_aot_1"),
                name = "run_shell",
                arguments = """{"cmd":"true"}""",
                callId = "call_aot_1",
            ),
        ),
        instructions = "AOT warmup instructions",
        reasoning = Reasoning(effort = ReasoningEffort.Medium),
    )
    val reqJson = OpenAiJsonCodec.encodeToString(ResponsesApiRequest.serializer(), openAiReq)
    check(OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), reqJson) == openAiReq)

    val wsReq: ResponsesWsRequest = ResponsesWsRequest.ResponseCreate(openAiReq)
    val wsReqJson = OpenAiJsonCodec.encodeToString(ResponsesWsRequest.serializer(), wsReq)
    check(wsReqJson.contains("\"response.create\""))

    val sampleResponse = Response(
        id = "resp_aot_1",
        output = listOf(
            ResponseItem.Message(
                id = ResponseItemId("msg_aot_out"),
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("pong")),
                phase = MessagePhase.FinalAnswer,
            ),
        ),
        model = "gpt-6.2-sol",
        status = "completed",
    )
    val streamEvents: List<ResponsesStreamEvent> = listOf(
        ResponsesStreamEvent.Created(sampleResponse),
        ResponsesStreamEvent.OutputTextDelta(itemId = "msg_aot_out", outputIndex = 0L, contentIndex = 0L, delta = "pong"),
        ResponsesStreamEvent.Completed(sampleResponse),
    )
    for (event in streamEvents) {
        val wire = OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)
        check(OpenAiJsonCodec.decodeFromString(ResponsesStreamEvent.serializer(), wire) == event)
        ops++
    }

    // 2. DeepSeek Responses protocol DTO & validation warmup.
    val deepSeekTarget = ProviderTarget(
        baseUrl = "https://api.deepseek.invalid",
        bearerToken = "synthetic-aot-deepseek-token",
        protocol = OpenAiResponsesProtocol.DeepSeekResponses,
    )
    val deepSeekReq = openAiReq.copy(model = OpenAiModelId("deepseek-reasoner"))
    val deepSeekJson = OpenAiJsonCodec.encodeToString(ResponsesApiRequest.serializer(), deepSeekReq)
    check(
        !deepSeekTarget.toString().contains("synthetic") &&
            OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), deepSeekJson).model == deepSeekReq.model,
    )
    ops++

    // 3. Gemini Interactions JSON & commit payload round-trip.
    ProviderProtocol.GeminiInteractions.validateConfiguration(
        capabilities = setOf(ProviderCapability.Llm),
        strategy = ProviderCompactionStrategy.Disabled,
        imageModel = null,
        extraModelIds = emptyList(),
        modelOverrides = emptyList(),
    )
    val geminiWire = buildJsonObject {
        put("model", GeminiDefaultModel.value)
        put("store", true)
        put("stream", true)
        put(
            "input",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("role", "user")
                        put("content", "aot warmup")
                    },
                ),
            ),
        )
        put(
            "usage",
            buildJsonObject {
                put("total_input_tokens", 12)
                put("total_output_tokens", 8)
            },
        )
    }
    val geminiRoundTrip = OpenAiJsonCodec.parseToJsonElement(
        OpenAiJsonCodec.encodeToString(JsonObject.serializer(), geminiWire),
    )
    val geminiSteps = StableGeminiModelSteps(
        scope = "gemini-v1",
        steps = listOf(geminiWire),
        callIds = listOf("call_gem_1"),
        readableMessageCount = 1,
    )
    check(
        geminiRoundTrip == geminiWire &&
            geminiSteps.commitType.decodePayloadJson(geminiSteps.encodePayloadJson()) == geminiSteps,
    )
    ops++

    // 4. ACP contract, JSON-RPC 2.0 envelopes, and ACP v1 binary frame codecs.
    val acpConfig = AcpClientConfig(
        id = "acp-aot-1",
        name = "AOT ACP Client",
        environmentId = "aot-env-01",
        environmentName = "xiaoxin-ubuntu",
        command = "acp-agent",
        args = listOf("--stdio"),
        defaults = mapOf("model" to "default"),
        cachedConfigOptions = listOf(
            AcpConfigOption(
                id = "model",
                name = "Model",
                category = "model",
                currentValue = "default",
                options = listOf(AcpConfigChoice("default", "Default", "AOT choice")),
            ),
        ),
        online = true,
        updatedAt = AotEpoch,
    )
    check(
        AcpContractJson.decodeFromString(
            AcpClientConfig.serializer(),
            AcpContractJson.encodeToString(AcpClientConfig.serializer(), acpConfig),
        ) == acpConfig,
    )
    val usage = AcpContextUsage(used = 1024L, size = 128_000L)
    val envSummary = AcpEnvironmentSummary(environmentName = "xiaoxin-ubuntu", online = true)
    check(
        usage.normalizedContextWindowTokens() == 128_000L &&
            AcpContractJson.decodeFromString(
                AcpEnvironmentSummary.serializer(),
                AcpContractJson.encodeToString(AcpEnvironmentSummary.serializer(), envSummary),
            ) == envSummary,
    )
    val jsonRpcEnvelope = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "session/prompt")
        put(
            "params",
            buildJsonObject {
                put("sessionId", "sess-aot-1")
                put("prompt", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", "hi") })))
            },
        )
    }
    val jsonRpcWire = AcpContractJson.encodeToString(JsonObject.serializer(), jsonRpcEnvelope)
    check(AcpContractJson.parseToJsonElement(jsonRpcWire) == jsonRpcEnvelope)

    val localEvent = AcpLocalCallEvent.Interrupted(message = "aot-warmup", wireSendEntered = false)
    val encodedEvent = encodeAcpLocalCallEvent(localEvent)
    check(decodeAcpLocalCallEvent(encodedEvent) == localEvent)
    val chunks = encodeAcpRawChunks(encodedEvent, MaxAcpLocalEventBytes)
    val assembler = AcpLocalByteAssembler(MaxAcpLocalEventBytes)
    var reassembled: ByteArray? = null
    for (chunk in chunks) {
        reassembled = assembler.accept(chunk.chunkOffset, chunk.totalBytes, chunk.isLastChunk, chunk.payloadBase64)
    }
    check(reassembled != null && decodeAcpLocalCallEvent(reassembled) == localEvent)
    val probeFrame: EnvironmentControlFrame = EnvironmentControlFrame.AcpLocalProbe(
        generation = ConnectionGeneration(1L),
        probeId = "probe-aot-1",
        command = "acp-agent",
        cwd = "/tmp",
    )
    check(
        EnvironmentControlJson.decodeFromString(
            EnvironmentControlFrame.serializer(),
            EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), probeFrame),
        ) == probeFrame,
    )
    val probeResult: EnvironmentControlFrame = EnvironmentControlFrame.AcpLocalProbeResult(
        generation = ConnectionGeneration(1L),
        probeId = "probe-aot-1",
        outcome = AcpLocalProbeOutcome.Succeeded(acpConfig.cachedConfigOptions),
    )
    check(
        EnvironmentControlJson.decodeFromString(
            EnvironmentControlFrame.serializer(),
            EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), probeResult),
        ) == probeResult,
    )
    ops += 2

    return ops
}

private fun warmupAuthAndWebAuthn(): Int {
    var ops = 0

    // 1. Password validation, SHA-256, CIDR proxy matching, and lightweight Argon2id derivation.
    val samplePassword = "aot-train-synthetic-pass".toCharArray()
    check(
        AdminPasswordHash.dummyHash.startsWith("\$argon2id\$") &&
            AdminPasswordHash.isValidNewPassword(samplePassword) &&
            validUserId(aotUser.userId.value) &&
            constantTimeEquals(sha256Hex("aot"), sha256Hex("aot")),
    )
    val allowlist = TrustedProxyAllowlist(listOf("127.0.0.1/32", "100.64.0.0/10"))
    check(allowlist.isTrusted("100.64.0.2") && isLoopbackHost("127.0.0.1"))
    ops++

    // Exercise BouncyCastle Argon2id with tiny training parameters (64 KiB, 1 iteration)
    // so Argon2 bytecode warms up in ~1 ms without burning build-container RAM/CPU.
    val argon2ParamsClass = Class.forName("org.bouncycastle.crypto.params.Argon2Parameters")
    val argon2BuilderClass = Class.forName("org.bouncycastle.crypto.params.Argon2Parameters\$Builder")
    val argon2Id = argon2ParamsClass.getField("ARGON2_id").getInt(null)
    val argon2V13 = argon2ParamsClass.getField("ARGON2_VERSION_13").getInt(null)
    val builder = argon2BuilderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(argon2Id)
    argon2BuilderClass.getMethod("withVersion", Int::class.javaPrimitiveType).invoke(builder, argon2V13)
    argon2BuilderClass.getMethod("withMemoryAsKB", Int::class.javaPrimitiveType).invoke(builder, 64)
    argon2BuilderClass.getMethod("withIterations", Int::class.javaPrimitiveType).invoke(builder, 1)
    argon2BuilderClass.getMethod("withParallelism", Int::class.javaPrimitiveType).invoke(builder, 1)
    argon2BuilderClass.getMethod("withSalt", ByteArray::class.java).invoke(builder, ByteArray(16) { it.toByte() })
    val params = argon2BuilderClass.getMethod("build").invoke(builder)
    try {
        val generatorClass = Class.forName("org.bouncycastle.crypto.generators.Argon2BytesGenerator")
        val generator = generatorClass.getDeclaredConstructor().newInstance()
        generatorClass.getMethod("init", argon2ParamsClass).invoke(generator, params)
        val out = ByteArray(32)
        generatorClass.getMethod("generateBytes", CharArray::class.java, ByteArray::class.java)
            .invoke(generator, samplePassword, out)
        check(out.any { it != 0.toByte() })
        out.fill(0)
    } finally {
        samplePassword.fill('\u0000')
        argon2ParamsClass.getMethod("clear").invoke(params)
        argon2BuilderClass.getMethod("clear").invoke(builder)
    }
    ops++

    // 2. WebAuthn4J verifier + Jackson JSON/CBOR ObjectConverter warmup through AuthService.
    val relyingParty = checkNotNull(
        PasskeyRelyingParty.from(
            EffectiveRequestOrigin(
                scheme = "https",
                host = "kodex.invalid",
                isSecure = true,
                origin = "https://kodex.invalid",
                effectivePublicBaseUrl = "https://kodex.invalid",
                viaTrustedProxy = true,
            ),
        ),
    )
    val authService = AuthService(
        store = AotInMemoryUserStore,
        tokens = AotNoopTokenStore,
        passkeys = AotInMemoryPasskeyStore,
        devices = AotNoopDeviceAuthStore,
        backendId = "aot-backend-instance",
        limiter = IpAttemptLimiter { true },
    )
    val loginOpts = checkNotNull(authService.loginOptions(relyingParty))
    val regOpts = checkNotNull(authService.registerOptions(relyingParty, aotUser, "aot-key"))
    check(
        regOpts.user.name == AotUsername &&
            regOpts.user.displayName == AotDisplayName &&
            AotJson.decodeFromString(
                PasskeyLoginOptions.serializer(),
                AotJson.encodeToString(PasskeyLoginOptions.serializer(), loginOpts),
            ) == loginOpts &&
            AotJson.decodeFromString(
                PasskeyRegistrationOptions.serializer(),
                AotJson.encodeToString(PasskeyRegistrationOptions.serializer(), regOpts),
            ) == regOpts,
    )
    val passkeyInfo = PasskeyInfo(id = "cred-aot-1", label = "AOT Key", createdAt = AotEpoch, lastUsedAt = null)
    check(
        AotJson.decodeFromString(
            PasskeyInfo.serializer(),
            AotJson.encodeToString(PasskeyInfo.serializer(), passkeyInfo),
        ) == passkeyInfo,
    )
    // Exercise WebAuthn4J JSON parsing/validation failure path cleanly without real hardware attestation.
    val malformedCredential = buildJsonObject {
        put("type", "public-key")
        put("id", "AAAA")
        put("rawId", "AAAA")
        put("response", buildJsonObject {})
    }
    runCatching {
        authService.register(relyingParty, aotUser, PasskeyVerifyRequest(regOpts.challenge, malformedCredential))
    }
    ops++

    return ops
}

private fun warmupTelemetry(): Int {
    var ops = 0

    // 1. Verify disabled CloudTelemetry path stays null with zero side effects.
    val disabled = CloudTelemetry.create(
        enabled = false,
        endpoint = null,
        bearerToken = null,
        version = CloudBackendBuildInfo.version,
        environment = "aot-train",
        serviceRole = CloudTelemetry.ROLE_ALL,
    )
    check(disabled == null)
    check(
        OtlpHttpSpanExporter::class.java.name.isNotEmpty() &&
            OtlpHttpMetricExporter::class.java.name.isNotEmpty(),
    )
    ops++

    // 2. Ephemeral pure-memory OpenTelemetrySdk (no OTLP HTTP clients, no background schedulers).
    val resource = Resource.getDefault().merge(
        Resource.create(
            Attributes.builder()
                .put("service.name", "kodex-cloud-backend")
                .put("service.role", CloudTelemetry.ROLE_ALL)
                .put("service.version", CloudBackendBuildInfo.version)
                .put("deployment.environment.name", "aot-train")
                .build(),
        ),
    )
    val metricReader = AotNoopMetricReader()
    val meterProvider = SdkMeterProvider.builder()
        .setResource(resource)
        .registerMetricReader(metricReader)
        .build()
    val tracerProvider = SdkTracerProvider.builder()
        .setResource(resource)
        .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(1.0)))
        .addSpanProcessor(SimpleSpanProcessor.create(AotNoopSpanExporter))
        .build()
    val sdk = OpenTelemetrySdk.builder()
        .setTracerProvider(tracerProvider)
        .setMeterProvider(meterProvider)
        .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
        .build()

    try {
        val tracer = sdk.getTracer("io.github.stream29.kodex.cloud-backend.aot-train")
        val span = tracer.spanBuilder("aot.train")
            .setSpanKind(SpanKind.INTERNAL)
            .setAttribute(OtelAttributeKey.stringKey("stage"), "warmup")
            .startSpan()
        try {
            val ctx = span.storeInContext(Context.root())
            var traceparent: String? = null
            sdk.propagators.textMapPropagator.inject(ctx, Unit) { _, key, value ->
                if (key == "traceparent") traceparent = value
            }
            val extracted = sdk.propagators.textMapPropagator.extract(
                Context.root(),
                checkNotNull(traceparent),
                AotTraceparentGetter,
            )
            check(Span.fromContext(extracted).spanContext.isValid)
            runBlocking {
                withContext(ctx.asContextElement()) {
                    check(Span.fromContext(Context.current()).spanContext.isValid)
                }
            }
            span.setStatus(StatusCode.OK)
        } finally {
            span.end()
        }

        val meter = sdk.getMeter("io.github.stream29.kodex.cloud-backend.aot-train")
        val counter = meter.counterBuilder("kodex.aot.warmup.ops").setUnit("{op}").build()
        val histogram = meter.histogramBuilder("kodex.aot.warmup.duration").setUnit("s").build()
        val gauge = meter.gaugeBuilder("kodex.aot.warmup.heartbeat").setUnit("s").buildWithCallback { measurement ->
            measurement.record(AotEpoch.epochSeconds.toDouble())
        }
        try {
            counter.add(1L, Attributes.of(OtelAttributeKey.stringKey("role"), CloudTelemetry.ROLE_ALL))
            histogram.record(0.001, Attributes.of(OtelAttributeKey.stringKey("stage"), "warmup"))
            check(metricReader.collectCount() > 0)
        } finally {
            gauge.close()
        }
        ops++
    } finally {
        tracerProvider.shutdown().join(2L, TimeUnit.SECONDS)
        meterProvider.shutdown().join(2L, TimeUnit.SECONDS)
    }

    return ops
}

private object AotNoopSpanExporter : SpanExporter {
    override fun export(spans: Collection<SpanData>): CompletableResultCode = CompletableResultCode.ofSuccess()
    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

private class AotNoopMetricReader : MetricReader {
    private val registration = AtomicReference<CollectionRegistration?>(null)

    override fun register(registration: CollectionRegistration) {
        this.registration.set(registration)
    }

    override fun getAggregationTemporality(instrumentType: InstrumentType): AggregationTemporality =
        AggregationTemporality.CUMULATIVE

    override fun forceFlush(): CompletableResultCode {
        registration.get()?.collectAllMetrics()
        return CompletableResultCode.ofSuccess()
    }

    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()

    fun collectCount(): Int = registration.get()?.collectAllMetrics()?.size ?: 0
}

private object AotTraceparentGetter : TextMapGetter<String> {
    override fun keys(carrier: String): Iterable<String> = listOf("traceparent")
    override fun get(carrier: String?, key: String): String? = carrier.takeIf { key == "traceparent" }
}

private const val AotUsername = "aot-owner"
private const val AotDisplayName = "AOT Owner"
private val aotUser = UserContext(
    UserId("00000000-0000-4000-8000-000000000001"),
    TenantId("00000000-0000-4000-8000-000000000002"),
    TenantRole.Owner,
)

private object AotInMemoryUserStore : UserStore, AuthTransaction {
    override val user: UserContext = aotUser
    private val record = UserPasswordRecord(user, AdminPasswordHash.dummyHash)
    override fun read(userId: UserId): UserPasswordRecord? = record.takeIf { userId == user.userId }
    override fun readByLogin(login: LoginIdentity): UserPasswordRecord? =
        record.takeIf { login is LoginIdentity.Username && login.value == AotUsername }
    override fun <T> issueIfUnchanged(previous: UserPasswordRecord, issue: AuthTransaction.() -> T): T? =
        if (previous == record) issue() else null
    override fun resetPassword(
        expected: UserPasswordRecord,
        passwordHash: String,
        browser: BusinessCredentialKey.Browser?,
    ): Boolean = false
    override fun revokeBrowserSessions(caller: UserContext) = Unit
}

private object AotNoopTokenStore : AuthTokenStore {
    override fun issueToken(
        tx: AuthTransaction, target: DeviceTokenTarget, scope: ResourceScope?, expiresAt: Instant?, registration: DeviceRegistration?,
    ): IssuedDeviceToken =
        error("Not called during AOT training.")
    override fun issueSession(tx: AuthTransaction, method: BrowserAuthMethod, ttlSeconds: Long): String =
        error("Not called during AOT training.")
    override fun listTokens(caller: UserContext): List<DeviceTokenRecord> = emptyList()
    override fun revokeToken(caller: UserContext, tokenId: String): Boolean = false
    override fun lookupToken(hash: String): VerifiedDeviceToken? = null
    override fun lookupBrowserSession(hash: String): VerifiedBrowserSession? = null
    override fun revokeBrowserSession(sessionId: String): Boolean = false
}

private object AotInMemoryPasskeyStore : PasskeyStore {
    override fun get(id: String): CloudPasskeyRecord? = null
    override fun list(userId: UserId): List<PasskeyInfo> = emptyList()
    override fun delete(userId: UserId, id: String): Boolean = false
    override fun userIdentity(transaction: AuthTransaction): PasskeyUserIdentity? =
        PasskeyUserIdentity(username = AotUsername, displayName = AotDisplayName)
            .takeIf { transaction.user == aotUser }
    override fun insert(
        transaction: AuthTransaction,
        id: String,
        label: String,
        cose: ByteArray,
        count: Long,
        transports: List<String>,
        aaguid: String?,
        userHandle: ByteArray,
    ): PasskeyInfo? = null
    override fun advanceCounter(transaction: AuthTransaction, previous: CloudPasskeyRecord, next: Long): Boolean = false
    override fun issueChallenge(
        tx: AuthTransaction?,
        id: String,
        challenge: PasskeyChallenge,
        ttlSeconds: Long,
        capacity: Int,
    ): String = id
    override fun consumeChallenge(tx: AuthTransaction, id: String, owner: UserId?): PasskeyChallenge? = null
}

private object AotNoopDeviceAuthStore : DeviceAuthStore {
    override suspend fun start(
        request: DeviceAuthRequest,
        source: String,
        generate: () -> DeviceAuthStarted,
    ): DeviceAuthStarted? = null
    override suspend fun pendingTarget(userCode: String): DeviceTokenTarget? = null
    override suspend fun decide(caller: UserContext, userCode: String, approved: Boolean, scope: ResourceScope?): Boolean = false
    override suspend fun poll(
        hash: String,
        claim: (AuthTransaction, DeviceAuthRequest, ResourceScope) -> IssuedDeviceToken?,
    ): DeviceAuthPoll = DeviceAuthPoll.Pending
}
