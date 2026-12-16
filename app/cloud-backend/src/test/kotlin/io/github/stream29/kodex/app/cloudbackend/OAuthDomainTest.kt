package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val externalBase = "https://proxy.example.test/kodex"

val oauthDomainTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("MCP callback and device polling on another replica commit once, including SSE replay") {
        withTimeout(60.seconds) {
            withIsolatedCloudStorage(adminPool(), sharedRedis(), prefix = "oauth", enableReadOnlyPool = false) { lease ->
                val fixture = OAuthFixture(lease.database, lease.redis, lease.namespaces)
                val exchanges = AtomicInteger()
                val issuer = embeddedServer(Jetty, configure = {
                    configureCloudJetty()
                    connector { host = "127.0.0.1"; port = 0 }
                }) {
                    routing {
                        post("/token") {
                            exchanges.incrementAndGet()
                            call.respondText(
                                """{"access_token":"fixture-access","refresh_token":"fixture-refresh","token_type":"Bearer"}""",
                                ContentType.Application.Json,
                            )
                        }
                    }
                }
                issuer.startSuspend(wait = false)
                try {
                    val origin = "http://127.0.0.1:${issuer.engine.resolvedConnectors().single().port}"
                    // B starts before registration; callbacks must see A's committed settings.
                    fixture.replica { other, b ->
                        fixture.replica { services, a ->
                            val settings = services.global.getSettings()
                            val config = McpServerConfiguration.StreamableHttp(
                                url = "$origin/mcp", enabled = false,
                                oauth = McpOAuthConfiguration.Uninitialized(McpOAuthClient(
                                    clientId = "fixture", redirectUri = externalBase + CloudMcpOAuthCallbackPath,
                                    authorizationEndpoint = "$origin/authorize", tokenEndpoint = "$origin/token",
                                )),
                            )
                            assertTrue(services.global.compareAndSetSettings(settings, settings.copy(mcpServers = mapOf("sample" to config))))
                            val mcp = a.start(OAuthTarget.Mcp("sample"))
                            val challenge = assertIs<OAuthChallenge.BrowserRedirect>(mcp.challenge)
                            val url = Url(challenge.url)
                            assertEquals(externalBase + CloudMcpOAuthCallbackPath, url.parameters["redirect_uri"])
                            val state = checkNotNull(url.parameters["state"])
                            val device = a.start(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work")))
                            assertIs<OAuthChallenge.DeviceCode>(device.challenge)
                            fixture.serve(other, b) { base, token ->
                                HttpClient(OkHttp).use { client ->
                                    val callback = "$base$CloudMcpOAuthCallbackPath?state=$state&code=accepted"
                                    assertEquals(HttpStatusCode.BadRequest, client.get("$callback&code=duplicate").status)
                                    assertEquals(HttpStatusCode.BadRequest, client.get("$callback&error=denied").status)
                                    assertEquals(HttpStatusCode.OK, client.get(callback).status)
                                    assertEquals(HttpStatusCode.BadRequest, client.get(callback).status)
                                }
                                assertEquals(1, exchanges.get())
                                val saved = checkNotNull(
                                    PostgresUnifiedSettingsPersistence(lease.database, lease.redis, lease.commandAdmissionNamespace).read(),
                                )
                                val server = assertIs<McpServerConfiguration.StreamableHttp>(saved.backend.mcpServers["sample"])
                                assertEquals("fixture-access", assertIs<McpOAuthConfiguration.Initialized>(server.oauth).accessToken.value)
                                withBearerBusinessHttpClient(base, token, TestBusinessProtocolVersion, { cfg ->
                                    HttpClient(OkHttp) { cfg(this) }
                                }, allowInsecureLoopback = true) { client ->
                                    val business = httpGlobalBusiness(client)
                                    val frames = business.observeOAuthAttempt(device.ref).toList()
                                    assertEquals(OAuthAttemptState.WaitingForCallback, frames.first())
                                    assertEquals(OAuthAttemptState.Committed, frames.last())
                                    for (ref in listOf(device.ref, mcp.ref)) {
                                        repeat(2) {
                                            assertEquals(OAuthAttemptState.Committed, a.read(ref))
                                            assertEquals(OAuthAttemptState.Committed, b.read(ref))
                                            assertEquals(OAuthAttemptState.Committed, business.observeOAuthAttempt(ref).first())
                                        }
                                    }
                                }
                                assertEquals("work", PostgresProviderRepository(lease.database).listAll().single().label)
                                assertEquals(1, fixture.login.exchanges.get())
                                val denied = b.start(OAuthTarget.Mcp("sample"))
                                val deniedUrl = Url(assertIs<OAuthChallenge.BrowserRedirect>(denied.challenge).url)
                                assertTrue(a.handleCallback(mapOf(
                                    "state" to listOf(checkNotNull(deniedUrl.parameters["state"])),
                                    "error" to listOf("access_denied"),
                                )))
                                assertEquals(OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied), b.read(denied.ref))
                                assertEquals(1, exchanges.get())
                            }
                        }
                    }
                } finally {
                    withContext(NonCancellable) { issuer.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000) }
                }
            }
        }
    }

    test("an existing OAuth handle rejects new attempts after shutdown begins") {
        withIsolatedCloudStorage(adminPool(), sharedRedis(), prefix = "oauth", enableReadOnlyPool = false) { lease ->
            val fixture = OAuthFixture(lease.database, lease.redis, lease.namespaces)
            var accepting = true
            fixture.replica(checkAdmission = { check(accepting) { "Backend is stopping." } }) { _, attempts ->
                accepting = false
                val failure = assertFailsWith<IllegalStateException> { attempts.start(OAuthTarget.OpenAi()) }
                assertEquals("Backend is stopping.", failure.message)
                assertTrue(!attempts.isBusy(OAuthTarget.OpenAi()))
            }
        }
    }

    test("crashed exchange is never retried; release is pending-only and retention is finite") {
        withTimeout(30.seconds) {
            withIsolatedCloudStorage(adminPool(), sharedRedis(), prefix = "oauth", enableReadOnlyPool = false) { lease ->
                val fixture = OAuthFixture(lease.database, lease.redis, lease.namespaces)
                fixture.replica { _, a ->
                    val ref = a.start(OAuthTarget.OpenAi()).ref
                    fixture.replica { _, b ->
                        fixture.transition(ref, "status='EXCHANGING'")
                        b.cancel(ref, pendingOnly = true)
                        assertEquals(OAuthAttemptState.Processing, a.read(ref))
                        // Deadline after transaction start, but before the conditional commit.
                        lease.database.suspendTransaction {
                            (connection.connection as Connection).prepareStatement(
                                "UPDATE cloud_oauth_attempts SET expires_at=clock_timestamp() WHERE attempt_id=?",
                            ).use {
                                it.setString(1, ref.value)
                                check(it.executeUpdate() == 1)
                            }
                            assertFailsWith<IllegalStateException> { OAuthCommit(ref, mcp = false).complete(this) }
                        }
                        assertEquals(OAuthAttemptState.OutcomeUnknown, b.observe(ref).first())
                        assertEquals(OAuthAttemptState.OutcomeUnknown, a.read(ref))
                        assertEquals(0, fixture.login.exchanges.get())
                        fixture.transition(ref, "expires_at=now()-interval '6 minutes'")
                        assertFailsWith<BusinessRejected> { b.read(ref) }
                        val released = b.start(OAuthTarget.OpenAi()).ref
                        a.cancel(released, pendingOnly = true)
                        assertEquals(OAuthAttemptState.Cancelled, b.read(released))
                    }
                }
            }
        }
    }
}

