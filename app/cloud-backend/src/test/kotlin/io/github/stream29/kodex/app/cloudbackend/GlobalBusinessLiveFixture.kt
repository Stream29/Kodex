package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentExecutor
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.routing
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeFully
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Old unmodified Cloud entry for kRPC and daemon WS; a second test-only Netty listener installs
 * the production global extension against that SAME graph, Hub, credentials and PostgreSQL.
 * The test's only shortcuts are the external provider and explicitly named socket fault points.
 */
internal suspend fun withGlobalBusinessLiveFixture(useRedisTurns: Boolean = false, block: suspend GlobalLiveFixture.() -> Unit) {
    val env = checkNotNull(loadStage404PgEnvOrNull()) { "Run with a dedicated loopback test PostgreSQL" }
    require(env.host == "127.0.0.1")
    val redisUri = checkNotNull(System.getenv("KODEX_TEST_CLOUD_REDIS_URI"))
    require(URI(redisUri).host == "127.0.0.1")
    SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)).use { redis ->
        withStage404LiveServer(env, useRedisTurns = useRedisTurns) { database, tokens, services, cloud, client, oldHttp, oldWs ->
            coroutineScope {
                val config = CloudBackendServerConfig(host = "127.0.0.1", port = 0, insecureHttp = true)
                val proxies = validateTransportConfig(config)
                val registry = checkNotNull(cloud.agentCliRegistry)
                val admin = CloudAdminStore(database)
                val initialized = admin.initialize("global-test", AdminPasswordHash.hash(GlobalTestPassword.toCharArray()))
                assertEquals(true, initialized)
                val password = CloudPasswordAuth(admin, null)
                val hub = cloud.environmentHub
                val passkey = CloudPasskeyAuth(admin, CloudPasskeyStore(database), tokens, cloud.backendInstanceId)
                val subscriptions = CloudBusinessSubscriptions(this, config)
                val detachEnvTokens = hub.addEnvironmentTokenRevocationListener { ids ->
                    for (tokenId in ids) subscriptions.revokeDevice(tokenId)
                }
                // Use the same live owner, invocation, environment and generation checks as the public root.
                val authentication = CloudBusinessAuthentication(config, proxies, database, tokens, registry) { host ->
                    val owner = services.sessionRepository.openSessions.value[host.agentId]
                    owner != null && owner.isActive && owner.runtime.invocationId == host.invocationId &&
                        hub.activeGeneration(host.environmentId) == host.connectionGeneration &&
                        services.sessionRepository.getSessionEnvironmentId(host.agentId) == host.environmentId.value &&
                        services.sessionRepository.openSessions.value[host.agentId] === owner && owner.isActive &&
                        hub.activeGeneration(host.environmentId) == host.connectionGeneration
                }
                val connectStore = CloudEnvironmentConnectStore(redis, tokens)
                val access = CloudAccessOperationsImpl(
                    tokens, passkey.store, admin, password, "fixture", subscriptions::revokeDevice,
                    connectStore = connectStore, backendBaseUrl = "http://127.0.0.1",
                )
                val observations = ConcurrentLinkedQueue<BusinessObservationEvent>()
                val dropCreate = AtomicBoolean(false)
                val eofGroups = AtomicBoolean(false)
                val eofGroup = AtomicBoolean(false)
                val admission = CloudCommandAdmission(redis, "fhp04-${UUID.randomUUID()}")
                val subscriptionMultiplexer = CloudSubscriptionMultiplexer(redis, "fhp04-mux-${UUID.randomUUID()}")
                val envTerminalStore = checkNotNull(hub.terminalStore)
                val notice = launch { listenForBrowserRevocations(database) { subscriptions.reverifyActive(browserOnly = true) } }
                val netty = embeddedServer(Netty, configure = {
                    connector { host = "127.0.0.1"; port = 0 }
                    channelPipelineConfig = { captureBusinessHttp2Head() }
                }) {
                    installTrustedForwardedHeaders(proxies)
                    installCloudJsonAndStatusPages()
                    installCloudCallObservabilityAndCompression()
                    installCloudSecurityAndAuthPlugins(config, proxies, database, tokens, registry)
                    sendPipeline.intercept(ApplicationSendPipeline.After) {
                        val content = subject as? OutgoingContent ?: return@intercept
                        val path = context.request.path()
                        if (path == "/api/sessions" && (content.status ?: context.response.status()) == HttpStatusCode.OK &&
                            dropCreate.compareAndSet(true, false)
                        ) {
                            (context as RoutingPipelineCall).let { (it.engineCall as NettyApplicationCall).context.close() }
                            finish()
                            throw CancellationException("Test drops the real G44 receipt after handler completion")
                        }
                        val drop = when (path) {
                            "/api/session-groups/changes" -> eofGroups
                            "/api/session-groups/entries/changes" -> eofGroup
                            else -> null
                        }
                        if (drop != null && content is OutgoingContent.WriteChannelContent &&
                            content.contentType?.withoutParameters() == ContentType.Text.EventStream && drop.compareAndSet(true, false)
                        ) {
                            // A graceful SSE reconnect: pass the original first frame intact, then return EOF.
                            proceedWith(firstGlobalSseFrame(content))
                        }
                    }
                    routing {
                        installCloudHttpRoutes(config, proxies, database, tokens, registry, admin, password, passkey,
                            CloudDeviceAuth(), hub, CloudOAuthCallbackHub(), subscriptions::revokeBrowser, { true }, { true })
                        installCloudBusinessRoutes(authentication::authenticate, subscriptions, admission, legacy = { _, _ ->
                            BusinessLegacyServices(
                                services.globalWithAccess(access), services.runtime,
                            )
                        }, observe = { event ->
                            observations.add(event)
                            logBusinessObservation(event)
                        }) {
                            registerGlobalDomains(services, checkNotNull(hub.acpSessions))
                            registerEnvironmentTerminalDomains(hub, envTerminalStore)
                            registerSubscriptionMultiplexer(subscriptionMultiplexer)
                        }
                    }
                }
                try {
                    netty.startSuspend(wait = false)
                    val origin = "http://127.0.0.1:${netty.engine.resolvedConnectors().single().port}"
                    val operator = tokens.createToken("global test operator", TokenRole.FrontendClient).plaintextToken
                    GlobalLiveFixture(database, tokens, services, cloud, client, oldHttp, origin, operator,
                        observations, dropCreate, eofGroups, eofGroup).block()
                } finally {
                    withContext(NonCancellable) {
                        detachEnvTokens()
                        notice.cancelAndJoin()
                        subscriptions.stop()
                        try {
                            netty.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                        } finally {
                            subscriptionMultiplexer.close()
                        }
                    }
                }
            }
        }
    }
}

