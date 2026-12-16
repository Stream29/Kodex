package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentExecutor
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.ImageData
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.AgentAskDisabled
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.request.request
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.path
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val testEnvironment = EnvironmentId("fixture")
// The fixture serves an empty remote catalog, so cwd changes revalidate against the built-in catalog.
private val fixtureModel = OpenAiModelId("gpt-6.2-sol")
private val answer = RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf("yes"))))
private val questions = RequestUserInputArgs(listOf(
    RequestUserInputQuestion(id = "choice", header = "Pick", question = "Confirm?", options = null),
))

private class ControlledTurnStore(val actual: TurnStore) : TurnStore by actual {
    @Volatile var onStop: suspend (AgentId, TurnLeaseId?) -> Unit = { _, _ -> }
    @Volatile var onEnqueue: (AgentId, TurnControl) -> Unit = { _, _ -> }
    override suspend fun signalCancel(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult {
        onStop(agentId, expectedLeaseId)
        return actual.signalCancel(agentId, expectedLeaseId)
    }
    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission {
        onEnqueue(agentId, control)
        return actual.enqueueControl(agentId, control, deduplicationScope, notAfterMs)
    }
}

private class AgentStorageHolder(
    val database: PostgresDatabase,
    val redis: SharedRedisClient,
    val root: java.nio.file.Path,
    val operator: IssuedDeviceToken,
    val environment: IssuedDeviceToken,
)

private class AgentHttpFixture(
    val url: String,
    val cliUrl: String,
    val services: BackendServices,
    val turns: ControlledTurnStore,
    val fixture: AgentStorageHolder,
    val hub: EnvironmentConnectionHub,
    val registry: AgentCliCredentialRegistry,
    val dropReply: AtomicReference<String?>,
    val observations: ConcurrentLinkedQueue<BusinessObservationEvent>,
    val daemon: ClientAgentDaemon,
    val providerId: String,
    val terminalKeyPrefix: String,
) {
    val repo get() = services.sessionRepository
    val operator get() = fixture.operator.plaintextToken
    suspend fun storage(id: AgentId): MutableKodexAgentStorage =
        assertIs<MutableKodexAgentStorage>(repo.getAgentStorage(id))

    suspend fun root(active: Boolean = true, askMode: RequestUserInputMode = RequestUserInputMode.AskUser): AgentId {
        val settings = cloudResponsesSettings(testEnvironment.value, fixture.root.toString(), fixtureModel, providerId = providerId)
            .copy(requestUserInputMode = askMode)
        val id = repo.create(settings.cwd, settings.runner.providerConfig)
        storage(id).initialize(settings)
        if (active) repo.open(id)
        return id
    }
    private suspend fun cliHost(id: AgentId, invocation: String? = null, generation: ConnectionGeneration? = null) =
        AgentCliHostKey(
            id, invocation ?: repo.openSessions.value.getValue(id).runtime.invocationId, testEnvironment,
            generation ?: checkNotNull(hub.activeGeneration(testEnvironment)),
        )
    suspend fun cli(id: AgentId, invocation: String? = null, generation: ConnectionGeneration? = null): String =
        registry.issue(cliHost(id, invocation, generation)).plaintextToken
    suspend fun <R> withLiveCli(id: AgentId, block: suspend (TestCloudCliCommands) -> R): R {
        val lease = TurnLeaseId(UUID.randomUUID().toString())
        turns.actual.startTurn(id, lease)
        return try {
            registry.withTestCliToken(cliHost(id)) { token ->
                HttpClient(CIO).use { http -> block(TestCloudCliCommands(http, cliUrl, token)) }
            }
        } finally {
            withContext(NonCancellable) { turns.actual.releaseAndWake(id, lease) }
        }
    }
    suspend fun <R> business(token: String = operator, block: suspend CoroutineScope.(TestBusinessPorts) -> R): R =
        withBearerBusinessHttpClient(url, token, TestBusinessProtocolVersion, { config -> HttpClient(CIO) { config(this) } }, allowInsecureLoopback = true) {
            block(TestBusinessPorts(it))
        }
    suspend fun <R> global(token: String = operator, block: suspend CoroutineScope.(GlobalBusiness) -> R): R =
        withBearerBusinessHttpClient(url, token, TestBusinessProtocolVersion, { config -> HttpClient(CIO) { config(this) } }, allowInsecureLoopback = true) {
            block(TestBusinessPorts(it).global)
        }
}

private suspend fun withRealAgentHttp(
    adminPool: CloudPostgresAdminPool? = null,
    sharedRedis: CloudSharedRedisFixture? = null,
    createClient: () -> OpenAiClient,
    run: suspend CoroutineScope.(AgentHttpFixture) -> Unit,
) = withTimeout(75.seconds) {
    withIsolatedCloudStorage(
        adminPool = adminPool,
        sharedRedis = sharedRedis,
        prefix = "agent_biz",
        enableReadOnlyPool = false,
        maxAppPoolSize = 6,
    ) { lease ->
        val tokens = PostgresDeviceTokenStore(lease.database)
        val operator = tokens.createToken("agent-biz-operator")
        val environment = tokens.createToken("agent-biz-daemon", TokenRole.EnvironmentAgent, testEnvironment)
        val holder = AgentStorageHolder(lease.database, lease.redis, lease.tempDir.toPath(), operator, environment)
        RedisTurnStore(
            client = lease.redis,
            keyPrefix = lease.turnKeyPrefix,
            wakeupStreamKey = lease.wakeupStreamKey,
        ).use { redisTurns ->
            val turns = ControlledTurnStore(redisTurns)
            val cfg = lease.namespaces.serverConfig()
            val bridge = CloudEnvironmentRuntimeBridge(dispatcher = lease.database.ioDispatcher, sharedRedis = lease.redis)
            val providerRepo = PostgresProviderRepository(lease.database)
            val now = kotlin.time.Clock.System.now()
            val seededOAuth = providerRepo.createOAuth(
                label = "FHP-05 Fixture OAuth",
                payload = io.github.stream29.kodex.cli.auth.CredentialWritePayload(
                    authMode = "chatgpt",
                    accountId = "acct-fixture",
                    email = "fixture@example.com",
                    planType = io.github.stream29.kodex.openai.OpenAiSubscriptionPlan.Pro,
                    tokens = io.github.stream29.kodex.openai.OpenAiSubscriptionTokens(
                        idToken = "id-tok",
                        accessToken = "access-tok",
                        refreshToken = "refresh-tok",
                        accountId = "acct-fixture",
                    ),
                    expiresAt = now + 3600.seconds,
                    lastRefreshAt = now,
                ),
                now = now,
            )
            val seededProviderId = (seededOAuth as io.github.stream29.kodex.cli.auth.ProviderMutationResult.Success).record.id
            withBackendServicesWithPersistence(
                settingsPersistence = PostgresUnifiedSettingsPersistence(holder.database, lease.redis, lease.commandAdmissionNamespace),
                defaults = defaultBackendSettings().copy(
                    newSession = io.github.stream29.kodex.cli.settings.KodexNewSessionSettings(
                        providerConfig = AgentProviderConfig.Responses(seededProviderId, fixtureModel).toSelection(),
                    ),
                    toolRouting = io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings(
                        webSearchProviderId = seededProviderId,
                        imageProviderId = seededProviderId,
                    ),
                    sessionTitle = SessionTitleSettings(),
                ),
                createClient = { createClient() },
                providerRepository = providerRepo,
                turnStore = turns,
                createPersistence = { owner, dependencies, admission ->
                    createPostgresBackendPersistence(owner, lease.database, dependencies, admission, environmentBridge = bridge)
                },
            ) { services ->
                // Fault injection uses a second loopback listener over the same services and daemon.
                RedisTurnWakeups(
                    sharedClient = lease.redis,
                    streamKey = lease.wakeupStreamKey,
                    consumerGroup = lease.wakeupConsumerGroup,
                ).use { wakeups ->
                withCloudBackendServer(
                    TestBusinessProtocolVersion, cfg, lease.database, tokens, services, checkRedisReady = { lease.redis.ping() },
                    environmentBridge = bridge,
                    turnStore = turns,
                    turnWakeupSource = wakeups.asTurnWakeupSource(),
                    enableTurnWatchdog = false,
                    sharedRedis = lease.redis,
                ) { cloud ->
                    val processExecutor = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(holder.root.toString()))
                    val executor = object : ClientAgentExecutor by processExecutor {
                        override suspend fun execute(callId: ExecutionCallId, agentId: AgentId?, operation: EnvironmentOperation,
                            injectedEnv: Map<String, String>) =
                            processExecutor.execute(callId, agentId,
                                if (operation is EnvironmentOperation.SpawnTerminal) operation.copy(tty = false) else operation,
                                injectedEnv)
                    }
                    val daemon = ClientAgentDaemon(
                        ClientAgentConfig(
                            backendUrl = "http://127.0.0.1:${cloud.boundPort}", environmentId = testEnvironment,
                            token = environment.plaintextToken, displayName = "FHP-05 fixture",
                            expectedBackendInstanceId = cloud.backendInstanceId, allowInsecureLoopback = true,
                        ), executor,
                        protocolVersion = TestBusinessProtocolVersion,
                    )
                    val observations = ConcurrentLinkedQueue<BusinessObservationEvent>()
                    val drop = AtomicReference<String?>()
                    val subscriptions = CloudBusinessSubscriptions(this, cfg)
                    val hub = cloud.environmentHub
                    val registry = hub.agentCliRegistry
                    val auth = CloudBusinessAuthentication(TestBusinessProtocolVersion, cfg, validateTransportConfig(cfg), lease.database, tokens, registry) { host ->
                        val owner = services.sessionRepository.openSessions.value[host.agentId]
                        owner != null && owner.isActive && owner.runtime.invocationId == host.invocationId &&
                            hub.activeGeneration(host.environmentId) == host.connectionGeneration &&
                            services.sessionRepository.getAgentCwd(host.agentId)?.environmentId == host.environmentId.value &&
                            services.sessionRepository.openSessions.value[host.agentId] === owner && owner.isActive
                    }
                    val http = embeddedServer(Jetty, configure = {
                        configureCloudJetty(enableHttp2 = true)
                        connector { host = "127.0.0.1"; port = 0 }
                    }) {
                        installCloudCallObservabilityAndCompression()
                        installCloudSecurityAndAuthPlugins(cfg, validateTransportConfig(cfg), lease.database, tokens, registry)
                        sendPipeline.intercept(ApplicationSendPipeline.After) {
                            val path = context.request.path()
                            val content = subject as? OutgoingContent ?: return@intercept
                            val selected = drop.get()
                            if (selected != null && path == selected &&
                                (content.status ?: context.response.status()).let {
                                    it == HttpStatusCode.NoContent || it == HttpStatusCode.OK || it == HttpStatusCode.Accepted
                                } &&
                                drop.compareAndSet(selected, null)) {
                                context.abortBusinessTransport()
                                finish()
                                throw CancellationException("FHP-05 discarded the actual receipt")
                            }
                        }
                        routing {
                            installCloudBusinessRoutes(
                                auth::authenticate, subscriptions, CloudCommandAdmission(lease.redis, lease.commandAdmissionNamespace),
                                access = { error("Access operations are not used by this fixture") },
                                observe = {
                                    logBusinessObservation(it)
                                    observations.add(it)
                                },
                            ) {
                                registerAgentDomains(services)
                                registerGlobalDomains(services)
                                registerEnvironmentTerminalDomains(CloudTerminalOperations(hub, checkNotNull(hub.terminalStore), lease.database))
                            }
                        }
                    }
                    val revocations = launch {
                        listenForAuthRevocations(lease.redis.bus, lease.commandAdmissionNamespace) {
                            subscriptions.reverifyActive()
                        }
                    }
                    try {
                        daemon.start()
                        withTimeout(15.seconds) {
                            daemon.state.first { it is ClientAgentSessionState.Connected }
                            hub.environments.first { items -> items.any { it.environmentId == testEnvironment } }
                        }
                        http.startSuspend(wait = false)
                        val url = "http://127.0.0.1:${http.engine.resolvedConnectors().single().port}"
                        run(AgentHttpFixture(url, "http://127.0.0.1:${cloud.boundPort}", services, turns, holder, hub, registry, drop, observations, daemon, seededProviderId, lease.terminalKeyPrefix))
                    } finally {
                        withContext(NonCancellable) {
                            revocations.cancelAndJoin()
                            subscriptions.stop()
                            http.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                            daemon.shutdown()
                            executor.close()
                        }
                    }
                }
                }
            }
        }
    }
}

