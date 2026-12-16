package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.datetime.TimeZone
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import kotlin.io.path.name
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds

internal val FixtureAgent = AgentId(37)
internal const val FixtureNonce = 9_007_199_254_740_997L
internal val FixtureStream = TurnStream(RevertClock(FixtureNonce), TurnClock(1), "fixture-flow", 0)
internal const val FixtureFirstText = "a中🙂"
internal const val FixtureSecondText = "\r\n终"
internal const val FixturePassword = "isolated fixture original password"

/** Real Jetty, auth, PostgreSQL and Redis, with synthetic domain values and an isolated owner. */
internal class FrontendHttpFixture(
    val database: PostgresDatabase,
    val tokens: PostgresDeviceTokenStore,
    val registry: AgentCliCredentialRegistry,
    val cli: IssuedAgentCliCredential,
    private val owner: CoroutineScope,
    val root: Path,
    val redis: SharedRedisClient,
    val namespaces: CloudRedisNamespaces,
    val schedules: PostgresScheduleRepository,
) {
    val admissionNamespace: String get() = namespaces.commandAdmissionNamespace
    lateinit var baseUrl: String
    var tlsClientContext: SSLContext? = null
    val operator = tokens.createToken("fixture-operator")
    val environment = tokens.createToken("fixture-daemon", TokenRole.EnvironmentAgent, EnvironmentId("fixture"))
    val host = cli.hostKey
    val liveHost = AtomicReference<AgentCliHostKey?>(host)
    val observations = ConcurrentLinkedQueue<BusinessObservationEvent>()
    lateinit var subscriptions: CloudBusinessSubscriptions
        internal set
    private class SubmitAttempt(val requestId: String?, val nonceDigest: String?)
    private val submitAttempts = ConcurrentLinkedQueue<SubmitAttempt>()
    private val nonCommandNonceHeaders = AtomicInteger()
    val dropAdmissionReceipt = AtomicBoolean()
    val droppedAdmissionReceipts = AtomicInteger()
    val dropLogoutReceipt = AtomicBoolean()
    val subscriptionMultiplexer = CloudSubscriptionMultiplexer(redis, admissionNamespace)

    fun recordHttp(path: String, requestId: String?, nonce: List<String>?) {
        if (path == "/api/agents/${FixtureAgent.value}/messages") {
            submitAttempts.add(SubmitAttempt(requestId, nonce?.singleOrNull()?.let { commandAdmissionKey(admissionNamespace, it) }))
        } else if (nonce != null && (path.startsWith(GlobalBusinessRoutes.openSubscriptionStream.pathTemplate) ||
                path.startsWith("/api/v1/") || path.startsWith("/api/directories/") ||
                path.endsWith("/state") || path.endsWith("/changes") || path.startsWith("/api/agents/${FixtureAgent.value}/outputs/"))) {
            nonCommandNonceHeaders.incrementAndGet()
        }
    }

    fun admissionCounters(): String {
        val submits = submitAttempts.toList()
        val samePair = submits.takeLast(2).let { pair ->
            pair.size == 2 && pair[0].nonceDigest != null && pair[0].nonceDigest == pair[1].nonceDigest &&
                pair[0].requestId != null && pair[0].requestId == pair[1].requestId
        }
        return """"submitAttempts":${submits.size},"submitDistinctNonces":${submits.mapNotNull { it.nonceDigest }.toSet().size},""" +
            """"submitDistinctRequestIds":${submits.mapNotNull { it.requestId }.toSet().size},""" +
            """"submitTailSamePair":${if (samePair) 1 else 0},""" +
            """"submitMissingNonces":${submits.count { it.nonceDigest == null }},"nonCommandNonceHeaders":${nonCommandNonceHeaders.get()},""" +
            """"submitHandlers":${observations.count { it.operation == "A15" && it.stage == BusinessStage.Handler }},""" +
            """"submitDuplicates":${observations.count { it.operation == "A15" && it.stage == BusinessStage.End &&
                it.code == BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED }}"""
    }
    val liveHostHook = AtomicReference<suspend (AgentCliHostKey) -> Unit>({})
    lateinit var recheckNow: suspend () -> Unit
    val revocationChecks = AtomicInteger()
    val directoryCalls = AtomicInteger()
    val listEntered = CompletableDeferred<Unit>()
    val listCancelled = CompletableDeferred<Unit>()
    val listWaiting = AtomicInteger()
    val listCancelCount = AtomicInteger()
    val stateOpened = AtomicInteger()
    val stateReaders = AtomicInteger()
    val groupReaders = AtomicInteger()
    val contentTears = AtomicInteger()
    val accepted = AtomicInteger()
    val completed = AtomicInteger()
    val receiptEntered = CompletableDeferred<Unit>()
    val receiptCancelled = CompletableDeferred<Unit>()
    val boundInvocation = AtomicReference<String?>()
    val stopped = CompletableDeferred<Unit>()
    val dropReceipt = AtomicBoolean()
    val tearContent = AtomicBoolean()
    val beforeStateError = AtomicBoolean()
    val afterStateError = AtomicBoolean()
    val eofState = AtomicBoolean()
    val oversizedDirectory = AtomicBoolean()
    val stallSql = AtomicBoolean()
    @Volatile var listRelease: CompletableDeferred<Unit>? = null
    @Volatile var receiptRelease: CompletableDeferred<Unit>? = null
    @Volatile var workRelease: CompletableDeferred<Unit>? = null
    val state = MutableStateFlow<TurnState>(activeState())

    fun activeState(): TurnState = TurnState.Active(
        TurnLeaseId("fixture-lease"), FixtureStream.turnClock, TurnPhase.RequestLlm(FixtureStream),
    )

    fun control(action: String): Boolean {
        when (action) {
            "drop-submit" -> dropReceipt.set(true)
            "drop-logout-all" -> dropLogoutReceipt.set(true)
            "pause-submit" -> receiptRelease = CompletableDeferred()
            "release-submit" -> receiptRelease?.complete(Unit)
            "hold-work" -> workRelease = CompletableDeferred()
            "release-work" -> workRelease?.complete(Unit)
            "tear-content" -> tearContent.set(true)
            "retire-content" -> state.value = TurnState.NotActive
            "restore-state" -> state.value = activeState()
            "block-list" -> listRelease = CompletableDeferred()
            "release-list" -> listRelease?.complete(Unit)
            "before-state-error" -> beforeStateError.set(true)
            "after-state-error" -> afterStateError.set(true)
            "eof-state" -> eofState.set(true)
            "shutdown" -> owner.launch { delay(100.milliseconds); stopped.complete(Unit) }
            "slow-state" -> state.value = TurnState.Active(TurnLeaseId("s".repeat(12 * 1024 * 1024)))
            else -> return false
        }
        return true
    }

    fun register(routes: CloudBusinessRoutes, access: CloudAccessOperationsImpl) = with(routes) {
        unary(GlobalBusinessRoutes.validateDirectory) { _, query ->
            daemon {
                directoryCalls.incrementAndGet()
                directory(query)?.let { DirectoryValidationResult.Directory(it.toString()) }
                    ?: DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, root.toString())
            }
        }
        unary(GlobalBusinessRoutes.listDirectories) { _, query ->
            daemon {
                listEntered.complete(Unit)
                listRelease?.let { release ->
                    listWaiting.incrementAndGet()
                    try {
                        release.await()
                    } catch (failure: CancellationException) {
                        listCancelled.complete(Unit)
                        listCancelCount.incrementAndGet()
                        throw failure
                    } finally {
                        listWaiting.decrementAndGet()
                    }
                }
                if (oversizedDirectory.get()) {
                    DirectoryListResult.Directories(root.toString(), null, listOf(BackendChildDirectory("x".repeat(16 * 1024 * 1024), "fixture")))
                } else {
                    withContext(Dispatchers.IO) {
                        val dir = directory(query)
                        if (dir == null) DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory, root.toString())
                        else Files.list(dir).use { paths ->
                            val children = paths.filter { Files.isDirectory(it) }.map { BackendChildDirectory(it.toString(), it.name) }.toList()
                            DirectoryListResult.Directories(dir.toString(), dir.parent?.takeIf { it.startsWith(root) }?.toString(),
                                children.sortedWith(compareBy({ it.name.lowercase() }, { it.path })))
                        }
                    }
                }
            }
        }
        unary(StatelessAgentRoutes.head) { p, _ -> requireAgent(p.agentId); TimelineHead(FixtureStream.revertClock, 0) }
        stream(StatelessAgentRoutes.turnState) { p, _ ->
            requireAgent(p.agentId)
            stateOpened.incrementAndGet()
            if (beforeStateError.getAndSet(false)) throw BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
            val fail = afterStateError.getAndSet(false)
            val eof = eofState.getAndSet(false)
            flow {
                stateReaders.incrementAndGet()
                try {
                    when {
                        fail -> {
                            emit(state.value)
                            throw BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
                        }
                        eof -> emit(state.value)
                        else -> state.collect { emit(it) }
                    }
                } finally {
                    stateReaders.decrementAndGet()
                }
            }
        }
        stream(GlobalBusinessRoutes.unifiedSessionCatalogNonce) { _, _ ->
            flow {
                groupReaders.incrementAndGet()
                try {
                    emit(FixtureNonce)
                    awaitCancellation()
                } finally {
                    groupReaders.decrementAndGet()
                }
            }
        }
        stream(StatelessAgentRoutes.streamingContent) { p, cursor ->
            requireAgent(p.agentId)
            if (cursor != FixtureStream.streamingCursor(cursor.offset) || state.value != activeState()) {
                rejectBusiness(BusinessErrorCode.STREAM_NOT_CURRENT)
            }
            val deltas = listOf(
                StreamingDelta.PartStarted(0u),
                StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, FixtureFirstText),
                StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, FixtureSecondText),
                StreamingDelta.PartEnded(0u),
            )
            val watermark = deltas.size.toULong()
            if (cursor.offset > watermark) rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
            flow {
                emit(StreamingContentFrame.Snapshot(cursor, watermark))
                for (index in cursor.offset.toInt() until deltas.size) {
                    emit(StreamingContentFrame.Delta(cursor.copy(offset = index.toULong()), deltas[index]))
                }
                state.first { it != activeState() }
                rejectBusiness(BusinessErrorCode.STREAM_NOT_CURRENT)
            }
        }
        control(StatelessAgentRoutes.submit) { p, body ->
            requireAgent(p.agentId)
            if (body.expectedInvocationId?.let { it != host.invocationId } == true) throw BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
            if (body.content.isNotEmpty()) {
                val workGate = workRelease
                accepted.incrementAndGet()
                owner.launch { workGate?.await(); completed.incrementAndGet() }
                receiptEntered.complete(Unit)
                try {
                    receiptRelease?.await()
                } catch (failure: CancellationException) {
                    receiptCancelled.complete(Unit)
                    throw failure
                }
            }
            TurnControlAccepted(body.commandId)
        }
        unary(StatelessAgentRoutes.completeAgent) { p, body ->
            requireAgent(p.agentId)
            boundInvocation.set(body.expectedInvocationId)
            AgentCompletionReceipt(p.agentId, body.outcome)
        }
        unary(StatelessAgentRoutes.reopenAgent) { p, _ ->
            requireAgent(p.agentId)
            io.github.stream29.kodex.rpc.models.AgentReopenReceipt(p.agentId, true)
        }
        unary(GlobalBusinessRoutes.spawnSession) { _, body ->
            boundInvocation.set(body.source?.invocationId ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST))
            accepted.incrementAndGet()
            SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
        }
        unary(GlobalBusinessRoutes.getProviderCatalogs) { _, _ -> emptyList() }
        stream(GlobalBusinessRoutes.getProviderCatalogsFlow) { _, _ -> flow { emit(emptyList()); awaitCancellation() } }
        unary(GlobalBusinessRoutes.getMcpServers) { _, _ -> emptyList() }
        val sql = PostgresBackendAgentSqlService(database, database.ioDispatcher)
        unary(GlobalBusinessRoutes.queryAgentSql) { _, input ->
            if (stallSql.getAndSet(false)) awaitCancellation()
            sql.query(input.sql)
        }
        unary(GlobalBusinessRoutes.getAgentSqlSchema) { _, _ -> sql.schema() }
        unary(GlobalBusinessRoutes.revokeDeviceToken) { _, input -> access.revokeDeviceToken(input.id) }
        unary(GlobalBusinessRoutes.changeAccessPassword) { _, input -> access.changeAccessPassword(input) }
        unary(GlobalBusinessRoutes.logoutAllBrowserSessions) { _, _ -> access.logoutAllBrowserSessions() }
        unary(GlobalBusinessRoutes.deleteSchedule) { _, input -> schedules.delete(input.scheduleId) }
        unary(GlobalBusinessRoutes.listAllSchedules) { _, _ -> readManagedSchedules() }
        stream(GlobalBusinessRoutes.getSchedulesFlow) { _, _ ->
            schedules.changesNonce.map { readManagedSchedules() }.distinctUntilChanged()
        }
        unary(GlobalBusinessRoutes.updateSchedule) { _, input ->
            val (id, trigger, description) = input
            if (trigger == null && description == null) throw BusinessRejected(BusinessErrorCode.INVALID_SCHEDULE)
            try {
                schedules.update(id, trigger, description)
                    ?: throw BusinessRejected(BusinessErrorCode.SCHEDULE_NOT_FOUND)
            } catch (_: IllegalArgumentException) {
                throw BusinessRejected(BusinessErrorCode.INVALID_SCHEDULE)
            }
        }
        registerSubscriptionMultiplexer(subscriptionMultiplexer)
    }

    private suspend fun readManagedSchedules(): List<ManagedScheduleEntry> =
        schedules.listAll().map { ManagedScheduleEntry(it) }

    private fun requireAgent(id: AgentId) {
        if (id != FixtureAgent) throw BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
    }

    private fun directory(query: DirectoryQuery): Path? {
        if (query.environmentId != null && query.environmentId != "fixture") return null
        val candidate = runCatching {
            root.resolve(query.launchBaseDirectory).resolve(query.path).normalize().toRealPath()
        }.getOrNull() ?: return null
        return candidate.takeIf { it.startsWith(root) && Files.isDirectory(it) }
    }

}