private fun firstGlobalSseFrame(content: OutgoingContent.WriteChannelContent) = object : OutgoingContent.WriteChannelContent() {
    override val contentType = content.contentType
    override val status = content.status
    override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) = coroutineScope {
        val conduit = io.ktor.utils.io.ByteChannel(autoFlush = true)
        val producer = launch { content.writeTo(conduit) }
        try {
            while (true) {
                val line = checkNotNull(conduit.readLineStrict())
                if (line.isEmpty()) break
                channel.writeFully("$line\n".encodeToByteArray())
            }
            channel.writeFully("\n".encodeToByteArray())
            channel.flush()
        } finally {
            producer.cancelAndJoin()
            conduit.cancel(null)
        }
    }
}

internal const val GlobalTestPassword = "isolated global fixture durable password"

internal class GlobalLiveFixture(
    val db: PostgresDatabase,
    val tokens: PostgresDeviceTokenStore,
    val services: BackendServices,
    val cloud: CloudBackendHandle,
    val http: HttpClient,
    val oldHttp: String,
    val origin: String,
    val operator: String,
    val observations: ConcurrentLinkedQueue<BusinessObservationEvent>,
    val dropCreate: AtomicBoolean,
    val eofGroups: AtomicBoolean,
    val eofGroup: AtomicBoolean,
) {
    suspend fun <R> business(
        token: String = operator,
        multiplexSubscriptions: Boolean = false,
        block: suspend CoroutineScope.(GlobalBusiness) -> R,
    ): R = withBearerBusinessHttpClient(origin, token, { HttpClient(CIO, it) }, multiplexSubscriptions) {
        block(httpGlobalBusiness(it, NoTestOAuth))
    }

    suspend fun cookie(): String {
        val response = http.post("$origin/api/v1/auth/login") {
            header(HttpHeaders.Origin, origin)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$operator"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return assertNotNull(response.headers[HttpHeaders.SetCookie]).substringBefore(';')
    }

    fun restricted(agent: AgentId, environment: EnvironmentId): IssuedAgentCliCredential =
        checkNotNull(cloud.agentCliRegistry).issue(
            AgentCliHostKey(
                agent,
                services.sessionRepository.openSessions.value.getValue(agent).runtime.invocationId,
                environment,
                checkNotNull(cloud.environmentHub.activeGeneration(environment)),
            ),
        )

    suspend fun <R> daemon(
        id: EnvironmentId,
        marker: String,
        block: suspend CoroutineScope.(DirectoryDaemon) -> R,
    ): R = coroutineScope {
        val directory = Files.createTempDirectory("fhp04-daemon-")
        try {
            Files.createDirectories(directory.resolve("work/shared/$marker"))
            Files.writeString(directory.resolve("work/shared/not-a-child-directory.txt"), "synthetic")
            val executor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Linux,
                userContextRoots = emptyList(),
                userHomeOverride = Path("/work"),
                defaultWorkingDirectory = Path("/work"),
                virtualRootDirectory = Path(directory.toString()),
            )
            val observed = DirectoryDaemon()
            val wrapping = object : ClientAgentExecutor by executor {
                override suspend fun execute(
                    callId: ExecutionCallId, agentId: AgentId?, operation: EnvironmentOperation, injectedEnv: Map<String, String>,
                ): io.github.stream29.kodex.env.protocol.EnvironmentOperationResult {
                    if (operation is EnvironmentOperation.ListDirectories && observed.blockNextList.compareAndSet(true, false)) {
                        observed.listEntered.complete(Unit)
                        try { awaitCancellation() } finally { observed.listCancelled.complete(Unit) }
                    }
                    val kind = when (operation) {
                        is EnvironmentOperation.ValidateDirectory -> "validate"
                        is EnvironmentOperation.ListDirectories -> "list"
                        else -> return executor.execute(callId, agentId, operation, injectedEnv)
                    }
                    val started = TimeSource.Monotonic.markNow()
                    return executor.execute(callId, agentId, operation, injectedEnv).also {
                        observed.io.add(kind to started.elapsedNow().inWholeMicroseconds)
                    }
                }
            }
            val daemonToken = tokens.createToken("test daemon", TokenRole.EnvironmentAgent, id)
            observed.credential = daemonToken.plaintextToken
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = oldHttp, environmentId = id, token = daemonToken.plaintextToken, displayName = marker,
                    expectedBackendInstanceId = cloud.backendInstanceId, allowInsecureLoopback = true,
                    osPlatform = OsPlatform.Linux,
                ),
                wrapping,
                http,
            )
            try {
                daemon.start()
                withTimeout(15.seconds) {
                    check(daemon.state.first { it is ClientAgentSessionState.Connected || it is ClientAgentSessionState.Rejected }
                        is ClientAgentSessionState.Connected)
                    cloud.environmentHub.environments.first { list -> list.any { it.environmentId == id && it.status == EnvironmentStatus.Online } }
                }
                block(observed)
            } finally {
                withContext(NonCancellable) { daemon.shutdown(); wrapping.close() }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}

internal class DirectoryDaemon {
    val io = ConcurrentLinkedQueue<Pair<String, Long>>()
    val blockNextList = AtomicBoolean(false)
    val listEntered = CompletableDeferred<Unit>()
    val listCancelled = CompletableDeferred<Unit>()
    lateinit var credential: String
}

private object NoTestOAuth : OAuthAttemptBusiness {
    override suspend fun startOAuthAttempt(target: OAuthTarget) = error("FHP-06 is not registered")
    override suspend fun getOAuthAttempt(ref: AttemptRef) = error("FHP-06 is not registered")
    override fun observeOAuthAttempt(ref: AttemptRef) = error("FHP-06 is not registered")
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef): Unit = error("FHP-06 is not registered")
    override suspend fun cancelOAuthAttempt(ref: AttemptRef): Unit = error("FHP-06 is not registered")
}
