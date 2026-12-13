package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeFailure
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.openai.ContentItem
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.assertEquals
import kotlin.test.fail

internal class TestBusinessPorts(val http: BusinessHttpClient) {
    val oauth: OAuthAttemptBusiness = httpOAuthAttemptBusiness(http)
    val global: GlobalBusiness = httpGlobalBusiness(http, oauth)
    val agent: AgentBusiness = httpAgentBusiness(http, httpAgentPreview(http))
    val turns = httpStatelessAgentBusiness(http)
}

internal suspend fun MutableKodexAgentStorage.seedCommits(vararg commits: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
}

internal suspend fun StatelessAgentBusiness.submitTestInput(agentId: AgentId, text: String) =
    submit(agentId, TurnControlRequests.Submit(UUID.randomUUID().toString(), listOf(ContentItem.InputText(text))))

internal suspend fun GlobalBusiness.spawnTestSession(
    cwd: String,
    environmentId: String,
    providerConfig: AgentProviderSelection? = null,
): AgentId = when (val result = spawnSession(SessionSpawnRequest(AgentCwd(environmentId, cwd), providerConfig))) {
    is SessionSpawnResult.Created -> result.rootAgentId
    is SessionSpawnResult.Rejected -> error("Test session creation failed: ${result.reason}")
}

internal fun cloudResponsesSettings(
    environmentId: String,
    path: String,
    model: OpenAiModelId = OpenAiModelId("test-model"),
    name: String = "",
    providerId: String = "test-provider",
): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd(environmentId, path),
    name = name,
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = providerId, model = model)),
)

internal suspend fun cloudTestProviderRepository(): io.github.stream29.kodex.cli.auth.InMemoryProviderRepository =
    io.github.stream29.kodex.cli.auth.InMemoryProviderRepository().apply {
        upsertCodexApi(io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest(
            label = "Test Responses Provider",
            baseUrl = "https://fixture.invalid/v1",
            apiKey = "sk-fixture-0000",
            capabilities = setOf(io.github.stream29.kodex.app.settings.contract.ProviderCapability.Llm),
        ), now = kotlin.time.Clock.System.now())
    }

internal fun createTestBusinessHttpClient(
    trustCertFile: File? = null,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    if (trustCertFile == null) {
        return HttpClient(CIO, configure)
    }
    val cert = ByteArrayInputStream(trustCertFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream)
    }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("test-server", cert)
    }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(trustStore)
    }
    val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    val sslContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(trustManager), SecureRandom())
    }
    return HttpClient(OkHttp) {
        engine {
            preconfigured = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .build()
        }
        configure()
    }
}

internal suspend fun <R> withTestBearerBusiness(
    origin: String,
    token: String,
    trustCertFile: File? = null,
    protocolVersion: String = TestBusinessProtocolVersion,
    block: suspend CoroutineScope.(TestBusinessPorts) -> R,
): R = withBearerBusinessHttpClient(
    baseUrl = origin,
    token = token,
    protocolVersion = protocolVersion,
    createClient = { cfg -> createTestBusinessHttpClient(trustCertFile, cfg) },
) { client ->
    block(TestBusinessPorts(client))
}

internal suspend fun <R> withTestCookieBusiness(
    origin: String,
    cookieHeader: String,
    trustCertFile: File? = null,
    block: suspend CoroutineScope.(TestBusinessPorts) -> R,
): R {
    val endpoint = parseNormalizedBackendEndpoint(origin).httpBaseUrl
    val newClient: () -> HttpClient = {
        createTestBusinessHttpClient(trustCertFile) {
            followRedirects = false
            install(HttpSend) { maxSendCount = 1 }
            install(HttpTimeout) { connectTimeoutMillis = 10_000 }
        }
    }
    val shared = newClient()
    return try {
        coroutineScope {
            val client = businessHttpClient(
                TestBusinessProtocolVersion,
                object : BusinessHttpTransport {
                    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                        val headers = CompletableDeferred<BusinessHttpReply>()
                        val reader = owner.launch {
                            val engineClient = if (request.nonReplayable) newClient() else shared
                            try {
                                engineClient.prepareRequest(endpoint + request.target) {
                                    method = when (request.method) {
                                        BusinessHttpMethod.GET -> HttpMethod.Get
                                        BusinessHttpMethod.POST -> HttpMethod.Post
                                    }
                                    header(HttpHeaders.Accept, request.accept)
                                    header(HttpHeaders.Cookie, cookieHeader)
                                    header(HttpHeaders.Origin, origin)
                                    header(HttpHeaders.XRequestId, request.requestId)
                                    header("X-Kodex-Protocol", request.protocol)
                                    request.commandNonce?.let { header(BusinessCommandNonceHeader, it) }
                                    request.body?.let {
                                        contentType(ContentType.parse(BusinessJsonContentType))
                                        setBody(it)
                                    }
                                }.execute { response ->
                                    headers.complete(
                                        TestCookieReply(
                                            response.status.value,
                                            response.headers.getAll(HttpHeaders.ContentType)?.singleOrNull(),
                                            response.headers.getAll(HttpHeaders.XRequestId)?.singleOrNull(),
                                            response.bodyAsChannel(),
                                            coroutineContext.job,
                                        ),
                                    )
                                    awaitCancellation()
                                }
                            } catch (failure: Exception) {
                                headers.completeExceptionally(BusinessTransportUnavailable())
                                currentCoroutineContext().ensureActive()
                                if (failure is CancellationException) throw failure
                            } finally {
                                if (request.nonReplayable) engineClient.close()
                            }
                        }
                        return try {
                            headers.await()
                        } catch (failure: Throwable) {
                            reader.cancel()
                            throw failure
                        }
                    }
                },
            )
            block(TestBusinessPorts(client))
        }
    } finally {
        shared.close()
    }
}

private class TestCookieReply(
    override val status: Int,
    override val contentType: String?,
    override val requestId: String?,
    private val body: ByteReadChannel,
    private val reader: Job,
) : BusinessHttpReply {
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = try {
        var count: Int
        do { count = body.readAvailable(destination, offset, length) } while (count == 0)
        count
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw BusinessTransportUnavailable()
    }

    override fun close() {
        reader.cancel()
    }
}

internal suspend fun assertRpcV1Retired426(
    httpClient: HttpClient,
    baseHttpUrl: String,
    baseWsUrl: String? = null,
    headers: HttpRequestBuilder.() -> Unit = {},
) {
    val getReply = httpClient.get("$baseHttpUrl/rpc/v1?protocol=$TestBusinessProtocolVersion") {
        headers()
    }
    assertEquals(HttpStatusCode.UpgradeRequired, getReply.status)
    if (baseWsUrl != null) {
        val wsRejection = try {
            httpClient.webSocketSession("$baseWsUrl/rpc/v1?protocol=$TestBusinessProtocolVersion") {
                headers()
            }
            fail("Expected WebSocket upgrade to /rpc/v1 to be rejected with HTTP 426.")
        } catch (failure: Throwable) {
            classifyHttpUpgradeFailure(failure) { null }
        }
        assertEquals(HttpUpgradeRejection.UpgradeRequired, wsRejection)
    }
}