private class OAuthFixture(
    val database: PostgresDatabase,
    val redis: SharedRedisClient,
    val namespaces: CloudRedisNamespaces,
) {
    private val namespace = namespaces.commandAdmissionNamespace
    val login = FixtureLogin()

    suspend fun transition(ref: AttemptRef, assignments: String) = database.suspendTransaction {
        (connection.connection as Connection).prepareStatement(
            "UPDATE cloud_oauth_attempts SET $assignments WHERE attempt_id=?",
        ).use {
            it.setString(1, ref.value)
            check(it.executeUpdate() == 1)
        }
    }

    suspend fun replica(
        checkAdmission: () -> Unit = {},
        block: suspend (BackendServices, PostgresOAuthAttemptStore) -> Unit,
    ) {
        val bridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher, sharedRedis = redis)
        withBackendServicesWithPersistence(
            checkAdmission = checkAdmission,
            createLoginClient = { login },
            createClient = { mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } } },
            turnStore = InMemoryTurnStore(),
            providerRepository = PostgresProviderRepository(database),
            settingsPersistence = PostgresUnifiedSettingsPersistence(database, redis, namespace),
            createPersistence = { owner, deps, admission ->
                createPostgresBackendPersistence(owner, database, deps, admission, environmentBridge = bridge)
            },
        ) { services ->
            PostgresOAuthAttemptStore(
                database, services.oauth, externalBase, redis, namespace, services::ensureAdmission,
            ).use {
                block(services, it)
            }
        }
    }

    suspend fun serve(services: BackendServices, attempts: PostgresOAuthAttemptStore, block: suspend (String, String) -> Unit) =
        kotlinx.coroutines.coroutineScope {
            val config = namespaces.serverConfig()
            val proxies = validateTransportConfig(config)
            val replicaId = UUID.randomUUID().toString()
            val registry = AgentCliCredentialRegistry(redis, namespace, replicaId)
            val onRevoked = authRevocationPublisher(redis, namespace)
            val tokens = PostgresDeviceTokenStore(database, onRevoked = onRevoked)
            val token = tokens.createToken("oauth-operator")
            val admin = CloudAdminStore(database, onRevoked = onRevoked)
            val password = CloudPasswordAuth(admin, null, redis, namespace)
            val hub = EnvironmentConnectionHub(
                tokens, config.environmentHub, agentCliRegistry = registry,
                redis = redis, bus = redis.bus, namespace = namespace, replicaId = replicaId,
            )
            val passkey = CloudPasskeyAuth(admin, CloudPasskeyStore(database), tokens, hub.backendInstanceId)
            val subscriptions = CloudBusinessSubscriptions(this, config)
            val access = CloudAccessOperationsImpl(
                tokens, passkey.store, admin, password, "fixture", subscriptions::revokeDevice,
                connectStore = CloudEnvironmentConnectStore(redis, tokens, namespace),
            )
            val admission = CloudCommandAdmission(redis, namespace)
            val authentication = CloudBusinessAuthentication(TestBusinessProtocolVersion, config, proxies, database, tokens, registry) { false }
            val server = embeddedServer(Jetty, configure = {
                configureCloudJetty()
                connector { host = "127.0.0.1"; port = 0 }
            }) {
                installTrustedForwardedHeaders(proxies)
                installCloudJsonAndStatusPages()
                installCloudCallObservabilityAndCompression()
                installCloudSecurityAndAuthPlugins(config, proxies, database, tokens, registry)
                routing {
                    installCloudHttpRoutes(TestBusinessProtocolVersion, config, redis, proxies, database, tokens, registry,
                        admin, password, passkey, CloudDeviceAuth(database, tokens), hub, attempts,
                        onBrowserSessionRevoked = subscriptions::revokeBrowser, checkRedisReady = { redis.ping() },
                        checkTurnWakeupWorkerReady = { true })
                    installCloudBusinessRoutes(authentication, subscriptions, admission, access = { access }) {
                        registerGlobalDomains(services)
                        registerOAuthDomains(attempts)
                    }
                }
            }
            val notice = launch { listenForAuthRevocations(redis.bus, namespace) { subscriptions.reverifyActive() } }
            try {
                server.startSuspend(wait = false)
                block("http://127.0.0.1:${server.engine.resolvedConnectors().single().port}", token.plaintextToken)
            } finally {
                withContext(NonCancellable) {
                    notice.cancelAndJoin()
                    subscriptions.stop()
                    try {
                        server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                    } finally {
                        hub.closeAll()
                    }
                }
            }
        }
}

internal class FixtureLogin(private val origin: String = "https://example.test") : OpenAiLoginClient {
    val exchanges = AtomicInteger()
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Device flow only")
    override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
        OpenAiResult.Success(OpenAiDeviceCodeChallenge("device", "user", "$origin/device", "$origin/callback", 1))

    override suspend fun pollDeviceCodeAuthorization(challenge: OpenAiDeviceCodeChallenge): OpenAiLoginResult<OpenAiDeviceCodePoll> =
        OpenAiResult.Success(OpenAiDeviceCodePoll.Authorized(OpenAiDeviceCodeAuthorization("code", "challenge", "verifier")))

    override suspend fun exchangeAuthorizationCode(request: OpenAiAuthorizationCodeExchange): OpenAiLoginResult<OpenAiSubscriptionTokens> {
        exchanges.incrementAndGet()
        return OpenAiResult.Success(OpenAiSubscriptionTokens("id", "access", "refresh", "account"))
    }

    override suspend fun refreshSubscriptionTokens(refreshToken: String): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> =
        error("Unexpected refresh")
}
