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
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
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
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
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
import io.ktor.server.routing.RoutingPipelineCall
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
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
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

/** Real Netty + auth/PG. Synthetic domain values and an explicit test-only owner, no product resources. */
internal class FrontendHttpFixture(
    val database: PostgresDatabase,
    val tokens: PostgresDeviceTokenStore,
    val registry: AgentCliCredentialRegistry,
    private val owner: CoroutineScope,
    val root: Path,
    val redis: SharedRedisClient,
    val admissionNamespace: String,
    val schedules: PostgresScheduleRepository,
) {
    lateinit var baseUrl: String
    var tlsClientContext: SSLContext? = null
    val operator = tokens.createToken("fixture-operator")
    val environment = tokens.createToken("fixture-daemon", TokenRole.EnvironmentAgent, EnvironmentId("fixture"))
    val host = AgentCliHostKey(FixtureAgent, "fixture-invocation", EnvironmentId("fixture"), ConnectionGeneration(1))
    val liveHost = AtomicReference<AgentCliHostKey?>(host)
    val cli = registry.issue(host)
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
            schedules.update(id) { record ->
                val now = Clock.System.now()
                val at = when (trigger) {
                    null -> record.triggerAt
                    is ScheduleTriggerSpec.At -> trigger.triggerAt
                    is ScheduleTriggerSpec.DelaySeconds -> now + trigger.seconds.seconds
                    is ScheduleTriggerSpec.Cron -> try {
                        nextCronTriggerAt(CronExpression(trigger.expression), now, TimeZone.currentSystemDefault())
                    } catch (_: IllegalArgumentException) {
                        throw BusinessRejected(BusinessErrorCode.INVALID_SCHEDULE)
                    }
                }
                val cron = if (trigger == null) record.cron else (trigger as? ScheduleTriggerSpec.Cron)?.expression
                record.copy(triggerAt = at, cron = cron, description = description ?: record.description)
            } ?: throw BusinessRejected(BusinessErrorCode.SCHEDULE_NOT_FOUND)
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
    block: suspend (FrontendHttpFixture) -> R,
): R = coroutineScope {
    val storage = CloudTestServices.fromEnvironment()
    val host = storage.pgHost
    require(host == "127.0.0.1") { "The fixture requires a separate loopback PostgreSQL instance" }
    val config = storage.postgres.config
    val pg = storage.postgres.credentials
    val readOnly = storage.postgres.readOnlyCredentials
    val schema = "fhp_fixture_" + UUID.randomUUID().toString().replace("-", "")
    val redisUri = storage.redisUri
    require(URI(redisUri).host == "127.0.0.1") { "The fixture requires a separate loopback Redis instance" }
    val redis = SharedRedisClient.open(RedisConnectionConfig(uri = redisUri))
    var subscriptionMultiplexerClose: (() -> Unit)? = null
    try {
    PostgresDatabase.open(config, pg).use { admin ->
        admin.transaction { exec("CREATE SCHEMA \"$schema\"") }
        try {
            PostgresDatabase.open(config.copy(schema = schema), pg, readOnly).use { db ->
                ensureKodexCloudPostgresSchema(db)
                grantReadOnlySqlRole(db, readOnly.username, enforceReadOnlyRole = false)
                val temp = Files.createTempDirectory("fhp-http-fixture-").toRealPath()
                val serviceScope = CoroutineScope(coroutineContext + kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job]))
                val tokenStore = PostgresDeviceTokenStore(db, clock)
                val registry = AgentCliCredentialRegistry(clock)
                val fixture = FrontendHttpFixture(db, tokenStore, registry, serviceScope, temp, redis, schema,
                    serviceScope.PostgresScheduleRepository(db))
                subscriptionMultiplexerClose = fixture.subscriptionMultiplexer::close
                val admission = CloudCommandAdmission(redis, fixture.admissionNamespace) { result ->
                    if (result == 1L && fixture.dropAdmissionReceipt.getAndSet(false)) {
                        fixture.droppedAdmissionReceipts.incrementAndGet()
                        awaitCancellation()
                    }
                    result
                }
                Files.createDirectory(temp.resolve("目录"))
                val web = Files.createDirectory(temp.resolve("web"))
                Files.writeString(web.resolve("index.html"), "<!doctype html><title>FHP wire fixture</title>")
                val fixtureTls = if (tls) fixtureTls(temp) else null
                fixture.tlsClientContext = fixtureTls?.clientContext
                val tlsConfig = fixtureTls?.config
                val server = CloudBackendServerConfig(
                    host = "127.0.0.1", port = 0, insecureHttp = !tls, tls = tlsConfig, staticDir = web.toString(),
                    sseMaxPerCredential = perCredential, sseMaxPerInstance = perInstance,
                )
                val keyStore = tlsConfig?.let(::loadPemKeyStore)
                val proxies = validateTransportConfig(server)
                val adminStore = CloudAdminStore(db)
                adminStore.initialize("fixture", AdminPasswordHash.hash(FixturePassword.toCharArray()))
                val password = CloudPasswordAuth(adminStore, null)
                val subscriptions = CloudBusinessSubscriptions(serviceScope, server, clock, frameBudget)
                fixture.subscriptions = subscriptions
                fixture.recheckNow = { subscriptions.reverifyActive() }
                val authentication = CloudBusinessAuthentication(TestBusinessProtocolVersion, server, proxies, db, tokenStore, registry) { key ->
                    fixture.revocationChecks.incrementAndGet()
                    fixture.liveHostHook.get()(key)
                    key == fixture.liveHost.get()
                }
                val hub = EnvironmentConnectionHub(tokenStore, server.environmentHub, { fixture.baseUrl }, agentCliRegistry = registry)
                val passkey = CloudPasskeyAuth(adminStore, CloudPasskeyStore(db), tokenStore, hub.backendInstanceId)
                val access = CloudAccessOperationsImpl(tokenStore, passkey.store, adminStore, password, "fixture", subscriptions::revokeDevice)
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
                        installCloudHttpRoutes(TestBusinessProtocolVersion, server, proxies, db, tokenStore, registry, adminStore, password, passkey,
                            CloudDeviceAuth(), hub, CloudOAuthCallbackHub(), subscriptions::revokeBrowser, { true }, { true })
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
                    if (listen) serviceScope.launch { listenForBrowserRevocations(db) { subscriptions.reverifyActive(browserOnly = true) } }
                    block(fixture)
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        subscriptions.stop()
                        serviceScope.cancel()
                        engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                        serviceScope.coroutineContext[kotlinx.coroutines.Job]?.join()
                        temp.toFile().deleteRecursively()
                    }
                }
            }
        } finally {
            admin.transaction { exec("DROP SCHEMA \"$schema\" CASCADE") }
        }
    }
    } finally {
        runCatching { subscriptionMultiplexerClose?.invoke() }
        redis.close()
    }
}

internal data class FixtureTls(val config: CloudTlsConfig, val clientContext: SSLContext)

internal fun fixtureTls(temp: Path): FixtureTls {
    val cert = temp.resolve("fixture.crt")
    val key = temp.resolve("fixture.key")
    val process = ProcessBuilder(
        "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", key.toString(), "-out", cert.toString(), "-days", "1",
        "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
    ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    check(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0) {
        process.destroyForcibly()
        "Could not generate a temporary TLS fixture key"
    }
    val certificate = Files.newInputStream(cert).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    val trust = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("fixture", certificate) }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    val context = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
    return FixtureTls(CloudTlsConfig(certificatePath = cert.toString(), privateKeyPath = key.toString()), context)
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