private fun Application.installFixtureFaults(fixture: FrontendHttpFixture) {
    intercept(ApplicationCallPipeline.Plugins) {
        fixture.recordHttp(context.request.path(), context.request.headers[HttpHeaders.XRequestId],
            context.request.headers.getAll(BusinessCommandNonceHeader))
    }
    sendPipeline.intercept(ApplicationSendPipeline.After) {
        val path = context.request.path()
        val content = subject as? OutgoingContent ?: return@intercept
        if (path == "/api/agents/${FixtureAgent.value}/messages" &&
            (content.status ?: context.response.status()) == HttpStatusCode.Accepted &&
            fixture.dropReceipt.compareAndSet(true, false)
        ) {
            context.abortBusinessTransport()
            finish()
            throw CancellationException("Fixture discarded the accepted command receipt")
        }
        if (path == "/api/access/browser-sessions/logout-all" &&
            (content.status ?: context.response.status()) == HttpStatusCode.NoContent &&
            fixture.dropLogoutReceipt.compareAndSet(true, false)
        ) {
            context.abortBusinessTransport()
            finish()
            throw CancellationException("Fixture discarded the browser revocation receipt")
        }
        if (path == "/api/agents/${FixtureAgent.value}/streaming-content" &&
            content is OutgoingContent.WriteChannelContent &&
            content.contentType?.withoutParameters() == ContentType.Text.EventStream &&
            fixture.tearContent.get()
        ) {
            // Forward the watermark, part start and first delta, then split the next frame.
            proceedWith(object : OutgoingContent.WriteChannelContent() {
                override val status = content.status
                override val contentType = content.contentType
                override suspend fun writeTo(channel: ByteWriteChannel) = coroutineScope {
                    val conduit = ByteChannel(autoFlush = true)
                    val writer = launch {
                        try {
                            content.writeTo(conduit)
                        } finally {
                            conduit.flushAndClose()
                        }
                    }
                    var snapshots = 0
                    try {
                        while (true) {
                            val first = conduit.readLineStrict() ?: break
                            val frame = buildString {
                                appendLine(first)
                                if (first.isNotEmpty()) {
                                    do {
                                        val line = checkNotNull(conduit.readLineStrict())
                                        appendLine(line)
                                    } while (line.isNotEmpty())
                                }
                            }.encodeToByteArray()
                            if (first == "event: snapshot" && ++snapshots == 4 && fixture.tearContent.compareAndSet(true, false)) {
                                fixture.contentTears.incrementAndGet()
                                channel.writeFully("$first\n".encodeToByteArray())
                                channel.flush()
                                break
                            }
                            channel.writeFully(frame)
                            channel.flush()
                        }
                    } finally {
                        writer.cancel()
                        conduit.cancel(null)
                    }
                }
            })
        }
    }
}

