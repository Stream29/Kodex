package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopInputPolicy
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.BusinessJson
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
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.ImageData
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.HttpAgentPreview
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecToolException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.path
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val testEnvironment = EnvironmentId("fixture")
private val fixtureModel = OpenAiModelId("fhp-05-model")
private val answer = RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf("yes"))))
private val questions = RequestUserInputArgs(listOf(
    RequestUserInputQuestion(id = "choice", header = "Pick", question = "Confirm?", options = null),
))

private object NoAgentPreview : HttpAgentPreview {
    override suspend fun getState(agentId: AgentId): AgentStateSnapshot = error("Not in FHP-05")
    override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> = error("Not in FHP-05")
    override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> = error("Not in FHP-05")
}

private object NoOAuthBusiness : OAuthAttemptBusiness {
    override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted = error("Not in FHP-05")
    override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState = error("Not in FHP-05")
    override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> = error("Not in FHP-05")
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) = error("Not in FHP-05")
    override suspend fun cancelOAuthAttempt(ref: AttemptRef) = error("Not in FHP-05")
}

private class ControlledTurnStore(val actual: TurnStore) : TurnStore by actual {
    @Volatile var onStop: suspend (AgentId, TurnLeaseId?) -> Unit = { _, _ -> }
    @Volatile var onEnqueue: (AgentId, TurnControl) -> Unit = { _, _ -> }
    override suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?, inputPolicy: StopInputPolicy): StopResult {
        onStop(agentId, expectedLeaseId)
        return actual.stop(agentId, expectedLeaseId, inputPolicy)
    }
    override suspend fun submitControl(agentId: AgentId, control: TurnControl): ControlAdmission {
        onEnqueue(agentId, control)
        return actual.submitControl(agentId, control)
    }
    override suspend fun enqueueControl(agentId: AgentId, control: TurnControl): String {
        onEnqueue(agentId, control)
        return actual.enqueueControl(agentId, control)
    }
}

private class AgentHttpFixture(
    val url: String,
    val services: BackendServices,
    val turns: ControlledTurnStore,
    val fixture: FrontendHttpFixture,
    val hub: EnvironmentConnectionHub,
    val registry: AgentCliCredentialRegistry,
    val dropReply: AtomicReference<String?>,
    val observations: ConcurrentLinkedQueue<BusinessObservationEvent>,
    val daemon: ClientAgentDaemon,
    val providerId: String,
) {
    val repo get() = services.sessionRepository
    val operator get() = fixture.operator.plaintextToken
    suspend fun root(active: Boolean = true, askMode: RequestUserInputMode = RequestUserInputMode.AskUser): AgentId {
        val settings = cloudResponsesSettings(testEnvironment.value, fixture.root.toString(), fixtureModel, providerId = providerId)
            .copy(requestUserInputMode = askMode)
        val id = repo.create(settings.cwd, settings.runner.providerConfig)
        repo.open(id).runtime.modify {
            it.initialize(settings)
        }
        if (!active) repo.closeSession(id)
        return id
    }
    suspend fun cli(id: AgentId, invocation: String? = null, generation: ConnectionGeneration? = null): String =
        registry.issue(AgentCliHostKey(
            id, invocation ?: repo.openSessions.value.getValue(id).runtime.invocationId, testEnvironment,
            generation ?: checkNotNull(hub.activeGeneration(testEnvironment)),
        )).plaintextToken
    suspend fun <R> business(token: String = operator, block: suspend CoroutineScope.(AgentBusiness) -> R): R =
        withBearerBusinessHttpClient(url, token, { config -> HttpClient(CIO) { config(this) } }) {
            block(httpAgentBusiness(it, NoAgentPreview))
        }
    suspend fun <R> global(token: String = operator, block: suspend CoroutineScope.(GlobalBusiness) -> R): R =
        withBearerBusinessHttpClient(url, token, { config -> HttpClient(CIO) { config(this) } }) {
            block(httpGlobalBusiness(it, NoOAuthBusiness))
        }
}