private suspend fun rejected(code: BusinessErrorCode, effect: BusinessEffect? = null, request: suspend () -> Any?) {
    val error = assertIs<BusinessCallFailure.Reported>(assertFailsWith<BusinessCallException> { request() }.failure).error
    assertEquals(code, error.code)
    if (effect != null) assertEquals(effect, error.effect)
}

private suspend fun unconfirmed(request: suspend () -> Any?) {
    assertEquals(BusinessCallFailure.Unconfirmed, assertFailsWith<BusinessCallException> { request() }.failure)
}

private fun finalResponse(text: String): Flow<ResponsesStreamEvent> = flow {
    val item = ResponseItem.Message(
        id = ResponseItemId("msg-$text"), role = MessageRole.Assistant, content = emptyList(), phase = MessagePhase.FinalAnswer,
    )
    emit(ResponsesStreamEvent.OutputItemAdded(0, item))
    emit(ResponsesStreamEvent.OutputItemDone(0, item.copy(content = listOf(ContentItem.OutputText(text)))))
    emit(ResponsesStreamEvent.Completed(Response(id = "resp-$text", endTurn = true)))
}

// Seed history without enqueueing a Steer that would start a competing turn.
private suspend fun MutableKodexAgentStorage.appendUserMessage(content: List<ContentItem>) =
    seedCommits(StableUserMessage(content))

private suspend fun AgentBusiness.stateAtHead(agentId: AgentId, head: TimelineHead? = null): AgentStateSnapshot =
    snapshot(agentId, AgentSnapshotQuery.Core(head ?: observeHead(agentId).first())).core.state

private fun AgentSnapshotResult.Open.recordFirstPacket(history: String) {
    val bytes = AgentBusinessRoutes.snapshot.encodeValue(this).encodeToByteArray()
    val gzip = ByteArrayOutputStream()
    GZIPOutputStream(gzip).use { it.write(bytes) }
    println("A67.Open history=$history head=${head.headIndex} scannedRange=${window.scannedRange?.toIntRange()} " +
        "rows=${window.items.size} bytes=${bytes.size} gzipBytes=${gzip.size()}")
}

private fun ControlsSnapshot.pendingMessages() =
    commands.filterIsInstance<TurnControl.Steer>().flatMap { it.events }.filterIsInstance<StableUserMessage>()

private suspend fun AgentHttpFixture.turnError(
    api: GlobalBusiness,
    id: AgentId,
    commandId: String,
    admit: suspend () -> Unit,
): TurnError = coroutineScope {
    val ready = CompletableDeferred<Unit>()
    val probe = TurnError("ready-$commandId", "resume", "FIXTURE_READY", "Subscription readiness probe")
    val result = async {
        api.turnErrors().first { (agentId, error) ->
            if (agentId != id) return@first false
            if (error == probe) ready.complete(Unit)
            error.commandId == commandId
        }.error
    }
    val handshake = launch {
        // Errors are live only; wait for an actual frame before admitting the command.
        while (!ready.isCompleted) {
            turns.actual.publishTurnError(id, probe)
            delay(25)
        }
    }
    try {
        ready.await()
        admit()
        result.await()
    } finally {
        handshake.cancelAndJoin()
        result.cancelAndJoin()
    }
}