internal suspend fun <R> withFrontendHttpFixture(
    recheckInterval: Duration = 15.seconds,
    timing: BusinessIoTiming = BusinessIoTiming(),
    perCredential: Int = CloudBackendServerConfig.DefaultSseMaxPerCredential,
    perInstance: Int = CloudBackendServerConfig.DefaultSseMaxPerInstance,
    frameBudget: Int = io.github.stream29.kodex.backend.http.BusinessSseInFlightBytes,
    listen: Boolean = true,
    tls: Boolean = false,
    clock: Clock = Clock.System,
    adminPool: CloudPostgresAdminPool? = null,
    sharedRedis: CloudSharedRedisFixture? = null,
    dedicatedRedis: Boolean = sharedRedis == null,
    enableReadOnlyPool: Boolean = true,
    block: suspend (FrontendHttpFixture) -> R,
): R = withIsolatedCloudStorage(
    adminPool = adminPool,
    sharedRedis = sharedRedis,
    prefix = "fhp_fixture",
    enableReadOnlyPool = enableReadOnlyPool,
    maxAppPoolSize = 6,
    maxReadOnlyPoolSize = 2,
    dedicatedRedis = dedicatedRedis,
    tempDirPrefix = "fhp-http-fixture-",
) { lease ->
    val host = lease.postgres.host
    require(host == "127.0.0.1") { "The fixture requires a separate loopback PostgreSQL instance" }
    require(URI(lease.redisUri).host == "127.0.0.1") { "The fixture requires a separate loopback Redis instance" }
    val db = lease.database
    val redis = lease.redis
    val namespace = lease.commandAdmissionNamespace
    val replicaId = UUID.randomUUID().toString()
    val onRevoked = authRevocationPublisher(redis, namespace)
    val tokenStore = PostgresDeviceTokenStore(db, clock, onRevoked = onRevoked)
    val registry = AgentCliCredentialRegistry(redis, namespace, replicaId)
    val cli = registry.issue(AgentCliHostKey(FixtureAgent, "fixture-invocation", EnvironmentId("fixture"), ConnectionGeneration(1)))
    val temp = lease.tempDir.toPath()
    coroutineScope {
        val serviceScope = CoroutineScope(coroutineContext + kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job]))
        val fixture = FrontendHttpFixture(
            db, tokenStore, registry, cli, serviceScope, temp, redis, lease.namespaces,
            serviceScope.PostgresScheduleRepository(db),
        )
        val admission = CloudCommandAdmission(redis, fixture.admissionNamespace) { result ->
            if (result == 1L && fixture.dropAdmissionReceipt.getAndSet(false)) {
                fixture.droppedAdmissionReceipts.incrementAndGet()
                awaitCancellation()
            }
            result
        }
        val web = withContext(Dispatchers.IO) {
            Files.createDirectory(temp.resolve("目录"))
            Files.createDirectory(temp.resolve("web")).also { webDir ->
                Files.writeString(webDir.resolve("index.html"), "<!doctype html><title>FHP wire fixture</title>")
            }
        }
        val fixtureTls = if (tls) withContext(Dispatchers.IO) { fixtureTls(temp) } else null
        fixture.tlsClientContext = fixtureTls?.clientContext
        val tlsConfig = fixtureTls?.config
        val server = lease.namespaces.serverConfig(
            host = "127.0.0.1",
            port = 0,
            insecureHttp = !tls,
            tls = tlsConfig,
            staticDir = web.toString(),
            sseMaxPerCredential = perCredential,
            sseMaxPerInstance = perInstance,
        )
        val keyStore = tlsConfig?.let(::loadPemKeyStore)
        val proxies = validateTransportConfig(server)
        val adminStore = CloudAdminStore(db, onRevoked = onRevoked)
        withContext(Dispatchers.IO) {
            adminStore.initialize("fixture", AdminPasswordHash.hash(FixturePassword.toCharArray()))
        }
        val password = CloudPasswordAuth(adminStore, null, redis, namespace)
        val subscriptions = CloudBusinessSubscriptions(serviceScope, server, clock, frameBudget)
        fixture.subscriptions = subscriptions
        fixture.recheckNow = { subscriptions.reverifyActive() }
        val authentication = CloudBusinessAuthentication(TestBusinessProtocolVersion, server, proxies, db, tokenStore, registry) { key ->
            fixture.revocationChecks.incrementAndGet()
            fixture.liveHostHook.get()(key)
            key == fixture.liveHost.get()
        }
        val hub = EnvironmentConnectionHub(
            tokenStore, server.environmentHub, { fixture.baseUrl }, clock, registry, redis, redis.bus, namespace, replicaId,
        )
        val passkey = CloudPasskeyAuth(adminStore, CloudPasskeyStore(db), tokenStore, hub.backendInstanceId)
        val access = CloudAccessOperationsImpl(
            tokenStore, passkey.store, adminStore, password, "fixture", subscriptions::revokeDevice,
            connectStore = CloudEnvironmentConnectStore(redis, tokenStore, namespace, clock),
        )
        registry.setRevocationListener(subscriptions::revokeAgentCli)
        val engine = embeddedServer(Jetty, configure = {
            configureCloudJetty(enableHttp2 = true)
            if (keyStore == null) connector { this.host = host; port = 0 }
            else sslConnector(
                keyStore.keyStore, keyStore.keyAlias, { keyStore.keyStorePassword }, { keyStore.privateKeyPassword },
            ) { this.host = host; port = 0 }
        }) {
            installTrustedForwardedHeaders(proxies)
            installCloudJsonAndStatusPages()
            installCloudCallObservabilityAndCompression()
            installCloudSecurityAndAuthPlugins(server, proxies, db, tokenStore, registry)
            installFixtureFaults(fixture)
            routing {
                installCloudHttpRoutes(TestBusinessProtocolVersion, server, redis, proxies, db, tokenStore, registry, adminStore, password, passkey,
                    CloudDeviceAuth(db, tokenStore), hub, null, onBrowserSessionRevoked = subscriptions::revokeBrowser,
                    checkRedisReady = { redis.ping() }, checkTurnWakeupWorkerReady = { true })
                installCloudBusinessRoutes(authentication::authenticate, subscriptions, admission, access = { access },
                    timing, { observation ->
                        logBusinessObservation(observation)
                        fixture.observations.add(observation)
                    }) { fixture.register(this, access) }
                post("/__fixture/control/{action}") {
                    if (runCatching { authentication.authenticate(call) }.getOrNull()?.caller != BusinessCaller.OperatorBearer) {
                        call.respond(HttpStatusCode.Forbidden)
                    } else if (call.parameters["action"]?.let(fixture::control) == true) call.respond(HttpStatusCode.NoContent)
                    else call.respond(HttpStatusCode.NotFound)
                }
                get("/__fixture/status") {
                    if (runCatching { authentication.authenticate(call) }.getOrNull()?.caller != BusinessCaller.OperatorBearer) {
                        call.respond(HttpStatusCode.Forbidden)
                    } else call.respondText(
                        """{"accepted":${fixture.accepted.get()},"completed":${fixture.completed.get()},""" +
                            """"listWaiting":${fixture.listWaiting.get()},"listCancelled":${fixture.listCancelCount.get()},""" +
                            """"stateOpened":${fixture.stateOpened.get()},"stateReaders":${fixture.stateReaders.get()},""" +
                            """"groupReaders":${fixture.groupReaders.get()},"contentTears":${fixture.contentTears.get()},${fixture.admissionCounters()}}""",
                        ContentType.Application.Json,
                    )
                }
                installCloudStaticWebRoutes(server)
            }
        }
        try {
            engine.startSuspend(wait = false)
            fixture.baseUrl = "${if (tls) "https" else "http"}://127.0.0.1:${engine.engine.resolvedConnectors().single().port}"
            serviceScope.launch {
                while (true) {
                    delay(recheckInterval)
                    subscriptions.reverifyActive()
                }
            }
            if (listen) serviceScope.launch { listenForAuthRevocations(redis.bus, namespace) { subscriptions.reverifyActive() } }
            block(fixture)
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) {
                registry.setRevocationListener(null)
                subscriptions.stop()
                serviceScope.cancel()
                try {
                    engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                } finally {
                    hub.closeAll()
                    serviceScope.coroutineContext[kotlinx.coroutines.Job]?.join()
                    fixture.subscriptionMultiplexer.close()
                    // The fault-injection case closes its dedicated client; its lease scrubs the namespace.
                    if (!redis.isClosed) registry.revokeOwnedEphemeral(replicaId)
                }
            }
        }
    }
}

