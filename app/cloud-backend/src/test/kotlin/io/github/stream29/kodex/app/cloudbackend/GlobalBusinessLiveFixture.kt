package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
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
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.kotlinxiocoroutines.FileFingerprint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.isActive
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
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.routing
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.FileNotFoundException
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
 * The production listener serves CLI and daemon WS. A second Jetty listener shares the same
 * services, credentials, Hub and PostgreSQL to let the tests inject faults into business responses.
 */
internal suspend fun withGlobalBusinessLiveFixture(
    useRedisTurns: Boolean = false,
    terminalStoreOverride: EnvironmentTerminalStore? = null,
    protocolVersion: String = TestBusinessProtocolVersion,
    block: suspend GlobalLiveFixture.() -> Unit,
) {
    val storage = CloudTestServices.fromEnvironment()
    val env = storage.postgres
    require(env.host == "127.0.0.1")
    val redisUri = storage.redisUri
    require(URI(redisUri).host == "127.0.0.1")
    SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)).use { redis ->
        withStage404LiveServer(env, useRedisTurns = useRedisTurns, protocolVersion = protocolVersion) { database, tokens, services, cloud, client, oldHttp, _ ->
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
                val envTerminalStore = checkNotNull(hub.terminalStore)
                // This listener checks residency; CLI requests use the production listener's host liveness checks.
                val authentication = CloudBusinessAuthentication(protocolVersion, config, proxies, database, tokens, registry) { host ->
                    val owner = services.sessionRepository.openSessions.value[host.agentId]
                    owner != null && owner.isActive && owner.runtime.invocationId == host.invocationId &&
                        (host.connectionGeneration == null || hub.activeGeneration(host.environmentId) == host.connectionGeneration) &&
                        (host.terminalId == null || envTerminalStore.isTerminalRunning(host.terminalId, host.environmentId, host.agentId)) &&
                        services.sessionRepository.getAgentCwd(host.agentId)?.environmentId == host.environmentId.value &&
                        services.sessionRepository.openSessions.value[host.agentId] === owner && owner.isActive &&
                        (host.connectionGeneration == null || hub.activeGeneration(host.environmentId) == host.connectionGeneration)
                }
                val connectStore = CloudEnvironmentConnectStore(redis, tokens)
                val access = CloudAccessOperationsImpl(
                    tokens, passkey.store, admin, password, "fixture", subscriptions::revokeDevice,
                    connectStore = connectStore, backendBaseUrl = "http://127.0.0.1",
                )
                val observations = ConcurrentLinkedQueue<BusinessObservationEvent>()
                val dropCreate = AtomicBoolean(false)
                val eofCatalogChanges = AtomicBoolean(false)
                val admission = CloudCommandAdmission(redis, "fhp04-${UUID.randomUUID()}")
                val subscriptionMultiplexer = CloudSubscriptionMultiplexer(redis, "fhp04-mux-${UUID.randomUUID()}")
                val notice = launch { listenForBrowserRevocations(database) { subscriptions.reverifyActive(browserOnly = true) } }
                val jetty = embeddedServer(Jetty, configure = {
                    connector { host = "127.0.0.1"; port = 0 }
                    configureCloudJetty(enableHttp2 = true)
                }) {
                    installTrustedForwardedHeaders(proxies)
                    installCloudJsonAndStatusPages()
                    installCloudCallObservabilityAndCompression()
                    installCloudSecurityAndAuthPlugins(config, proxies, database, tokens, registry)
                    sendPipeline.intercept(ApplicationSendPipeline.After) {
                        val content = subject as? OutgoingContent ?: return@intercept
                        val path = context.request.path()
                        if (path == "/api/sessions/spawn" && (content.status ?: context.response.status()) == HttpStatusCode.OK &&
                            dropCreate.compareAndSet(true, false)
                        ) {
                            context.abortBusinessTransport()
                            finish()
                            throw CancellationException("Test drops the real G45 receipt after handler completion")
                        }
                        val drop = when (path) {
                            "/api/session-catalog/changes" -> eofCatalogChanges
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
                        installCloudHttpRoutes(protocolVersion, config, proxies, database, tokens, registry, admin, password, passkey,
                            CloudDeviceAuth(), hub, CloudOAuthCallbackHub(), subscriptions::revokeBrowser, { true }, { true })
                        installCloudBusinessRoutes(authentication, subscriptions, admission, access = { access }, observe = { event ->
                            observations.add(event)
                            logBusinessObservation(event)
                        }) {
                            registerGlobalDomains(services)
                            registerEnvironmentTerminalDomains(CloudTerminalOperations(hub, terminalStoreOverride ?: envTerminalStore))
                            registerSubscriptionMultiplexer(subscriptionMultiplexer)
                        }
                    }
                }
                try {
                    jetty.startSuspend(wait = false)
                    val origin = "http://127.0.0.1:${jetty.engine.resolvedConnectors().single().port}"
                    val operator = tokens.createToken("global test operator", TokenRole.FrontendClient).plaintextToken
                    GlobalLiveFixture(database, tokens, services, cloud, client, oldHttp, origin, operator,
                        observations, dropCreate, eofCatalogChanges, protocolVersion).block()
                } finally {
                    withContext(NonCancellable) {
                        detachEnvTokens()
                        notice.cancelAndJoin()
                        subscriptions.stop()
                        try {
                            jetty.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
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
    val eofCatalogChanges: AtomicBoolean,
    val protocolVersion: String = TestBusinessProtocolVersion,
) {
    suspend fun <R> business(
        token: String = operator,
        multiplexSubscriptions: Boolean = false,
        block: suspend CoroutineScope.(GlobalBusiness) -> R,
    ): R = withBearerBusinessHttpClient(origin, token, protocolVersion, { HttpClient(CIO, it) }, multiplexSubscriptions) {
        block(httpGlobalBusiness(it, NoTestOAuth))
    }

    fun cliCommands(token: String = operator): TestCloudCliCommands =
        TestCloudCliCommands(http, "$oldHttp$BusinessHttpPrefix", token, protocolVersion)

    suspend fun cli(vararg args: String, token: String = operator): TestCloudCliReply =
        cliCommands(token).run(*args)

    suspend fun cookie(): String {
        val response = http.post("$origin/api/v1/auth/login") {
            header(HttpHeaders.Origin, origin)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$operator"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return assertNotNull(response.headers[HttpHeaders.SetCookie]).substringBefore(';')
    }

    suspend fun restricted(agent: AgentId, environment: EnvironmentId): IssuedAgentCliCredential =
        checkNotNull(cloud.agentCliRegistry).issue(
            AgentCliHostKey(
                agent,
                services.sessionRepository.open(agent).runtime.invocationId,
                environment,
                checkNotNull(cloud.environmentHub.activeGeneration(environment)),
            ),
        )

    suspend fun <R> daemon(
        id: EnvironmentId,
        marker: String,
        usageShell: (suspend (AgentId?, EnvironmentOperation, Map<String, String>) ->
            io.github.stream29.kodex.env.protocol.EnvironmentOperationResult)? = null,
        block: suspend CoroutineScope.(DirectoryDaemon) -> R,
    ): R = coroutineScope {
        val directory = Files.createTempDirectory("fhp04-daemon-").toRealPath()
        try {
            val realWorkDir = directory.resolve("work")
            Files.createDirectories(realWorkDir.resolve("shared/$marker"))
            Files.writeString(realWorkDir.resolve("shared/not-a-child-directory.txt"), "synthetic")
            val virtualExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Linux,
                userContextRoots = emptyList(),
                userHomeOverride = Path("/work"),
                defaultWorkingDirectory = Path("/work"),
                fileSystem = TestVirtualLinuxFileSystem(Path(directory.toString())),
            )
            val realExecutor = DefaultClientAgentExecutor(
                osPlatform = OsPlatform.Linux,
                userContextRoots = emptyList(),
                userHomeOverride = Path(realWorkDir.toString()),
                defaultWorkingDirectory = Path(realWorkDir.toString()),
            )
            fun toHostPath(logical: String): String {
                val normalized = logical.trim()
                return when {
                    normalized == "~" -> realWorkDir.toString()
                    normalized.startsWith("~/") -> realWorkDir.resolve(normalized.removePrefix("~/")).toString()
                    normalized.startsWith("/") -> directory.resolve(normalized.removePrefix("/")).toString()
                    else -> realWorkDir.resolve(normalized).toString()
                }
            }
            val observed = DirectoryDaemon()
            val wrapping = object : ClientAgentExecutor by virtualExecutor {
                override suspend fun execute(
                    callId: ExecutionCallId, agentId: AgentId?, operation: EnvironmentOperation, injectedEnv: Map<String, String>,
                ): io.github.stream29.kodex.env.protocol.EnvironmentOperationResult {
                    if (usageShell != null && operation is EnvironmentOperation.RunOneShotCommand) {
                        return usageShell(agentId, operation, injectedEnv)
                    }
                    if (operation is EnvironmentOperation.ListDirectory && observed.blockNextList.compareAndSet(true, false)) {
                        observed.listEntered.complete(Unit)
                        try { awaitCancellation() } finally { observed.listCancelled.complete(Unit) }
                    }
                    return when (operation) {
                        is EnvironmentOperation.SpawnTerminal -> realExecutor.execute(
                            callId, agentId,
                            operation.copy(workingDirectory = toHostPath(operation.workingDirectory)),
                            injectedEnv,
                        )
                        is EnvironmentOperation.WriteTerminal,
                        is EnvironmentOperation.KillTerminal -> realExecutor.execute(callId, agentId, operation, injectedEnv)
                        is EnvironmentOperation.RunOneShotCommand -> realExecutor.execute(
                            callId, agentId,
                            operation.copy(workingDirectory = toHostPath(operation.workingDirectory)),
                            injectedEnv,
                        )
                        is EnvironmentOperation.StatFile -> {
                            val started = TimeSource.Monotonic.markNow()
                            virtualExecutor.execute(callId, agentId, operation, injectedEnv).also {
                                observed.io.add("validate" to started.elapsedNow().inWholeMicroseconds)
                            }
                        }
                        is EnvironmentOperation.ListDirectory -> {
                            val started = TimeSource.Monotonic.markNow()
                            virtualExecutor.execute(callId, agentId, operation, injectedEnv).also {
                                observed.io.add("list" to started.elapsedNow().inWholeMicroseconds)
                            }
                        }
                        else -> virtualExecutor.execute(callId, agentId, operation, injectedEnv)
                    }
                }

                override fun attachTerminalReportHttpClient(
                    httpClient: HttpClient,
                    backendHttpBaseUrl: String,
                    token: String,
                ) {
                    virtualExecutor.attachTerminalReportHttpClient(httpClient, backendHttpBaseUrl, token)
                    realExecutor.attachTerminalReportHttpClient(httpClient, backendHttpBaseUrl, token)
                }

                override suspend fun cancelCall(callId: ExecutionCallId) {
                    virtualExecutor.cancelCall(callId)
                    realExecutor.cancelCall(callId)
                }

                override suspend fun cancelInFlightCalls() {
                    virtualExecutor.cancelInFlightCalls()
                    realExecutor.cancelInFlightCalls()
                }

                override suspend fun cleanupDisconnected() {
                    virtualExecutor.cleanupDisconnected()
                    realExecutor.cleanupDisconnected()
                }

                override fun close() {
                    virtualExecutor.close()
                    realExecutor.close()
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
                protocolVersion = CloudBackendBuildInfo.version,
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

private class TestVirtualLinuxFileSystem(
    private val root: Path,
    private val delegate: CoroutineFileSystem = SystemCoroutineFileSystem,
) : CoroutineFileSystem {
    private fun normalizedSegments(path: Path): List<String> {
        val collapsed = mutableListOf<String>()
        for (segment in path.toString().replace('\\', '/').trimStart('/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (collapsed.isNotEmpty()) collapsed.removeAt(collapsed.lastIndex)
                else -> collapsed += segment
            }
        }
        return collapsed
    }

    private fun hostPath(path: Path): Path =
        normalizedSegments(path).fold(root) { acc, segment -> Path(acc, segment) }

    private fun virtualPath(path: Path): Path {
        val segments = normalizedSegments(path)
        return Path(if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}")
    }

    override suspend fun exists(path: Path): Boolean = delegate.exists(hostPath(path))
    override suspend fun delete(path: Path, mustExist: Boolean) = delegate.delete(hostPath(path), mustExist)
    override suspend fun createDirectories(path: Path, mustCreate: Boolean) = delegate.createDirectories(hostPath(path), mustCreate)
    override suspend fun atomicMove(source: Path, destination: Path) = delegate.atomicMove(hostPath(source), hostPath(destination))
    override suspend fun metadataOrNull(path: Path): FileMetadata? = delegate.metadataOrNull(hostPath(path))
    override suspend fun fingerprintOrNull(path: Path): FileFingerprint? = delegate.fingerprintOrNull(hostPath(path))

    override suspend fun resolve(path: Path): Path {
        if (!delegate.exists(hostPath(path))) throw FileNotFoundException("Virtual path does not exist: $path")
        return virtualPath(path)
    }

    override suspend fun list(directory: Path): Collection<Path> {
        val base = virtualPath(directory)
        return delegate.list(hostPath(directory)).map { child -> Path(base, child.name) }
    }

    override suspend fun <R> useSource(path: Path, block: suspend (CoroutineRawSource) -> R): R =
        delegate.useSource(hostPath(path), block)

    override suspend fun <R> useSink(
        path: Path,
        append: Boolean,
        mustCreate: Boolean,
        block: suspend (CoroutineRawSink) -> R,
    ): R = delegate.useSink(hostPath(path), append, mustCreate, block)
}
