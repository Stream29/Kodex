package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val cloudDeviceAuthTestLiveRevocation by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    test("revocation on B closes A's daemon and both replicas' SSE streams via Redis") {
        exerciseLiveRevocation(publish = true)
    }
    test("PG-only revocation closes the live daemon within 5s and both SSE streams within 15s") {
        exerciseLiveRevocation(publish = false)
    }
}

private suspend fun exerciseLiveRevocation(publish: Boolean) = withContext(Dispatchers.IO) {
    withStage404LiveServerLease(enableReadOnlyPool = false) { a ->
        withRevocationPeer(a.lease) { b, publishingStore ->
            val env = EnvironmentId("live-revocation")
            val (agent, device) = a.tokenStore.createEnrolledEnvironmentTokens(env, "Live revocation")
            val session = a.tokenStore.createBrowserSession(device.record.tokenId, 60)
            // Bypass the hub's local disconnect and owner-takeover signals. Only auth hints or PG rechecks can win.
            val writer = if (publish) publishingStore else PostgresDeviceTokenStore(a.database)
            a.httpClient.webSocket(
                urlString = "${a.baseWs}$AgentConnectWebSocketPath",
                request = { header(HttpHeaders.Authorization, "Bearer ${agent.plaintextToken}") },
            ) {
                sendControl(EnvironmentControlFrame.AgentHello(
                    TestBusinessProtocolVersion, a.handle.backendInstanceId, env, env.value,
                    OsPlatform.Linux, env.value, FixtureKodexHome,
                ))
                withTimeout(5.seconds) {
                    assertEquals(env, assertIs<EnvironmentControlFrame.BackendWelcome>(receiveControl()).environmentId)
                }
                a.httpClient.withCatalogStream(a.baseHttp, HttpHeaders.Cookie, "$CloudSessionCookieName=$session") { browser ->
                    a.httpClient.withCatalogStream(b, HttpHeaders.Authorization, "Bearer ${device.plaintextToken}") { bearer ->
                        check(!closeReason.isCompleted)
                        // Both budgets start at the same revocation, not at the previous reader's EOF.
                        withTimeout(if (publish) 999.milliseconds else 15.seconds) {
                            withTimeout(5.seconds) {
                                assertTrue(writer.revokeEnvironment(env))
                                val reason = assertNotNull(closeReason.await())
                                assertEquals(CloseReason.Codes.GOING_AWAY.code, reason.code)
                                assertEquals(DisconnectReason.EnvironmentRevoked.name, reason.message)
                            }
                            browser.requireRevoked()
                            bearer.requireRevoked()
                        }
                    }
                }
            }
        }
    }
}

// Read one response through EOF: the reconnecting snapshot client could instead report a new request's 401.
private suspend fun HttpClient.withCatalogStream(
    origin: String,
    headerName: String,
    credential: String,
    block: suspend (ByteReadChannel) -> Unit,
) {
    prepareGet(origin + localModels) {
        header(headerName, credential)
        header(HttpHeaders.Origin, origin)
        header(HttpHeaders.Accept, "text/event-stream")
        header(HttpHeaders.XRequestId, UUID.randomUUID().toString())
        header("X-Kodex-Protocol", TestBusinessProtocolVersion)
    }.execute { response ->
        assertEquals(HttpStatusCode.OK, response.status)
        val channel = response.bodyAsChannel()
        withTimeout(5.seconds) { assertIs<BusinessSseFrame.Value<*>>(channel.catalogEvent()) }
        block(channel)
    }
}

private suspend fun ByteReadChannel.catalogEvent(): BusinessSseFrame<*> {
    while (true) {
        val frame = buildString {
            do {
                val line = checkNotNull(this@catalogEvent.readLine()) { "SSE ended before a complete event" }
                append(line).append('\n')
            } while (line.isNotEmpty())
        }
        if (frame != BusinessSseKeepalive) {
            val event = BusinessSse.decodeFrame(
                frame.encodeToByteArray(), BusinessSseEvent.Snapshot, GlobalBusinessRoutes.getProviderCatalogsFlow.responseSerializer,
            )
            if (event != null) return event
        }
    }
}

private suspend fun ByteReadChannel.requireRevoked() {
    val terminal = assertIs<BusinessSseFrame.Error>(catalogEvent())
    assertEquals(BusinessErrorCode.UNAUTHENTICATED, terminal.error.code)
    assertNull(readLine())
}

private suspend fun withRevocationPeer(
    lease: IsolatedCloudStorageLease,
    block: suspend (String, PostgresDeviceTokenStore) -> Unit,
) {
    SharedRedisClient.open(RedisConnectionConfig(lease.redisUri)).use { redis ->
        val publisher = authRevocationPublisher(redis, lease.commandAdmissionNamespace)
        val store = PostgresDeviceTokenStore(lease.database, onRevoked = publisher)
        val bridge = CloudEnvironmentRuntimeBridge(dispatcher = lease.database.ioDispatcher, sharedRedis = redis)
        RedisTurnStore(redis, keyPrefix = lease.turnKeyPrefix, wakeupStreamKey = lease.wakeupStreamKey).use { turns ->
            withBackendServicesWithPersistence(
                providerRepository = io.github.stream29.kodex.cli.auth.InMemoryProviderRepository(),
                settingsPersistence = PostgresUnifiedSettingsPersistence(lease.database, redis, lease.commandAdmissionNamespace),
                createLoginClient = { StubOpenAiLoginClient },
                createClient = {
                    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } }
                },
                turnStore = turns,
                createPersistence = { owner, deps, admission ->
                    createPostgresBackendPersistence(owner, lease.database, deps, admission, environmentBridge = bridge)
                },
            ) { services ->
                withCloudBackendServer(
                    protocolVersion = TestBusinessProtocolVersion,
                    config = lease.namespaces.serverConfig(authReverifyIntervalMs = 60_000),
                    database = lease.database,
                    tokenStore = store,
                    services = services,
                    environmentBridge = bridge,
                    checkRedisReady = { redis.ping() },
                    sharedRedis = redis,
                    turnStore = turns,
                ) { handle ->
                    block("http://127.0.0.1:${handle.boundPort}", store)
                }
            }
        }
    }
}