internal data class FixtureTls(val config: CloudTlsConfig, val clientContext: SSLContext)

internal fun fixtureTls(temp: Path): FixtureTls {
    val cert = temp.resolve("fixture.crt").toFile()
    val key = temp.resolve("fixture.key").toFile()
    generateLoopbackSelfSignedCert(cert, key)
    return FixtureTls(
        config = CloudTlsConfig(certificatePath = cert.absolutePath, privateKeyPath = key.absolutePath),
        clientContext = loadTrustingSslContext(cert),
    )
}

/** Run through :app-cloud-backend:frontendHttpFixture. Credentials go only to a private temporary manifest. */
internal object FrontendHttpFixtureMain {
    @JvmStatic fun main(args: Array<String>) = runBlocking<Unit> {
        val manifest = Path.of(checkNotNull(System.getenv("KODEX_FHP_FIXTURE_MANIFEST")) {
            "Set KODEX_FHP_FIXTURE_MANIFEST to a new file in a private temporary directory."
        })
        withFrontendHttpFixture { fixture ->
            val contents = """
                url=${fixture.baseUrl}
                business_protocol=$TestBusinessProtocolVersion
                web_root=${fixture.root.resolve("web")}
                operator=${fixture.operator.plaintextToken}
                agent_cli=${fixture.cli.plaintextToken}
                agent=${FixtureAgent.value}
                invocation=${fixture.host.invocationId}
                nonce=$FixtureNonce
                flow_id=${FixtureStream.flowId}
                turn_clock=${FixtureStream.turnClock.value}
                environment=${fixture.host.environmentId.value}
            """.trimIndent() + "\n"
            val temporaryManifest = Files.createTempFile(manifest.toAbsolutePath().parent, ".fhp-manifest-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            try {
                Files.writeString(temporaryManifest, contents)
                // createLink is atomic and does not replace a preexisting path.
                Files.createLink(manifest, temporaryManifest)
                try {
                    fixture.stopped.await()
                } finally {
                    Files.deleteIfExists(manifest)
                }
            } finally {
                Files.deleteIfExists(temporaryManifest)
            }
        }
    }
}