private suspend fun withRealAgentHttp(
    createClient: () -> OpenAiClient = { mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } } },
    run: suspend CoroutineScope.(AgentHttpFixture) -> Unit,
) = withTimeout(75.seconds) {
    // Reuse the upstream test-only isolated PG schema / Redis lifecycle, not its synthetic handlers.
    withFrontendHttpFixture(listen = false) { f ->
        val prefix = "fhp-05:${UUID.randomUUID()}"
        RedisTurnStore(client = f.redis, keyPrefix = prefix, wakeupStreamKey = "$prefix:wakeups").use { redisTurns ->
            val turns = ControlledTurnStore(redisTurns)
            val cfg = CloudBackendServerConfig(host = "127.0.0.1", port = 0, insecureHttp = true, turnKeyPrefix = prefix)
            val bridge = CloudEnvironmentRuntimeBridge(dispatcher = f.database.ioDispatcher, sharedRedis = f.redis)
            val registry = AgentCliCredentialRegistry()
            val oauth = CloudOAuthCallbackHub()
            val providerRepo = PostgresProviderRepository(f.database)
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
                home = Path(f.root.toString(), "home"),
                codexHome = Path(f.root.toString(), "codex"),
                agentsHome = Path(f.root.toString(), "agents"),
                defaults = defaultBackendSettings().copy(
                    newSession = io.github.stream29.kodex.cli.settings.KodexNewSessionSettings(
                        providerConfig = AgentProviderConfig.Responses(seededProviderId, fixtureModel).toSelection(),
                    ),
                    toolRouting = io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings(
                        webSearchProviderId = seededProviderId,
                        imageProviderId = seededProviderId,
                    ),
                    sessionTitle = SessionTitleSettings(enabled = false),
                ),
                createClient = { createClient() },
                providerRepository = providerRepo,
                turnStore = turns,
                openOAuthListener = { _, _, _ -> error("OAuth not used in fixture") },
                createPersistence = { owner, dependencies, admission ->
                    createPostgresBackendPersistence(owner, f.database, dependencies, admission, environmentBridge = bridge)
                },
            ) { services ->
                // The existing daemon listener remains unchanged; the new HTTP test routes live in
                // a separate loopback Netty listener over the *same* service graph and real daemon.
                RedisTurnWakeups(sharedClient = f.redis, streamKey = "$prefix:wakeups").use { wakeups ->
                withCloudBackendServer(
                    cfg, f.database, f.tokens, services, oauth, { true },
                    environmentBridge = bridge, agentCliRegistry = registry,
                    turnStore = turns,
                    turnWakeupSource = wakeups.asTurnWakeupSource(),
                    enableTurnWatchdog = false,
                ) { cloud ->
                    val processExecutor = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(f.root.toString()))
                    val executor = object : ClientAgentExecutor by processExecutor {
                        override suspend fun execute(callId: ExecutionCallId, agentId: AgentId?, operation: EnvironmentOperation,
                            injectedEnv: Map<String, String>) =
                            processExecutor.execute(callId, agentId,
                                if (operation is EnvironmentOperation.ExecCommand) operation.copy(tty = false) else operation,
                                injectedEnv)
                    }
                    val daemon = ClientAgentDaemon(
                        ClientAgentConfig(
                            backendUrl = "http://127.0.0.1:${cloud.boundPort}", environmentId = testEnvironment,
                            token = f.environment.plaintextToken, displayName = "FHP-05 fixture",
                            expectedBackendInstanceId = cloud.backendInstanceId, allowInsecureLoopback = true,
                        ), executor,
                    )
                    val observations = ConcurrentLinkedQueue<BusinessObservationEvent>()
                    val drop = AtomicReference<String?>()
                    val subscriptions = CloudBusinessSubscriptions(this, cfg)
                    val hub = cloud.environmentHub
                    val auth = CloudBusinessAuthentication(cfg, validateTransportConfig(cfg), f.database, f.tokens, registry) { host ->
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
                        installCloudSecurityAndAuthPlugins(cfg, validateTransportConfig(cfg), f.database, f.tokens, registry)
                        sendPipeline.intercept(ApplicationSendPipeline.After) {
                            val path = context.request.path()
                            val content = subject as? OutgoingContent ?: return@intercept
                            val selected = drop.get()
                            if (selected != null && path == selected &&
                                (content.status ?: context.response.status()).let {
                                    it == HttpStatusCode.NoContent || it == HttpStatusCode.OK
                                } &&
                                drop.compareAndSet(selected, null)) {
                                context.abortBusinessTransport()
                                finish()
                                throw CancellationException("FHP-05 discarded the actual receipt")
                            }
                        }
                        routing {
                            installCloudBusinessRoutes(
                                auth::authenticate, subscriptions, CloudCommandAdmission(f.redis, prefix),
                                legacy = { _, _ -> BusinessLegacyServices(services.global, services.runtime) },
                                observe = {
                                    logBusinessObservation(it)
                                    observations.add(it)
                                },
                            ) {
                                registerAgentDomains(CloudAgentWorkspaceService(services, bridge))
                                registerEnvironmentTerminalDomains(hub, checkNotNull(hub.terminalStore))
                            }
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
                        run(AgentHttpFixture(url, services, turns, f, hub, registry, drop, observations, daemon, seededProviderId))
                    } finally {
                        withContext(NonCancellable) {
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
    val item = ResponseItem.Message(id = ResponseItemId("msg-$text"), role = MessageRole.Assistant, content = emptyList())
    emit(ResponsesStreamEvent.OutputItemAdded(0, item))
    emit(ResponsesStreamEvent.OutputItemDone(0, item.copy(content = listOf(ContentItem.OutputText(text)))))
    emit(ResponsesStreamEvent.Completed(Response(id = "resp-$text", endTurn = true)))
}

// Seed history without enqueueing a Steer that would start a competing turn.
private suspend fun KodexAgentState.appendUserMessage(content: List<ContentItem>) = modify {
    it.commit(StableUserMessage(content))
}

// Match Q01's storage selection: these HTTP fixtures all use real PG and Redis.
val frontendHttpFoundationTestAgentBusiness by testSuite(compartment = { TestCompartment.RealTime }) {
    test("message authors come from the verified CLI invocation, not the steer payload") {
        withRealAgentHttp { f ->
            val caller = f.root()
            val target = f.root()
            val sourceSettings = f.repo.openSessions.value.getValue(caller).runtime
            val source = sourceSettings.storage.getSettingsAt(sourceSettings.latestIndex.value)
            sourceSettings.updateSettings(source.copy(name = "Verified source"))
            val lease = f.turns.actual.startTurn(target, "hold-messages")
            try {
                val forged = StableUserMessage(listOf(ContentItem.InputText("hello")), AgentId(9999), "Spoofed")
                f.business(f.cli(caller)) { api ->
                    val epoch = api.getCacheNonce(target)
                    assertEquals(ControlAdmission.Accepted, api.submitControl(target, TurnControl.Steer("cli-author", epoch, listOf(forged))))
                    api.submit(target, forged.content)
                }
                f.business { api ->
                    val epoch = api.getCacheNonce(target)
                    assertEquals(ControlAdmission.Accepted, api.submitControl(target, TurnControl.Steer("operator-author", epoch, listOf(forged))))
                    val received = api.getPendingSteer(target).filterIsInstance<StableUserMessage>()
                    assertEquals(listOf(caller, caller, null), received.map { it.authorAgentId })
                    assertEquals(listOf("Verified source", "Verified source", null), received.map { it.authorName })
                }
            } finally {
                f.turns.actual.finishTurn(target, lease.turnId, force = true)
            }
        }
    }

    test("canonical registrations deny unauthenticated and EnvironmentAgent; A12-A14 absent") {
        withRealAgentHttp { f ->
            val peer = f.root()
            val shipped = AgentBusinessRoutes.all.filterNot { it.id in setOf("A12", "A13", "A14") }
            val ops = mutableSetOf<String>()
            HttpClient(CIO).use { client ->
                for (route in AgentBusinessRoutes.all) {
                    val path = route.pathTemplate.replace("{agentId}", peer.value.toString())
                        .replace("{askId}", "1").replace("{nonce}", "1").replace("{textKey}", "AAAAAAAAAAAAAAAAAAAAAA")
                        .replace("{commandId}", "command-1")
                    suspend fun status(bearer: String?) = client.request(f.url + path) {
                        method = if (route.method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post
                        bearer?.let { bearerAuth(it) }
                    }.status
                    if (route !in shipped) {
                        assertEquals(HttpStatusCode.NotFound, status(f.operator), route.id)
                    } else {
                        assertEquals(HttpStatusCode.Unauthorized, status(null), route.id)
                        assertEquals(HttpStatusCode.Forbidden, status(f.fixture.environment.plaintextToken), route.id)
                        ops += route.id
                    }
                }
            }
            assertEquals(41, ops.size)
            assertEquals(ops, f.observations.map { it.operation }.toSet())
            assertTrue(f.observations.none { it.stage == BusinessStage.Handler || it.stage == BusinessStage.Admission })
        }
    }

    test("A15 receipt lost after real Redis admission; stable nonce rejects resend and the owner drains FIFO") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    flow {
                        calls.incrementAndGet()
                        entered.complete(Unit)
                        release.await()
                        finalResponse("confirmed").collect { emit(it) }
                    }
                }
            }
        }) { f ->
            val id = f.root(active = false)
            val remoteLease = "hold-fifo-until-observed"
            f.turns.actual.startTurn(id, remoteLease)
            f.business { a ->
                val target = "/api/agents/${id.value}/messages"
                val sameNonce = "${System.currentTimeMillis()}.${UUID.randomUUID()}"
                f.dropReply.set(target)
                HttpClient(CIO).use { raw ->
                    suspend fun submit() = raw.request(f.url + target) {
                        method = HttpMethod.Post
                        bearerAuth(f.operator)
                        header(HttpHeaders.ContentType, ContentType.Application.Json)
                        header(BusinessCommandNonceHeader, sameNonce)
                        setBody("""{"content":[{"type":"input_text","text":"first"}]}""")
                    }
                    assertFailsWith<Exception> { submit() }
                    assertNull(f.dropReply.get(), "receipt fault must have been reached")
                    val duplicate = submit()
                    assertEquals(HttpStatusCode.Conflict, duplicate.status)
                    assertEquals(COMMAND_ATTEMPT_UNCONFIRMED,
                        BusinessJson.decode(BusinessError.serializer(), duplicate.bodyAsText().encodeToByteArray()).code)
                }
                rejected(AGENT_NOT_ACTIVE, BusinessEffect.NotApplied) {
                    a.submit(id, listOf(ContentItem.InputText("stale")), "old-invocation")
                }
                f.dropReply.set(target)
                unconfirmed { a.submit(id, listOf(ContentItem.InputText("second"))) }
                assertNull(f.repo.openSessions.value[id], "queries and shared submit must not open the Agent")
                val fifo = a.getPendingSteerFlow(id).first().filterIsInstance<StableUserMessage>()
                assertEquals(listOf("first", "second"), fifo.flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text })
                assertEquals(fifo, a.getPendingSteer(id))
                assertFalse(a.requestResume(id), "A23 must not enqueue another resume against a live owner")
                f.turns.actual.finishTurnAndWake(id, remoteLease)
                entered.await()
                assertTrue(a.getRunningTurn(id))
                assertFalse(a.requestResume(id), "busy is a Boolean result, not a transport failure")
                rejected(TURN_BUSY, BusinessEffect.NotApplied) { a.resume(id) }
                release.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
                assertEquals(1, calls.get())
                assertTrue(a.getPendingSteer(id).isEmpty())
                assertEquals(2, f.observations.count { it.operation == "A15" && it.stage == BusinessStage.Handler && it.outcome == BusinessOutcome.Ok })
                // The original active path accepts no content before checking the invocation.
                a.submit(id, emptyList(), expectedInvocationId = "old-but-empty")
                assertEquals(1, calls.get())
                assertTrue(a.getPendingSteer(id).isEmpty())

            }
        }
    }

    test("A34 compares captured old lease against real Redis after replacement; stops only present slot") {
        withRealAgentHttp { f ->
            val id = f.root(active = false)
            val captured = CompletableDeferred<String?>()
            val release = CompletableDeferred<Unit>()
            f.turns.actual.startTurn(id, "old")
            f.turns.onStop = { _, leaseId -> captured.complete(leaseId?.value); release.await() }
            f.business { a ->
                assertTrue(a.getRunningTurnFlow(id).first())
                f.dropReply.set("/api/agents/${id.value}/turn/stop")
                val stop = async { unconfirmed { a.cancelRunningTurn(id) } }
                assertEquals("old", captured.await())
                f.turns.actual.finishTurn(id, "old", force = true)
                f.turns.actual.startTurn(id, "replacement")
                release.complete(Unit)
                stop.await()
                val current = assertNotNull(f.turns.actual.getTurnState(id))
                assertEquals("replacement", current.turnId)
                assertFalse(current.cancelling)
                a.cancelRunningTurn(id)
                assertTrue(assertNotNull(f.turns.actual.getTurnState(id)).cancelling)
                f.turns.actual.finishTurn(id, "replacement", force = true)
                a.cancelRunningTurn(id)
                assertFalse(a.getRunningTurn(id))
                rejected(AGENT_NOT_FOUND, BusinessEffect.NotApplied) { a.cancelRunningTurn(AgentId(Int.MAX_VALUE)) }
            }
        }
    }

    test("A22 waits for owner work independent of its HTTP wait and A33 cancellation; explicit A34 stops local execution") {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    flow {
                        entered.complete(Unit)
                        try { awaitCancellation() } finally { stopped.complete(Unit) }
                    }
                }
            }
        }) { f ->
            val id = f.root()
            f.repo.openSessions.value.getValue(id).runtime.appendUserMessage(listOf(ContentItem.InputText("wake on resume")))
            f.business { a ->
                val resume = async { a.resume(id) }
                entered.await()
                assertFalse(resume.isCompleted)
                // Establish independently pooled real sockets. This JVM fixture uses CIO, not
                // the Linux/Wasm product engines; test the server/owner boundary, not CIO reuse.
                f.business { reader ->
                    val observing = CompletableDeferred<Unit>()
                    val sse = launch { reader.getRunningTurnFlow(id).collect { if (it) observing.complete(Unit) } }
                    observing.await()
                    try { assertTrue(a.getRunningTurn(id)) } finally { sse.cancelAndJoin() }
                }
                resume.cancelAndJoin()
                assertTrue(a.getRunningTurn(id))
                assertFalse(stopped.isCompleted)
                val old = assertNotNull(f.turns.actual.getTurnState(id)).turnId
                assertEquals(old, f.repo.openSessions.value.getValue(id).runtime.let {
                    it.acquiredTurnId(assertNotNull(it.runningTurn.value))
                })
                f.turns.actual.finishTurn(id, old, force = true)
                f.turns.actual.startTurn(id, "replacement-while-old-job-still-running")
                a.cancelRunningTurn(id)
                stopped.await()
                val replacement = assertNotNull(f.turns.actual.getTurnState(id))
                assertEquals("replacement-while-old-job-still-running", replacement.turnId)
                assertFalse(replacement.cancelling)
                f.turns.actual.finishTurn(id, replacement.turnId, force = true)
                a.getRunningTurnFlow(id).first { !it }
            }
        }
    }

    test("history nonce and window, settings false, AskId rejection, inactive owner and cross-agent CLI") {
        withRealAgentHttp { f ->
            val id = f.root()
            val other = f.root(askMode = RequestUserInputMode.NoQuestion)
            val cli = f.cli(id)
            val staleCli = f.cli(id, "stale")
            val wrongGeneration = f.cli(id, generation = ConnectionGeneration(999))
            f.business { a ->
                val nonce = a.getCacheNonce(id)
                val before = a.getLatestIndexFlow(id).first()
                assertEquals(nonce, a.getCacheNonceFlow(id).first())
                assertEquals(before, a.getLatestIndex(id))
                val settings = f.repo.openSessions.value.getValue(id).storage.getSettingsAt(before)
                assertTrue(a.compareAndSetSettings(id, settings, settings.copy(name = "new name")))
                assertFalse(a.compareAndSetSettings(id, settings, settings.copy(name = "stale name")))
                val afterSettings = a.getLatestIndex(id)
                assertTrue(afterSettings > before)
                val types = AgentCommitType.SettingsTypes
                assertEquals(2, a.countCommitsIn(id, nonce, before, afterSettings, types))
                assertEquals(listOf(before), a.getFirstCommitsIn(id, nonce, before, afterSettings, types, 1).map { it.index })
                assertEquals(listOf(afterSettings), a.getLastCommitsIn(id, nonce, before, afterSettings, types, 1).map { it.index })
                assertEquals(0, a.countCommitsIn(id, nonce, afterSettings, before, types))
                rejected(INVALID_HISTORY_BOUNDARY, BusinessEffect.NotApplied) { a.revertHistory(id, 0, nonce) }
                a.revertHistory(id, afterSettings, nonce)
                assertEquals(before, a.getLatestIndexFlow(id).first())
                assertNotEquals(nonce, a.getCacheNonce(id))
                rejected(CACHE_NONCE_MISMATCH, BusinessEffect.NotApplied) { a.revertHistory(id, afterSettings, nonce) }
                rejected(CACHE_NONCE_MISMATCH) { a.countCommitsIn(id, nonce, 0, before, types) }
                val subdir = Files.createDirectory(f.fixture.root.resolve("subdir"))
                val updated = assertIs<ReconfigureAgentExecutionResult.Updated>(
                    a.reconfigureAgentExecution(
                        id,
                        ReconfigureAgentExecutionRequest(
                            targetCwd = AgentCwd(testEnvironment.value, "subdir"),
                            targetProviderConfig = settings.runner.providerConfig,
                        ),
                    ),
                )
                val currentSettings = f.repo.openSessions.value.getValue(id).storage.getSettingsAt(updated.commitIndex)
                assertEquals(AgentCwd(testEnvironment.value, subdir.toRealPath().toString()), currentSettings.cwd)
                val missingDir = assertIs<ReconfigureAgentExecutionResult.Rejected>(
                    a.reconfigureAgentExecution(
                        id,
                        ReconfigureAgentExecutionRequest(
                            targetCwd = AgentCwd(testEnvironment.value, "no-such-directory"),
                            targetProviderConfig = currentSettings.runner.providerConfig,
                        ),
                    ),
                )
                assertEquals(ReconfigureAgentExecutionRejection.NotDirectory, missingDir.reason)
                rejected(ASK_DISABLED, BusinessEffect.NotApplied) { a.createAskUser(other, questions) }
                rejected(ASK_NOT_FOUND, BusinessEffect.NotApplied) { a.submitAskUserAnswer(id, AskId(0), answer) }
                val askCreated = async(start = CoroutineStart.UNDISPATCHED) {
                    f.services.notifications.first { it is Notification.AskUserCreated }
                }
                f.business(cli) { own ->
                    assertEquals(a.getCacheNonce(id), own.getCacheNonce(id))
                    assertEquals(a.getCacheNonce(other), own.getCacheNonce(other))
                    val entry = own.createAskUser(id, questions)
                    assertEquals(entry.askId, assertIs<Notification.AskUserCreated>(askCreated.await()).entry.askId)
                    a.submitAskUserAnswer(id, entry.askId, answer)
                    rejected(ASK_ALREADY_ANSWERED, BusinessEffect.NotApplied) { a.submitAskUserAnswer(id, entry.askId, answer) }
                }
                for (invalid in listOf(staleCli, wrongGeneration)) {
                    f.business(invalid) { rejected(UNAUTHENTICATED) { it.getCacheNonce(id) } }
                }
                val started = CompletableDeferred<Unit>()
                val closed = async {
                    assertFailsWith<BusinessCallException> {
                        a.getCacheNonceFlow(other).collect { started.complete(Unit) }
                    }
                }
                started.await()
                f.repo.closeSession(other)
                assertEquals(AGENT_NOT_ACTIVE, assertIs<BusinessCallFailure.Reported>(closed.await().failure).error.code)
                rejected(AGENT_NOT_ACTIVE) { a.getCacheNonce(other) }
                a.keepAgentAlive(other)
                a.getCacheNonce(other)
            }
        }
    }

    test("Shell uses real daemon registration, flush and EOF; retains buffer in Redis across disconnect") {
        withRealAgentHttp { f ->
            val id = f.root()
            val runtime = f.repo.openSessions.value.getValue(id).runtime
            f.global(f.cli(id)) { g ->
                val exec = runtime.unifiedExecToolClient.execCommand(
                    ExecCommandArguments("cat", "Echo isolated input", yieldTimeMillis = 10),
                )
                val terminalId = assertNotNull(exec.terminalId)
                val first = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.any { it.ref == terminalId }
                }.single { it.ref == terminalId }
                assertNull(first.exitCode)
                assertEquals("Echo isolated input", first.name)
                assertEquals(first, g.listEnvironmentTerminals(agentId = id).single { it.ref == first.ref })
                g.writeEnvironmentTerminal(first.ref, EnvironmentTerminalWriteRequest("once\n", closeInput = true, yieldTimeMs = 2_000L))
                val completed = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.firstOrNull { it.ref == first.ref }?.status == EnvironmentTerminalStatus.Exited
                }.single { it.ref == first.ref }
                assertEquals(first.registrationNonce, completed.registrationNonce)
                val out = g.readEnvironmentTerminalOutput(first.ref)
                assertEquals("once\n", out.head.decodeToString())
                val again = g.readEnvironmentTerminalOutput(first.ref)
                assertTrue(out.head.contentEquals(again.head))
                assertEquals(out.nextOffset, again.nextOffset)
                assertTrue(g.readEnvironmentTerminalOutput(first.ref, offset = out.nextOffset, limit = 0u).head.isEmpty())
                rejected(SHELL_STDIN_CLOSED, BusinessEffect.NotApplied) {
                    g.writeEnvironmentTerminal(first.ref, EnvironmentTerminalWriteRequest("late\n"))
                }
                g.killEnvironmentTerminal(first.ref)
                assertEquals("once\n", g.readEnvironmentTerminalOutput(first.ref).head.decodeToString())

                val second = assertNotNull(runtime.unifiedExecToolClient.execCommand(
                    ExecCommandArguments("cat", "Echo second isolated input", yieldTimeMillis = 10),
                ).terminalId)
                val secondSummary = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.any { it.ref == second }
                }.single { it.ref == second }
                f.dropReply.set("/api/environments/terminals/${secondSummary.ref.value}/write")
                unconfirmed {
                    g.writeEnvironmentTerminal(secondSummary.ref, EnvironmentTerminalWriteRequest("flushed\u0004\n", closeInput = true))
                }
                g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.firstOrNull { it.ref == secondSummary.ref }?.status == EnvironmentTerminalStatus.Exited
                }
                val bytes = g.readEnvironmentTerminalOutput(secondSummary.ref)
                assertEquals("flushed\u0004\n", bytes.head.decodeToString())
                assertEquals(2, f.observations.count { it.operation == "G68" && it.stage == BusinessStage.Handler && it.outcome == BusinessOutcome.Ok })

                val third = assertNotNull(runtime.unifiedExecToolClient.execCommand(
                    ExecCommandArguments("printf 'retained\\n'; cat", "Keep final isolated output", yieldTimeMillis = 15),
                ).terminalId)
                val thirdSummary = g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.any { it.ref == third }
                }.single { it.ref == third }
                withTimeout(5.seconds) {
                    while (g.readEnvironmentTerminalOutput(thirdSummary.ref).head.isEmpty()) delay(15)
                }
                g.killEnvironmentTerminal(thirdSummary.ref)
                g.listEnvironmentTerminalsFlow(agentId = id).first { list ->
                    list.firstOrNull { it.ref == thirdSummary.ref }?.status == EnvironmentTerminalStatus.Exited
                }
                assertEquals("retained\n", g.readEnvironmentTerminalOutput(thirdSummary.ref).head.decodeToString())
                rejected(SHELL_STDIN_CLOSED, BusinessEffect.NotApplied) {
                    g.writeEnvironmentTerminal(thirdSummary.ref, EnvironmentTerminalWriteRequest("late\n"))
                }

                // Verify active close retains the buffer in Redis with natural TTL (never deleted on close)
                // and remains readable via Operator even after the daemon disconnects.
                f.daemon.shutdown("post-close-disconnect")
                f.hub.environments.first { list -> list.none { it.environmentId == testEnvironment && it.status == EnvironmentStatus.Online } }
                f.global { op ->
                    assertEquals("retained\n", op.readEnvironmentTerminalOutput(thirdSummary.ref).head.decodeToString())
                }
                f.fixture.redis.connectStrings().use { conn ->
                    val idxKeys = conn.async().keys("*:idx:${testEnvironment.value}:*:${thirdSummary.sessionId}:${thirdSummary.registrationNonce}").awaitRedisCancellable()
                    assertEquals(1, idxKeys.size)
                    val ref = assertNotNull(conn.async().get(idxKeys.single()).awaitRedisCancellable())
                    val prefix = idxKeys.single().substringBefore(":idx:")
                    assertTrue(conn.async().pttl("$prefix:meta:$ref").awaitRedisCancellable() > 0L)
                    assertTrue(conn.async().pttl("$prefix:buf:$ref").awaitRedisCancellable() > 0L)
                }
            }
        }
    }

    test("A01 injects real CLI source; A02 persists completion despite parent notice failure") {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    flow {
                        entered.complete(Unit)
                        try { awaitCancellation() } finally { stopped.complete(Unit) }
                    }
                }
            }
        }) { f ->
            val parent = f.root()
            val request = SubagentSpawnRequest(SessionSpawnSource(parent, ""), "child", "delegate")
            val child = f.business(f.cli(parent)) { a ->
                assertEquals(
                    SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource),
                    a.spawnSubagent(request.copy(source = request.source.copy(invocationId = "stale"))),
                )
                assertIs<SubagentSpawnResult.Created>(a.spawnSubagent(request)).agentId
            }
            f.business { op ->
                // Spawn accepts the first input; the distributed worker owns starting the turn.
                entered.await()
                // Leave the parent non-resident so its notice uses the exact distributed enqueue.
                f.repo.closeSession(parent)
                f.turns.onEnqueue = { target, control ->
                    if (target == parent && control is TurnControl.Steer &&
                        control.events.any { it is StableSubagentCompletedEvent }) error("isolated notice failure")
                }
                f.business(f.cli(child)) { own ->
                    rejected(AGENT_NOT_ACTIVE, BusinessEffect.NotApplied) { own.completeAgent(child, "stale") }
                    rejected(SUBAGENT_NOTICE_FAILED, BusinessEffect.Partial) { own.completeAgent(child) }
                }
                assertTrue(assertNotNull(f.repo.getAgentRecord(child)).completed)
                assertFalse(stopped.isCompleted)
                rejected(AGENT_COMPLETED, BusinessEffect.NotApplied) { op.submit(child, listOf(ContentItem.InputText("too late"))) }
                op.cancelRunningTurn(child)
                stopped.await()
                op.getRunningTurnFlow(child).first { !it }
                op.keepAgentAlive(parent)
                op.completeAgent(parent)
                assertTrue(f.repo.getEntry(parent).archived)
            }
        }
    }

    test("A24 waits for committed checkpoint; A25 then settles at that index before later steer") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val steerEntered = CompletableDeferred<Unit>()
        val releaseSteer = CompletableDeferred<Unit>()
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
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
            f.repo.openSessions.value.getValue(id).runtime.appendUserMessage(listOf(ContentItem.InputText("compact")))
            f.business { a ->
                val before = a.getLatestIndex(id)
                val result = async { a.forcedCompact(id) }
                entered.await()
                assertFalse(result.isCompleted)
                val clear = async { a.clearPending(id) }
                f.turns.observeControls(id).first { snapshot -> snapshot.commands.any { it is TurnControl.ClearPending } }
                assertFalse(clear.isCompleted)
                a.submit(id, listOf(ContentItem.InputText("queued during compaction")))
                assertEquals(listOf("queued during compaction"), a.getPendingSteer(id)
                    .filterIsInstance<StableUserMessage>().flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text })
                release.complete(Unit)
                val checkpoint = result.await()
                assertTrue(checkpoint > before)
                assertEquals(checkpoint, clear.await())
                steerEntered.await()
                assertTrue(a.getLatestIndex(id) > checkpoint)
                releaseSteer.complete(Unit)
                a.getRunningTurnFlow(id).first { !it }
                assertTrue(a.getPendingSteer(id).isEmpty())
            }
        }
    }

    test("A20 and A21 keep exact provider result/owner, never expose encrypted search state or error text") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val providerModel = AtomicReference<OpenAiModelId>()
        val secret = "provider-detail-must-not-cross-http"
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                search { request ->
                    providerModel.set(request.model)
                    when (calls.incrementAndGet()) {
                        1 -> {
                            entered.complete(Unit)
                            release.await()
                            finished.complete(Unit)
                            OpenAiResult.Success(SearchResponse(secret, "isolated search"))
                        }
                        2 -> OpenAiResult.Success(SearchResponse(secret, "isolated search"))
                        else -> OpenAiResult.Failure(OpenAiErrorResponse(message = secret))
                    }
                }
                generateImage { OpenAiResult.Success(ImageResponse(1, listOf(ImageData("AA==")))) }
            }
        }) { f ->
            val id = f.root()
            f.business(f.cli(id)) { a ->
                val wait = async { a.runWebSearch(id, SearchCommands()) }
                entered.await()
                wait.cancelAndJoin()
                assertFalse(finished.isCompleted)
                release.complete(Unit)
                finished.await()
                assertEquals(1, calls.get())
                assertEquals(OpenAiModelId("gpt-5.6-sol"), providerModel.get())
                val result = a.runWebSearch(id, SearchCommands())
                assertEquals("isolated search", result.output)
                assertNull(result.encryptedOutput)
                rejected(PROVIDER_FAILED) { a.runWebSearch(id, SearchCommands()) }
                val image = a.generateImage(id, ImageGenToolArguments(prompt = "isolated", referencedImagePaths = emptyList()))
                assertEquals("AA==", image.base64)
                assertEquals("image/png", image.mimeType)
                rejected(UNSUPPORTED_IMAGE_INPUT, BusinessEffect.NotApplied) {
                    a.generateImage(id, ImageGenToolArguments(prompt = "isolated", referencedImagePaths = listOf("/never-read")))
                }
                rejected(AGENT_NOT_FOUND, BusinessEffect.NotApplied) {
                    a.runWebSearch(AgentId(Int.MAX_VALUE), SearchCommands())
                }
            }
        }
    }

    test("A22 reports accepted only after the original owner publishes failure; opaque admissions are unknown") {
        val calls = AtomicInteger()
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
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
            val runtime = f.repo.openSessions.value.getValue(id).runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("run")))
            f.business { a ->
                f.turns.onEnqueue = { target, control ->
                    if (target == id && control is TurnControl.Resume) error("opaque fixture admission fault")
                }
                unconfirmed { a.resume(id) }
                assertEquals(0, calls.get())
                f.turns.onEnqueue = { _, _ -> }
                a.resume(id)
                assertFalse(a.getRunningTurn(id))
                assertEquals(1, calls.get())

                val notification = async(start = CoroutineStart.UNDISPATCHED) {
                    f.services.notifications.first { it is Notification.Stop.UnhandledError }
                }
                f.repo.openSessions.value.getValue(failed).runtime.appendUserMessage(listOf(ContentItem.InputText("fail")))
                rejected(AGENT_RUN_FAILURE_REPORTED, BusinessEffect.Accepted) { a.resume(failed) }
                assertEquals(failed, assertIs<Notification.Stop.UnhandledError>(notification.await()).agentId)
                assertEquals(2, calls.get())
            }
        }
    }

    test("A25 proves partial progress only after PG commits an interruption; retry clears only the remainder") {
        withRealAgentHttp(createClient = {
            mockOpenAiClient {
                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                createResponse {
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, ResponseItem.FunctionCall(name = "f1", arguments = "{}", callId = "c1")),
                        ResponsesStreamEvent.OutputItemDone(1, ResponseItem.FunctionCall(name = "f2", arguments = "{}", callId = "c2")),
                        ResponsesStreamEvent.Completed(Response(id = "pending-fixture", endTurn = false)),
                    )
                }
            }
        }) { f ->
            val id = f.root()
            val runtime = f.repo.openSessions.value.getValue(id).runtime
            runtime.appendUserMessage(listOf(ContentItem.InputText("run")))
            runtime.requestResponseApi()
            assertEquals(2, assertIs<KodexAgentStateValue.ToolPending>(runtime.state.value).events.size)
            f.business { a ->
                val before = a.getLatestIndex(id)
                // Reject only the second real commit. The first receipt must survive this PG rollback.
                f.fixture.database.transaction {
                    exec("ALTER TABLE agent_commits ADD CONSTRAINT fhp05_second_clear " +
                        "CHECK (agent_id <> ${id.value} OR commit_index <> ${before + 2})")
                }
                try {
                    rejected(INTERNAL, BusinessEffect.Partial) { a.clearPending(id) }
                    assertEquals(before + 1, a.getLatestIndex(id))
                    assertEquals(1, assertIs<KodexAgentStateValue.ToolPending>(runtime.state.value).events.size)
                } finally {
                    f.fixture.database.transaction {
                        exec("ALTER TABLE agent_commits DROP CONSTRAINT fhp05_second_clear")
                    }
                }
                val after = a.clearPending(id)
                assertEquals(before + 2, after)
                assertEquals(KodexAgentStateValue.ToolCompleted, runtime.state.value)
                assertEquals(after, a.getLatestIndex(id))
                assertEquals(2, a.countCommitsIn(id, a.getCacheNonce(id), before + 1, after, AgentCommitType.WorkTypes))
            }
        }
    }

    test("A35/A36 Agent CLI can inspect workspace; invalid directories and dropped ACK preserve semantics") {
        withRealAgentHttp { f ->
            val id = f.root()
            val validDir = Files.createDirectory(f.fixture.root.resolve("ws-target")).toRealPath().toString()
            val missingDir = f.fixture.root.resolve("ws-missing").toString()
            f.business(f.cli(id)) { cli ->
                val before = cli.getWorkspace(id)
                assertEquals(
                    AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.NotDirectory),
                    cli.compareAndSetWorkspace(
                        id,
                        before,
                        AgentCwd(testEnvironment.value, missingDir),
                    ),
                )
            }
            f.business { a ->
                val initial = a.getWorkspace(id)
                assertEquals(testEnvironment.value, initial.environmentId)
                val badResult = a.compareAndSetWorkspace(
                    id,
                    initial,
                    AgentCwd(testEnvironment.value, missingDir),
                )
                assertEquals(AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.NotDirectory), badResult)
                assertEquals(initial, a.getWorkspace(id))
                assertEquals(2, f.observations.count { it.operation == "A36" && it.stage == BusinessStage.Handler && it.outcome == BusinessOutcome.Ok })

                f.dropReply.set("/api/agents/${id.value}/workspace/compare-and-set")
                unconfirmed {
                    a.compareAndSetWorkspace(
                        id,
                        initial,
                        AgentCwd(testEnvironment.value, validDir),
                    )
                }
                assertNull(f.dropReply.get(), "dropped ACK fault must be consumed")
                assertEquals(AgentCwd(testEnvironment.value, validDir), a.getWorkspace(id))
                assertEquals(3, f.observations.count { it.operation == "A36" && it.stage == BusinessStage.Handler && it.outcome == BusinessOutcome.Ok })
            }
        }
    }
}