// Match Q01's storage selection: these HTTP fixtures all use real PG and Redis.
val frontendHttpFoundationTestAgentBusiness by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    suspend fun withAgentHttp(
        createClient: () -> OpenAiClient = { mockCloudTurnClient(listOf(fixtureModel)) },
        run: suspend CoroutineScope.(AgentHttpFixture) -> Unit,
    ) = withRealAgentHttp(adminPool(), sharedRedis(), createClient, run)

    test("A52 exposes ClearPending public fields verbatim and A67 Core reports Error capabilities") {
        withAgentHttp { f ->
            val id = f.root(active = false)
            val head = f.storage(id).currentHead()
            val lease = TurnLeaseId("hold-clear-pending")
            f.turns.actual.startTurn(id, lease)
            try {
                val command = TurnControl.ClearPending("clear-pending", head.revertClock, includeAwaits = false)
                assertEquals(ControlAdmission.Accepted, f.turns.actual.enqueueControl(id, command))
                val queued = f.turns.actual.listControlsWithVersion(id)
                assertEquals(command, queued.commands.single())
                f.business { ports ->
                    val snapshot = ports.agent.observeControlsSnapshot(id).first()
                    assertEquals(queued, snapshot)
                }
                assertEquals(queued, f.turns.actual.listControlsWithVersion(id))
            } finally {
                withContext(NonCancellable) { f.turns.actual.releaseAndWake(id, lease) }
            }
            val storage = f.storage(id)
            val frontier = storage.currentMainTrackFrontier()
            val errorIndex = storage.commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(StableError("empty failure")),
            )
            f.business { ports ->
                assertEquals(
                    AgentStateSnapshot.Error(canResume = false, canCompact = false),
                    ports.agent.stateAtHead(id, TimelineHead(frontier.revertClock, errorIndex)),
                )
            }
        }
    }

    test("message authors come from the verified CLI invocation, not the steer payload") {
        withAgentHttp { f ->
            val caller = f.root()
            val target = f.root()
            val callerLease = TurnLeaseId("cli-author-host")
            f.turns.actual.startTurn(caller, callerLease)
            f.business { it.agent.renameSession(caller, "Verified source") }
            val lease = TurnLeaseId("hold-messages")
            f.turns.actual.startTurn(target, lease)
            try {
                val content = listOf(ContentItem.InputText("hello"))
                f.business(f.cli(caller)) { ports ->
                    val api = ports.agent
                    val epoch = api.observeHead(target).first().revertClock
                    val request = TurnControlRequests.Submit("cli-author", content, epoch)
                    assertEquals("cli-author", api.submit(target, request).commandId)
                    // Renaming the author cannot change the fingerprint of an already admitted command.
                    f.business {
                        it.agent.renameSession(caller, "Renamed source")
                        assertEquals("Renamed source", f.services.agent.getSessionName(caller))
                    }
                    assertEquals("cli-author", api.submit(target, request).commandId)
                }
                f.business { ports ->
                    val api = ports.agent
                    val epoch = api.observeHead(target).first().revertClock
                    assertEquals("operator-author", api.submit(target, TurnControlRequests.Submit("operator-author", content, epoch)).commandId)
                    val received = api.observeControlsSnapshot(target).first().pendingMessages()
                    assertEquals(listOf(caller, null), received.map { it.authorAgentId })
                    assertEquals(listOf(null, null), received.map { it.authorName })
                }
            } finally {
                f.turns.actual.releaseAndWake(target, lease)
                f.turns.actual.releaseAndWake(caller, callerLease)
            }
        }
    }

    test("stateless registrations deny unauthenticated and EnvironmentAgent; retired paths are absent") {
        withAgentHttp { f ->
            val peer = f.root()
            val endpoints = AgentBusinessRoutes.all.associate { (it.method to it.pathTemplate) to it.id }
            // The retired descriptors no longer exist in AgentBusinessRoutes.
            val retired = listOf(
                BusinessHttpMethod.POST to "/api/subagents/spawn",
                BusinessHttpMethod.POST to "/api/agents/{agentId}/keep-alive",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/history/cache-nonce",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/history/cache-nonce/changes",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/history/latest-index",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/history/latest-index/changes",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/state",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/state/changes",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/outputs/{nonce}/parts/{textKey}",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/pending-steer",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/pending-steer/changes",
                BusinessHttpMethod.POST to "/api/agents/{agentId}/asks",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/asks/{askId}/await",
                BusinessHttpMethod.POST to "/api/agents/{agentId}/provider/web-search",
                BusinessHttpMethod.POST to "/api/agents/{agentId}/provider/images",
                BusinessHttpMethod.POST to "/api/agents/{agentId}/turn/request-resume",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/turn/running",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/turn/running/changes",
                BusinessHttpMethod.POST to "/api/agents/{agentId}/controls",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/controls/{commandId}/result",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/turn/lease",
                BusinessHttpMethod.GET to "/api/agents/{agentId}/turn/lease/changes",
            )
            val ops = mutableSetOf<String>()
            HttpClient(CIO).use { client ->
                for ((method, template) in endpoints.keys + retired) {
                    val path = template.replace("{agentId}", peer.value.toString())
                        .replace("{askId}", "1").replace("{nonce}", "1").replace("{textKey}", "AAAAAAAAAAAAAAAAAAAAAA")
                        .replace("{commandId}", "command-1")
                    suspend fun status(bearer: String?) = client.request(f.url + path) {
                        header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                        this.method = if (method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post
                        bearer?.let { bearerAuth(it) }
                    }.status
                    val op = endpoints[method to template]
                    if (op == null) {
                        assertEquals(HttpStatusCode.NotFound, status(f.operator), template)
                    } else {
                        assertEquals(HttpStatusCode.Unauthorized, status(null), op)
                        assertEquals(HttpStatusCode.Forbidden, status(f.fixture.environment.plaintextToken), op)
                        ops += op
                    }
                }
            }
            assertEquals(AgentBusinessRoutes.all.map { it.id }.toSet(), ops)
            assertEquals(ops, f.observations.map { it.operation }.toSet())
            assertTrue(f.observations.none { it.stage == BusinessStage.Handler || it.stage == BusinessStage.Admission })
        }
    }

    test("A57 receipt loss: stable command ID deduplicates replay, rejects changed payload, and preserves FIFO") {
        val entered = CompletableDeferred<List<List<ContentItem>>>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withAgentHttp(createClient = {
            mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                createResponse { request ->
                    val call = calls.incrementAndGet()
                    entered.complete(
                        request.input.filterIsInstance<ResponseItem.Message>()
                            .filter { it.role == MessageRole.User }
                            .map { it.content }
                            .takeLast(2),
                    )
                    flow {
                        release.await()
                        finalResponse("confirmed-$call").collect { emit(it) }
                    }
                }
            }
        }) { f ->
            val id = f.root(active = false)
            val remoteLease = TurnLeaseId("hold-fifo-until-observed")
            f.turns.actual.startTurn(id, remoteLease)
            f.business { ports ->
                val a = ports.agent
                val target = "/api/agents/${id.value}/messages"
                val first = TurnControlRequests.Submit("fifo-first", listOf(ContentItem.InputText("first")))
                val second = TurnControlRequests.Submit("fifo-second", listOf(ContentItem.InputText("second")))
                for (request in listOf(first, second)) {
                    f.dropReply.set(target)
                    unconfirmed { a.submit(id, request) }
                    assertNull(f.dropReply.get(), "receipt fault must have been reached")
                    assertEquals(request.commandId, a.submit(id, request).commandId)
                }
                rejected(CONTROL_PAYLOAD_CONFLICT, BusinessEffect.NotApplied) {
                    a.submit(id, first.copy(content = second.content))
                }
                rejected(AGENT_NOT_FOUND, BusinessEffect.NotApplied) {
                    a.submit(id, first.copy(commandId = "stale-invocation", expectedInvocationId = "old-invocation"))
                }
                assertNull(f.repo.openSessions.value[id], "queries and shared submit must not open the Agent")
                val fifo = a.observeControlsSnapshot(id).first().pendingMessages()
                assertEquals(listOf("first", "second"), fifo.flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text })
                f.turns.actual.releaseAndWake(id, remoteLease)
                // The already queued second steer preempts generation for the first;
                // the single model request must see both durable messages in FIFO order.
                assertEquals(listOf(first.content, second.content), entered.await())
                assertIs<TurnState.Active>(a.observeTurnState(id).first())
                release.complete(Unit)
                a.observeTurnState(id).first { it == TurnState.NotActive }
                assertEquals(1, calls.get())
                assertTrue(a.observeControlsSnapshot(id).first().commands.isEmpty())
                assertEquals(AgentStateSnapshot.AssistantFinal, a.stateAtHead(id))
                val storage = f.storage(id)
                val messages = storage.getFirstCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.UserMessage))
                assertEquals(listOf(first.content, second.content), messages.map { assertIs<StableUserMessage>(it.commit).content })
            }
        }
    }

    test("A65 compares the captured lease against real Redis after replacement") {
        withAgentHttp { f ->
            val id = f.root(active = false)
            val captured = CompletableDeferred<String?>()
            val release = CompletableDeferred<Unit>()
            val old = TurnLeaseId("old")
            val replacement = TurnLeaseId("replacement")
            f.turns.actual.startTurn(id, old)
            f.turns.onStop = { _, leaseId -> captured.complete(leaseId?.value); release.await() }
            f.business { ports ->
                val a = ports.agent
                val observed = assertIs<TurnState.Active>(a.observeTurnState(id).first())
                val stop = async { a.stop(id, AgentControlStopRequest(observed.leaseId)) }
                assertEquals("old", captured.await())
                f.turns.actual.releaseAndWake(id, old)
                f.turns.actual.startTurn(id, replacement)
                release.complete(Unit)
                assertEquals(StopResult.LeaseChanged, stop.await())
                assertEquals(TurnState.Active(replacement), f.turns.actual.getTurnState(id))
                assertEquals(StopResult.LeaseChanged, a.stop(id, AgentControlStopRequest(null)))
                f.dropReply.set("/api/agents/${id.value}/controls/stop")
                unconfirmed { a.stop(id, AgentControlStopRequest(replacement)) }
                assertEquals(TurnPhase.Cancelling, assertIs<TurnState.Active>(f.turns.actual.getTurnState(id)).phase)
                assertEquals(StopResult.AlreadyRequested, a.stop(id, AgentControlStopRequest(replacement)))
                assertFailsWith<TurnCancellingException> { f.turns.actual.releaseAndWake(id, replacement) }
                assertEquals(
                    TurnReleasePhase.Cancelling,
                    f.turns.actual.releaseAndWake(id, replacement, stopSettled = true),
                )
                assertEquals(StopResult.NoActiveLease, a.stop(id, AgentControlStopRequest(null)))
                assertEquals(TurnState.NotActive, a.observeTurnState(id).first())
                rejected(AGENT_NOT_FOUND, BusinessEffect.NotApplied) {
                    a.stop(AgentId(Int.MAX_VALUE), AgentControlStopRequest(null))
                }
            }
        }
    }

    test("A59 admission and A51 observation are independent of execution; A65 stops only the observed lease") {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        withAgentHttp(createClient = {
            mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    flow {
                        entered.complete(Unit)
                        try { awaitCancellation() } finally { stopped.complete(Unit) }
                    }
                }
            }
        }) { f ->
            val id = f.root()
            f.storage(id).appendUserMessage(listOf(ContentItem.InputText("wake on resume")))
            f.business { ports ->
                val a = ports.agent
                val resume = TurnControlRequests.AtEpoch("explicit-resume", a.observeHead(id).first().revertClock)
                assertEquals(resume.commandId, a.resume(id, resume).commandId)
                entered.await()
                f.business { reader ->
                    val observing = CompletableDeferred<Unit>()
                    val sse = launch { reader.agent.observeTurnState(id).collect { if (it is TurnState.Active) observing.complete(Unit) } }
                    observing.await()
                    sse.cancelAndJoin()
                }
                val lease = assertIs<TurnState.Active>(a.observeTurnState(id).first()).leaseId
                assertFalse(stopped.isCompleted)
                assertEquals(StopResult.Requested, a.stop(id, AgentControlStopRequest(lease)))
                stopped.await()
                a.observeTurnState(id).first { it == TurnState.NotActive }
            }
        }
    }

    test("A58 persists an answer at the expected epoch and rejects legacy clients, stale epochs and cancelled asks") {
        withAgentHttp { f ->
            val id = f.root()
            val agent = f.services.agent
            val epoch = agent.getHead(id).revertClock
            val request = BusinessRequests.CreateAsk(questions, AskUserDeliveryMode.SynchronousCli)
            val pending = agent.createAskUser(id, request)
            HttpClient(CIO).use { client ->
                // Only the production listener runs the BusinessWire compatibility gate.
                suspend fun submit(ask: AskId, expected: RevertClock = epoch, version: String = TestBusinessProtocolVersion) =
                    client.post("${f.cliUrl}/api/agents/${id.value}/asks/${ask.value}/answer") {
                        bearerAuth(f.operator)
                        header(BusinessProtocolHeader, version)
                        header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
                        contentType(ContentType.Application.Json)
                        setBody(BusinessJson.encode(BusinessRequests.SubmitAnswer.serializer(), BusinessRequests.SubmitAnswer(expected, answer)))
                    }

                assertEquals(HttpStatusCode.UpgradeRequired, submit(pending.askId, version = TestApplicationVersion).status)
                val stale = submit(pending.askId, RevertClock(epoch.value + 1))
                assertEquals(HttpStatusCode.Conflict, stale.status)
                assertEquals(REVERT_CLOCK_MISMATCH, BusinessJson.decode(BusinessError.serializer(), stale.bodyAsText()).code)

                val accepted = submit(pending.askId)
                assertEquals(HttpStatusCode.OK, accepted.status)
                val entry = BusinessJson.decode(AskUserEntry.serializer(), accepted.bodyAsText())
                assertEquals(pending.askId, entry.askId)
                assertEquals(answer, entry.answer?.response)
                assertEquals(epoch, entry.answer?.resolvedEpoch)
                val storage = f.storage(id)
                assertEquals(entry, storage.getAskUsersAt(storage.latestIndex()).single())

                val cancelled = agent.createAskUser(id, request)
                assertNotNull(agent.cancelAskUser(id, cancelled.askId, AskUserCancellationReason.WaiterDisconnected, epoch))
                val late = submit(cancelled.askId)
                assertEquals(HttpStatusCode.Conflict, late.status)
                assertEquals(ASK_ALREADY_CANCELLED, BusinessJson.decode(BusinessError.serializer(), late.bodyAsText()).code)
            }
        }
    }

    test("history generation and window, settings false, AskId rejection, inactive owner and cross-agent CLI") {
        withAgentHttp { f ->
            val id = f.root()
            val other = f.root(askMode = RequestUserInputMode.NoQuestion)
            val cli = f.cli(id)
            val staleCli = f.cli(id, "stale")
            val wrongGeneration = f.cli(id, generation = ConnectionGeneration(999))
            f.business { ports ->
                val a = ports.agent
                val turns = ports.agent
                val head = turns.observeHead(id).first()
                val epoch = head.revertClock
                val before = head.headIndex
                val storage = f.storage(id)
                assertEquals(storage.currentHead(), head)
                val settings = storage.getSettingsAt(before)
                val opened = assertIs<AgentSnapshotResult.Open>(
                    a.snapshot(id, AgentSnapshotQuery.Open(InitialWindow.Latest(HistoryPaging.InitialLoadSize))),
                )
                assertEquals(id, opened.metadata.selected.agentId)
                assertEquals(head, opened.head)
                val groups = assertIs<CatalogReadResult.GroupsOnly>(ports.global.readCatalog(CatalogReadQuery.GroupsOnly))
                assertTrue(groups.groups.any { it.environmentId == testEnvironment.value })
                val tabs = ports.global.readTabs(TabsQuery(listOf(other, id)))
                assertEquals(listOf(other, id), tabs.entries.map { assertIs<TabLookup.Found>(it).agentId })
                rejected(INVALID_REQUEST) { ports.global.readTabs(TabsQuery(listOf(id, id))) }
                val core = AgentSnapshotQuery.Core(head)
                val indexPage = AgentHistoryQuery.IndexPage(head, Span(0, before), null)
                val snapshot = assertIs<AgentSnapshotResult.Core>(a.snapshot(id, core))
                assertEquals(head, snapshot.head)
                assertEquals(settings, snapshot.core.settings)
                assertEquals(head, assertIs<AgentHistoryResult.IndexPage>(a.history(id, indexPage)).head)
                rejected(INVALID_HISTORY_BOUNDARY, BusinessEffect.NotApplied) {
                    a.history(id, indexPage.copy(range = Span(0, before + 1)))
                }
                rejected(BusinessErrorCode.INVALID_SETTINGS, BusinessEffect.NotApplied) {
                    a.compareAndSetSettings(id, settings, settings.copy(name = "new name"))
                }
                assertTrue(a.compareAndSetSettings(id, settings, settings.copy(autoCompactionTokenLimit = 200_000)))
                assertFalse(a.compareAndSetSettings(id, settings, settings.copy(requestUserInputMode = RequestUserInputMode.NoQuestion)))
                val settingsHead = turns.observeHead(id).first()
                val afterSettings = settingsHead.headIndex
                assertTrue(afterSettings > before)
                val changed = a.snapshot(id, AgentSnapshotQuery.Core(settingsHead)).core
                assertEquals(before, snapshot.core.settingsCommitIndex)
                assertEquals(afterSettings, changed.settingsCommitIndex)
                assertEquals(settings.copy(autoCompactionTokenLimit = 200_000), changed.settings)
                assertEquals(settings.cwd, changed.previousSettingsCwd)
                // Settings belong to Core, not the history index. Check the underlying inclusive range separately.
                val types = AgentCommitType.SettingsTypes
                val range = before..afterSettings
                assertEquals(2, storage.countCommitsIn(range, types, epoch))
                assertEquals(before, storage.getFirstCommitsIn(range, types, 1, epoch).single().index)
                assertEquals(afterSettings, storage.getLastCommitsIn(range, types, 1, epoch).single().index)
                assertEquals(0, storage.countCommitsIn(afterSettings..before, types, epoch))
                rejected(INVALID_HISTORY_BOUNDARY, BusinessEffect.NotApplied) {
                    turns.stateAtHead(id, TimelineHead(epoch, afterSettings + 1))
                }
                val invalidRevert = TurnControlRequests.RevertTo("invalid-revert", epoch, afterSettings + 2)
                assertEquals("INVALID_PAYLOAD", f.turnError(ports.global, id, invalidRevert.commandId) {
                    assertEquals(invalidRevert.commandId, turns.revertTo(id, invalidRevert).commandId)
                }.code)
                val revert = TurnControlRequests.RevertTo("valid-revert", epoch, afterSettings)
                assertEquals(revert.commandId, turns.revertTo(id, revert).commandId)
                val reverted = turns.observeHead(id).first { it.revertClock != epoch }
                assertEquals(before, reverted.headIndex)
                val staleRevert = revert.copy(commandId = "stale-revert")
                assertEquals("STALE_EPOCH", f.turnError(ports.global, id, staleRevert.commandId) {
                    assertEquals(staleRevert.commandId, turns.revertTo(id, staleRevert).commandId)
                }.code)
                rejected(REVERT_CLOCK_MISMATCH, BusinessEffect.NotApplied) { a.snapshot(id, core) }
                rejected(REVERT_CLOCK_MISMATCH, BusinessEffect.NotApplied) { a.history(id, indexPage) }
                assertFailsWith<RevertClockMismatchException> { storage.countCommitsIn(0..before, types, epoch) }
                val subdir = Files.createDirectory(f.fixture.root.resolve("subdir"))
                val switch = TurnControlRequests.SwitchLlm(
                    "switch-cwd", reverted.revertClock, ExecutionConfigurationIntent.Patch.WorkingDirectory(subdir.toRealPath().toString()),
                )
                assertEquals(switch.commandId, turns.switchLlm(id, switch).commandId)
                val updated = turns.observeHead(id).first { it.headIndex > before }
                val currentSettings = f.storage(id).getSettingsAt(updated.headIndex)
                assertEquals(AgentCwd(testEnvironment.value, subdir.toRealPath().toString()), currentSettings.cwd)
                val invalidSwitch = switch.copy(
                    commandId = "switch-empty-cwd", intent = ExecutionConfigurationIntent.Patch.WorkingDirectory(" "),
                )
                assertEquals("InvalidWorkspace", f.turnError(ports.global, id, invalidSwitch.commandId) {
                    assertEquals(invalidSwitch.commandId, turns.switchLlm(id, invalidSwitch).commandId)
                }.code)
                val unsupportedEffortSwitch = switch.copy(
                    commandId = "switch-unsupported-effort",
                    intent = ExecutionConfigurationIntent.Patch.ReasoningOptions(Reasoning(effort = ReasoningEffort.Custom("future-mode"))),
                )
                assertEquals("Unsupported", f.turnError(ports.global, id, unsupportedEffortSwitch.commandId) {
                    assertEquals(unsupportedEffortSwitch.commandId, turns.switchLlm(id, unsupportedEffortSwitch).commandId)
                }.code)
                assertEquals(currentSettings.cwd, a.currentSettings(id).cwd)
                assertFailsWith<AgentAskDisabled> {
                    f.services.agent.createAskUser(other, BusinessRequests.CreateAsk(questions, AskUserDeliveryMode.SteerTurn))
                }
                val currentEpoch = turns.observeHead(id).first().revertClock
                val reply = BusinessRequests.SubmitAnswer(currentEpoch, answer)
                rejected(ASK_NOT_FOUND, BusinessEffect.NotApplied) { turns.submitAskUserAnswer(id, AskId(0), reply) }
                val askCreated = async(start = CoroutineStart.UNDISPATCHED) {
                    f.services.notifications.first { it is Notification.AskUserCreated }
                }
                f.business(cli) { own ->
                    assertEquals(turns.observeHead(id).first(), own.agent.observeHead(id).first())
                    assertEquals(turns.observeHead(other).first(), own.agent.observeHead(other).first())
                    rejected(FORBIDDEN) { own.agent.snapshot(id, AgentSnapshotQuery.Core(updated)) }
                    rejected(FORBIDDEN) { own.agent.history(id, indexPage.copy(atHead = updated)) }
                    rejected(FORBIDDEN) { own.global.readCatalog(CatalogReadQuery.GroupsOnly) }
                    rejected(FORBIDDEN) { own.global.readTabs(TabsQuery(listOf(id))) }
                    val createdAskBody = f.withLiveCli(id) { commands ->
                        commands.run(
                            "ask", "create", "--json", Json.encodeToString(RequestUserInputArgs.serializer(), questions),
                        ).requireSuccess()
                    }
                    val createdAskJson = Json.parseToJsonElement(createdAskBody).jsonObject
                    val entry = LenientAskJson.decodeFromString(AskUserEntry.serializer(), createdAskBody)
                    assertEquals(currentEpoch.value, createdAskJson["expected_epoch"]?.jsonPrimitive?.long)
                    assertEquals(
                        DynamicEventId.Resolved(id, currentEpoch, entry.askId).encode(),
                        createdAskJson["resolved_event_id"]?.jsonPrimitive?.content,
                    )
                    assertEquals(entry.askId, assertIs<Notification.AskUserCreated>(askCreated.await()).entry.askId)
                    val answered = turns.submitAskUserAnswer(id, entry.askId, reply)
                    assertEquals(entry.askId, answered.askId)
                    assertEquals(answer, answered.answer?.response)
                    assertEquals(currentEpoch, answered.answer?.resolvedEpoch)
                    rejected(ASK_ALREADY_ANSWERED, BusinessEffect.NotApplied) {
                        turns.submitAskUserAnswer(id, entry.askId, reply)
                    }
                }
                for (invalid in listOf(staleCli, wrongGeneration)) {
                    f.business(invalid) { rejected(UNAUTHENTICATED) { it.agent.observeHead(id).first() } }
                }
                val otherHead = turns.observeHead(other).first()
                f.repo.closeSession(other)
                assertEquals(otherHead, turns.observeHead(other).first())
                assertEquals(otherHead, turns.observeHead(other).first())
                assertFalse(other in f.repo.openSessions.value)
            }
        }
    }

    test("Shell uses real daemon registration, flush and EOF; retains buffer in Redis across disconnect") {
        withAgentHttp { f ->
            val id = f.root()
            val runtime = f.repo.openSessions.value.getValue(id).runtime
            val terminals = CloudTerminalOperations(f.hub, checkNotNull(f.hub.terminalStore))
            f.global(f.cli(id)) { g ->
                val exec = runtime.spawnTerminalClient.spawnTerminal(
                    SpawnTerminalArguments("cat", "Echo isolated input", timeout = 0, notifyOnExit = false),
                    EnvironmentTerminalRef.random(),
                    UUID.randomUUID().toString(),
                )
                val terminalId = exec.terminalId
                val first = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.any { it.ref == terminalId }
                }.single { it.ref == terminalId }
                assertEquals(TerminalLifecycle.Running, first.lifecycle)
                assertEquals("Echo isolated input", first.name)
                assertEquals(first, terminals.list(null, id).single { it.ref == first.ref })
                terminals.write(null, first.ref, EnvironmentTerminalWriteRequest("once\n", closeInput = true))
                val completed = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.firstOrNull { it.ref == first.ref }?.lifecycle is TerminalLifecycle.Exited
                }.single { it.ref == first.ref }
                assertEquals(TerminalLifecycle.Exited(0), completed.lifecycle)
                val out = terminals.read(first.ref, 0uL, UInt.MAX_VALUE)
                assertEquals("once\n", out.head.decodeToString())
                val again = terminals.read(first.ref, 0uL, UInt.MAX_VALUE)
                assertTrue(out.head.contentEquals(again.head))
                assertEquals(out.nextOffset, again.nextOffset)
                assertTrue(terminals.read(first.ref, offset = out.nextOffset, limit = 0u).head.isEmpty())
                assertEquals(SHELL_STDIN_CLOSED, assertFailsWith<BusinessRejected> {
                    terminals.write(null, first.ref, EnvironmentTerminalWriteRequest("late\n"))
                }.code)
                g.killEnvironmentTerminal(first.ref)
                assertEquals("once\n", terminals.read(first.ref, 0uL, UInt.MAX_VALUE).head.decodeToString())

                val second = runtime.spawnTerminalClient.spawnTerminal(
                    SpawnTerminalArguments("cat", "Echo second isolated input", timeout = 0, notifyOnExit = false),
                    EnvironmentTerminalRef.random(),
                    UUID.randomUUID().toString(),
                ).terminalId
                val secondSummary = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.any { it.ref == second }
                }.single { it.ref == second }
                terminals.write(null, secondSummary.ref, EnvironmentTerminalWriteRequest("flushed\u0004\n", closeInput = true))
                g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.firstOrNull { it.ref == secondSummary.ref }?.lifecycle is TerminalLifecycle.Exited
                }
                val bytes = terminals.read(secondSummary.ref, 0uL, UInt.MAX_VALUE)
                assertEquals("flushed\u0004\n", bytes.head.decodeToString())

                val third = runtime.spawnTerminalClient.spawnTerminal(
                    SpawnTerminalArguments("printf 'retained\\n'; cat", "Keep final isolated output", timeout = 0, notifyOnExit = false),
                    EnvironmentTerminalRef.random(),
                    UUID.randomUUID().toString(),
                ).terminalId
                val thirdSummary = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.any { it.ref == third }
                }.single { it.ref == third }
                assertTrue(f.hub.terminalStore?.isTerminalRunning(third, testEnvironment, id) == true)
                withTimeout(5.seconds) {
                    while (terminals.read(thirdSummary.ref, 0uL, UInt.MAX_VALUE).head.isEmpty()) delay(15)
                }
                g.killEnvironmentTerminal(thirdSummary.ref)
                g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.firstOrNull { it.ref == thirdSummary.ref }?.lifecycle == TerminalLifecycle.Killed
                }
                assertEquals("retained\n", terminals.read(thirdSummary.ref, 0uL, UInt.MAX_VALUE).head.decodeToString())
                assertEquals(SHELL_STDIN_CLOSED, assertFailsWith<BusinessRejected> {
                    terminals.write(null, thirdSummary.ref, EnvironmentTerminalWriteRequest("late\n"))
                }.code)

                // Verify active close retains the buffer in Redis with natural TTL (never deleted on close)
                // and remains readable via Operator even after the daemon disconnects.
                f.daemon.shutdown("post-close-disconnect")
                f.hub.environments.first { list -> list.none { it.environmentId == testEnvironment && it.status == EnvironmentStatus.Online } }
                f.global { op ->
                    val frame = op.followEnvironmentTerminalOutput(thirdSummary.ref, 0uL).first()
                    assertEquals("retained\n", frame.slice.head.decodeToString())
                }
                val prefix = f.terminalKeyPrefix
                val ref = third.value
                val redis = f.fixture.redis.connectStrings().async()
                assertTrue(redis.pttl("$prefix:session:${id.value}:terminals").awaitRedisCancellable() > 0L, "session ZSET index must expire")
                assertTrue(redis.pttl("$prefix:meta:$ref").awaitRedisCancellable() > 0L, "terminal metadata must expire")
                assertTrue(redis.pttl("$prefix:buf:$ref").awaitRedisCancellable() > 0L, "terminal buffer must expire")
            }
        }
    }

    test("CLI spawn verifies the source; A64 commits completion before asynchronous parent delivery") {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val reopenedEntered = CompletableDeferred<Unit>()
        val reopenedStopped = CompletableDeferred<Unit>()
        withAgentHttp(createClient = {
            mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    flow {
                        if (entered.complete(Unit)) {
                            try { awaitCancellation() } finally { stopped.complete(Unit) }
                        } else {
                            reopenedEntered.complete(Unit)
                            try { awaitCancellation() } finally { reopenedStopped.complete(Unit) }
                        }
                    }
                }
            }
        }) { f ->
            val parent = f.root()
            val parentLease = TurnLeaseId("subagent-parent-host")
            f.turns.actual.startTurn(parent, parentLease)
            val child = HttpClient(CIO).use { http ->
                val cli = TestCloudCliCommands(http, f.cliUrl, f.cli(parent))
                TestCloudCliCommands(http, f.cliUrl, f.operator).run(
                    "agent", "spawn", "--name", "child", "--message", "delegate",
                    source = SessionSpawnSource(parent, "stale"),
                ).assertOperationRejected("invalid_source")
                val receipt = cli.run(
                    "agent", "spawn", "--name", "child", "--message", "delegate",
                    source = SessionSpawnSource(parent, "stale"),
                ).spawnedSubagent()
                assertEquals(parent, receipt.parentAgentId)
                receipt.agentId
            }
            f.business { ports ->
                val op = ports.agent
                // Spawn accepts the first input; the distributed worker owns starting the turn.
                entered.await()
                f.turns.actual.releaseAndWake(parent, parentLease)
                // Leave the parent non-resident so its notice uses the exact distributed enqueue.
                f.repo.closeSession(parent)
                val notice = CompletableDeferred<Unit>()
                f.turns.onEnqueue = { target, control ->
                    if (target == parent && control is TurnControl.Steer &&
                        control.events.any { it is StableSubagentCompletedEvent }) {
                        notice.complete(Unit)
                        error("isolated notice delivery failure")
                    }
                }
                checkNotNull(f.repo.openAgent(child))
                f.business(f.cli(child)) { own ->
                    rejected(AGENT_NOT_FOUND, BusinessEffect.NotApplied) {
                        own.agent.completeAgent(child, BusinessRequests.CompleteAgent("stale"))
                    }
                    assertEquals(child, own.agent.completeAgent(child, BusinessRequests.CompleteAgent()).agentId)
                }
                notice.await()
                assertTrue(assertNotNull(f.repo.getAgentRecord(child)).completed)
                assertFalse(stopped.isCompleted)
                assertEquals(
                    "completed-child",
                    op.submit(child, TurnControlRequests.Submit("completed-child", listOf(ContentItem.InputText("reopen child")))).commandId,
                )
                assertFalse(assertNotNull(f.repo.getAgentRecord(child)).completed)
                reopenedEntered.await()
                val lease = assertIs<TurnState.Active>(op.observeTurnState(child).first()).leaseId
                assertEquals(StopResult.Requested, op.stop(child, AgentControlStopRequest(lease)))
                reopenedStopped.await()
                op.observeTurnState(child).first { it == TurnState.NotActive }
                val completeRootFailure = assertFailsWith<BusinessCallException> {
                    op.completeAgent(parent, BusinessRequests.CompleteAgent())
                }
                assertEquals(BusinessCallFailure.Unconfirmed, completeRootFailure.failure)
                assertEquals(INVALID_REQUEST, completeRootFailure.reportedError?.code)
                assertEquals(BusinessEffect.NotApplied, completeRootFailure.reportedError?.effect)
                val reopenRootFailure = assertFailsWith<BusinessCallException> {
                    op.reopenAgent(parent)
                }
                assertEquals(BusinessCallFailure.Unconfirmed, reopenRootFailure.failure)
                assertEquals(INVALID_REQUEST, reopenRootFailure.reportedError?.code)
                assertEquals(BusinessEffect.NotApplied, reopenRootFailure.reportedError?.effect)
                assertFalse(f.repo.getEntry(parent).lifecycle.isArchived)
                assertTrue(f.services.global.archiveSession(parent).lifecycle.isArchived)
                assertTrue(f.repo.getEntry(parent).lifecycle.isArchived)
            }
        }
    }

    test("A60 admission precedes compaction; its checkpoint commits before the queued clear and steer") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val steerEntered = CompletableDeferred<Unit>()
        val releaseSteer = CompletableDeferred<Unit>()
        withAgentHttp(createClient = {
            mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                createRemoteCompactionV2Response {
                    entered.complete(Unit)
                    release.await()
                    RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "test"), null)
                }
                createResponse {
                    flow {
                        steerEntered.complete(Unit)
                        releaseSteer.await()
                        finalResponse("after compaction").collect { emit(it) }
                    }
                }
            }
        }) { f ->
            val id = f.root()
            f.storage(id).appendUserMessage(listOf(ContentItem.InputText("compact")))
            f.business { ports ->
                val a = ports.agent
                val before = a.observeHead(id).first()
                val compact = TurnControlRequests.AtEpoch("compact", before.revertClock)
                assertEquals(compact.commandId, a.compact(id, compact).commandId)
                entered.await()
                assertEquals(before, a.observeHead(id).first())
                val clear = compact.copy(commandId = "clear-after-compact")
                assertEquals(clear.commandId, a.clearPending(id, clear).commandId)
                val steer = TurnControlRequests.Submit("steer-after-compact", listOf(ContentItem.InputText("queued during compaction")))
                assertEquals(steer.commandId, a.submit(id, steer).commandId)
                val queued = a.observeControlsSnapshot(id).first()
                assertEquals(listOf(clear.commandId, steer.commandId), queued.commands.map { it.commandId })
                assertEquals(steer.content, queued.pendingMessages().single().content)
                release.complete(Unit)
                steerEntered.await()
                val head = a.observeHead(id).first()
                val checkpoint = f.storage(id).getFirstCommitsIn(
                    (before.headIndex + 1)..head.headIndex, AgentCommitType.CompactionCheckpointTypes, limit = 1,
                ).single().index
                assertEquals(AgentStateSnapshot.Compacted, a.stateAtHead(id, head.copy(headIndex = checkpoint)))
                assertTrue(head.headIndex > checkpoint)
                releaseSteer.complete(Unit)
                a.observeTurnState(id).first { it == TurnState.NotActive }
                assertTrue(a.observeControlsSnapshot(id).first().commands.isEmpty())
            }
        }
    }

    test("CLI search and image keep provider results without exposing encrypted search state or error text") {
        val calls = AtomicInteger()
        val providerModel = AtomicReference<OpenAiModelId>()
        val secret = "provider-detail-must-not-cross-http"
        withAgentHttp(createClient = {
            mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                search { request ->
                    providerModel.set(request.model)
                    when (calls.incrementAndGet()) {
                        1 -> OpenAiResult.Success(SearchResponse(secret, "isolated search"))
                        else -> OpenAiResult.Failure(OpenAiErrorResponse(message = secret))
                    }
                }
                generateImage { OpenAiResult.Success(ImageResponse(1, listOf(ImageData("AA==")))) }
            }
        }) { f ->
            val id = f.root()
            f.withLiveCli(id) { cli ->
                val result = cli.run("search", "--query", "fixture").requireSuccess()
                assertEquals(OpenAiModelId("gpt-6.2-sol"), providerModel.get())
                assertEquals("isolated search\n", result)
                val unsupportedEffort = cli.run("agent", "config", "set", "--reasoning-effort", "future-mode")
                assertEquals(2, unsupportedEffort.exitCode)
                assertTrue("Invalid --reasoning-effort 'future-mode'." in unsupportedEffort.body)
                val failure = cli.run("search", "--query", "fixture")
                assertEquals(1, failure.exitCode)
                assertFalse(secret in failure.body)
                val saved = java.nio.file.Path.of(cli.run("image", "--prompt", "isolated").requireSuccess().trim())
                try {
                    assertTrue(saved.toString().contains("/media/generated/global/"))
                    assertTrue(saved.fileName.toString().endsWith("-image.png"))
                    assertTrue(Files.readAllBytes(saved).contentEquals(byteArrayOf(0)))
                } finally {
                    Files.deleteIfExists(saved)
                }
                val missingAgent = cli.run("search", "--query", "fixture", "--agent", Int.MAX_VALUE.toString())
                assertEquals(1, missingAgent.exitCode)
                assertEquals(2, calls.get(), "The missing Agent must not invoke the search provider")
            }
        }
    }

    test("A59 distinguishes unknown admission from a later persisted provider failure") {
        val calls = AtomicInteger()
        withAgentHttp(createClient = {
            mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    if (calls.incrementAndGet() == 1) finalResponse("normal")
                    else flowOf(ResponsesStreamEvent.Failed(FailedResponse(
                        ResponseError(code = "content_policy_violation", message = "opaque test provider body"),
                    )))
                }
            }
        }) { f ->
            val id = f.root()
            val failed = f.root()
            f.storage(id).appendUserMessage(listOf(ContentItem.InputText("run")))
            f.business { ports ->
                val a = ports.agent
                val run = TurnControlRequests.AtEpoch("resume-normal", null)
                f.turns.onEnqueue = { target, control ->
                    if (target == id && control is TurnControl.Resume) error("opaque fixture admission fault")
                }
                val failure = assertFailsWith<BusinessCallException> { a.resume(id, run) }
                assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
                assertEquals(INTERNAL, failure.reportedError?.code)
                assertEquals(BusinessEffect.Unknown, failure.reportedError?.effect)
                assertEquals(0, calls.get())
                f.turns.onEnqueue = { _, _ -> }
                assertEquals(run.commandId, a.resume(id, run).commandId)
                a.observeHead(id).first { a.stateAtHead(id, it) == AgentStateSnapshot.AssistantFinal }
                a.observeTurnState(id).first { it == TurnState.NotActive }
                assertEquals(1, calls.get())

                val before = f.storage(failed).appendUserMessage(listOf(ContentItem.InputText("fail")))
                val failedRun = run.copy(commandId = "resume-failed")
                assertEquals(failedRun.commandId, a.resume(failed, failedRun).commandId)
                val failedStorage = f.storage(failed)
                val failureHead = a.observeHead(failed).first { head ->
                    failedStorage.countCommitsIn((before + 1)..head.headIndex, setOf(AgentCommitType.Error)) > 0
                }
                assertIs<StableError>(failedStorage.getLastCommitsIn(
                    (before + 1)..failureHead.headIndex, setOf(AgentCommitType.Error), limit = 1,
                ).single().commit)
                a.observeTurnState(failed).first { it == TurnState.NotActive }
                assertEquals(2, calls.get())
            }
        }
    }

    test("A63 reports partial progress only after PG commits an interruption; a new command clears the remainder") {
        withAgentHttp { f ->
            val id = f.root()
            val storage = f.storage(id)
            val pending = listOf("first", "second").map { PendingReadMedia(it, arguments = ReadMediaToolArguments("$it.png")) }
            val before = storage.seedCommits(UnstableSnapshot(pending))
            f.business { ports ->
                val a = ports.agent
                val epoch = a.observeHead(id).first().revertClock
                assertEquals(pending, assertIs<AgentStateSnapshot.ToolPending>(a.stateAtHead(id)).events)
                // Reject only the second real commit. The first receipt must survive this PG rollback.
                f.fixture.database.transaction {
                    exec("ALTER TABLE agent_commits ADD CONSTRAINT fhp05_second_clear " +
                        "CHECK (agent_id <> ${id.value} OR commit_index <> ${before + 2})")
                }
                try {
                    val clear = TurnControlRequests.AtEpoch("clear-partially", epoch)
                    assertEquals(PendingClearPartiallyCommittedCode, f.turnError(ports.global, id, clear.commandId) {
                        assertEquals(clear.commandId, a.clearPending(id, clear).commandId)
                    }.code)
                    assertEquals(before + 1, a.observeHead(id).first().headIndex)
                    assertEquals(listOf(pending.last()), assertIs<AgentStateSnapshot.ToolPending>(a.stateAtHead(id)).events)
                    a.observeTurnState(id).first { it == TurnState.NotActive }
                } finally {
                    f.fixture.database.transaction {
                        exec("ALTER TABLE agent_commits DROP CONSTRAINT fhp05_second_clear")
                    }
                }
                val retry = TurnControlRequests.AtEpoch("clear-remainder", epoch)
                assertEquals(retry.commandId, a.clearPending(id, retry).commandId)
                val after = a.observeHead(id).first { it.headIndex > before + 1 }
                assertEquals(before + 2, after.headIndex)
                assertEquals(epoch, after.revertClock)
                assertEquals(AgentStateSnapshot.ToolCompleted, a.stateAtHead(id, after))
                val work = AgentHistoryQuery.MessageWork(after, Span(before + 1, after.headIndex))
                assertEquals(listOf(before + 1, before + 2), assertIs<AgentHistoryResult.MessageWork>(
                    a.history(id, work),
                ).commits.map { it.index })
            }
        }
    }

    test("Agent CLI and operator see the same workspace across short and long A67 Open windows") {
        withAgentHttp { f ->
            val id = f.root()
            val storage = f.storage(id)
            val workspace = f.business { ports ->
                val query = AgentSnapshotQuery.Open(InitialWindow.Latest(HistoryPaging.InitialLoadSize))
                val frontier = storage.currentMainTrackFrontier()
                var index = frontier.mainTrackIndex
                // Separate commits exercise the distinct-index window budget, not just multiple ordinals.
                repeat(HistoryPaging.MaxSize) { i ->
                    index = storage.commitIfAt(
                        frontier.revertClock, frontier.turnClock, index,
                        listOf(StableUserMessage(listOf(ContentItem.InputText("message $i")))),
                    )
                    if (i == 0) {
                        val short = assertIs<AgentSnapshotResult.Open>(ports.agent.snapshot(id, query))
                        assertEquals(index, short.head.headIndex)
                        assertEquals(1, short.window.items.size)
                        short.recordFirstPacket("short")
                    }
                }
                val long = assertIs<AgentSnapshotResult.Open>(ports.agent.snapshot(id, query))
                assertEquals(index, long.head.headIndex)
                assertEquals(HistoryPaging.InitialLoadSize, long.window.items.size)
                long.recordFirstPacket("long")
                long.core.settings.cwd
            }
            assertEquals(testEnvironment.value, workspace.environmentId)
            val displayName = f.hub.environments.first().single { it.environmentId == testEnvironment }.displayName
            f.withLiveCli(id) { cli ->
                val config = Json.parseToJsonElement(cli.run("agent", "config", "get").requireSuccess()).jsonObject
                assertEquals("$displayName:${workspace.path}", config.getValue("cwd").jsonPrimitive.content)
            }
        }
    }

    test("agent commit appends to the observation track and publishes the new head while a Turn is active") {
        withAgentHttp { f ->
            val id = f.root()
            val other = f.root(active = false)
            val storage = f.storage(id)
            val head = storage.currentHead()
            f.withLiveCli(id) { cli ->
                val frontier = storage.currentMainTrackFrontier()
                val response = cli.run("agent", "commit", "-m", "Prepare the workspace\nKeep this on the timeline")
                assertEquals(HttpStatusCode.OK, response.status, response.body)
                assertContains(response.body, "\"commit_index\":${head.headIndex + 1}")
                val published = withTimeout(3.seconds) {
                    f.turns.subscribeHead(id).first { it.headIndex > head.headIndex }
                }
                assertEquals(head.headIndex + 1, published.headIndex)
                assertEquals(frontier, storage.currentMainTrackFrontier())
                val commits = storage.getFirstCommitsIn(published.headIndex..published.headIndex, AgentCommitType.MessageCommitTypes, 1)
                val note = assertIs<StableMessageCommit>(commits.single().commit)
                assertEquals("Prepare the workspace\nKeep this on the timeline", note.message)
                val target = f.storage(other)
                val targetHead = target.currentHead()
                val args = arrayOf("agent", "commit", "--agent", other.value.toString(), "-m", "cross-agent")
                HttpClient(CIO).use { http ->
                    TestCloudCliCommands(http, f.cliUrl, f.fixture.environment.plaintextToken)
                        .run(*args).assertBusinessError(BusinessErrorCode.FORBIDDEN)
                }
                assertEquals(targetHead, target.currentHead())
                val receipt = cli.run(*args).operationResult()
                assertEquals(other.value, receipt.getValue("agent_id").jsonPrimitive.int)
                val index = receipt.getValue("commit_index").jsonPrimitive.int
                assertEquals(targetHead.headIndex + 1, index)
                val written = target.getFirstCommitsIn(index..index, AgentCommitType.MessageCommitTypes, 1).single()
                assertEquals(StableMessageCommit("cross-agent"), written.commit)
                assertEquals(published, storage.currentHead())
            }
        }
    }
}

private val LenientAskJson = Json { ignoreUnknownKeys = true }
