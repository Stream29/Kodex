@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxWorker
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.insertWakeupOutboxInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.waitDeliveryCommandId
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.selectAll
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.MockOpenAiClientBuilder
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.StreamingContentReader
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.coroutines.use
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// The caller owns both services; tests own only their schemas and key namespaces.
internal typealias ManagedTwoPieceStack = CloudTestServices

internal data class CloudNodeContext(
    val services: BackendServices,
    val handle: CloudBackendHandle,
    val turnStore: TurnStore,
    val bridges: AcpBridgeRegistry? = null,
)

internal data class DualCloudContext(
    val database: PostgresDatabase,
    val nodeA: CloudNodeContext,
    val nodeB: CloudNodeContext,
    val operatorToken: String,
    val turnPrefix: String,
    val namespaces: CloudRedisNamespaces,
    val redis: SharedRedisClient,
)

internal val CloudTurnTestModel = OpenAiModelId("test-model")
internal fun mockCloudTurnClient(
    models: List<OpenAiModelId> = listOf(CloudTurnTestModel, OpenAiModelId("changed")),
    block: MockOpenAiClientBuilder.() -> Unit = {},
): OpenAiClient = mockOpenAiClient {
    val catalog = ModelsResponse(models.map { model ->
        ModelInfo(
            slug = model,
            displayName = model.value,
            defaultReasoningLevel = ReasoningEffort.Medium,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "Standard")),
            contextWindow = 272_000L,
        )
    })
    fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(catalog) }
    block()
}

internal suspend fun withDualCloudBackend(
    stack: ManagedTwoPieceStack,
    adminPool: CloudPostgresAdminPool? = null,
    clientA: () -> OpenAiClient = { mockCloudTurnClient() },
    clientB: () -> OpenAiClient = { mockCloudTurnClient() },
    turnLeaseTtlMs: Long = 5_000L,
    turnClaimTtlMs: Long = 10_000L,
    enableWakeupWorkerA: Boolean = false,
    enableWakeupWorkerB: Boolean = true,
    enableWatchdogA: Boolean = false,
    enableWatchdogB: Boolean = false,
    acpPeer: ControlledAcpPeer? = null,
    beforeAcpRelease: (suspend (AgentId, String) -> Unit)? = null,
    turnWakeupPrefetchB: Int = CloudBackendServerConfig.DefaultTurnWakeupPrefetch,
    beforeStartTurnB: (suspend (AgentId) -> Unit)? = null,
    onHeartbeatB: (() -> Unit)? = null,
    clockB: Clock = Clock.System,
    onTurnHookEventB: ((CloudNotificationHookEvent) -> Unit)? = null,
    onTurnStreamingB: ((CloudTurnStreaming) -> Unit)? = null,
    decorateWakeupSourceB: (TurnWakeupSource) -> TurnWakeupSource = { it },
    beforeDrainSessionsB: suspend () -> Unit = {},
    daemonExecutorB: (CoroutineScope.() -> io.github.stream29.kodex.clientagent.ClientAgentExecutor)? = null,
    enableSessionTitles: Boolean = false,
    enableReadOnlyPool: Boolean = false,
    block: suspend CoroutineScope.(DualCloudContext) -> Unit,
) {
    withCloudStorageSlot("dual-cloud") {
        withIsolatedTempDir("kodex-turn-505-") { tempRoot ->
            withIsolatedPostgresSchemaOnHeldSlot(
                adminPool = adminPool,
                postgres = stack.postgres,
                schemaPrefix = "turn_505",
                enableReadOnlyPool = enableReadOnlyPool,
                maxAppPoolSize = 8,
                initializeSchema = { database ->
                    withContext(Dispatchers.IO) {
                        ensureKodexPostgresSchema(database)
                        if (enableReadOnlyPool) {
                            grantReadOnlySqlRole(database, stack.postgres.roUser, enforceReadOnlyRole = false)
                        }
                    }
                },
            ) { database, _ ->
                val tokenStore = PostgresDeviceTokenStore(database)
                val providerRepository = PostgresProviderRepository(database)
                val provider = assertIs<ProviderMutationResult.Success>(providerRepository.upsertApiKey(
                    UpsertApiKeyProviderRequest(
                        label = "Fixture Responses",
                        baseUrl = "https://responses.fixture.invalid",
                        apiKey = "fixture-only",
                    ),
                    Clock.System.now(),
                )).record
                withIsolatedRedisNamespacesOnHeldSlot(
                    redisUri = stack.redisUri,
                    prefix = "turn_505",
                    dedicatedRedis = true,
                ) { redisA, namespaces ->
                    val redisB = withContext(Dispatchers.IO) {
                        SharedRedisClient.open(RedisConnectionConfig(uri = stack.redisUri))
                    }
                    try {
                        RedisTurnStore(
                            client = redisA,
                            keyPrefix = namespaces.turnKeyPrefix,
                            wakeupStreamKey = namespaces.wakeupStreamKey,
                            leaseTtlMs = turnLeaseTtlMs,
                            claimTtlMs = turnClaimTtlMs,
                        ).use { turnStoreA ->
                            RedisTurnStore(
                                client = redisB,
                                keyPrefix = namespaces.turnKeyPrefix,
                                wakeupStreamKey = namespaces.wakeupStreamKey,
                                leaseTtlMs = turnLeaseTtlMs,
                                claimTtlMs = turnClaimTtlMs,
                            ).use { turnStoreB ->
                                val runtimeTurnStoreB = object : TurnStore by turnStoreB {
                                    override suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease {
                                        beforeStartTurnB?.invoke(agentId)
                                        return turnStoreB.startTurn(agentId, leaseId)
                                    }

                                    override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease {
                                        onHeartbeatB?.invoke()
                                        return turnStoreB.heartbeatTurn(agentId, leaseId)
                                    }

                                    override suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean {
                                        beforeAcpRelease?.invoke(agentId, leaseId.value)
                                        return turnStoreB.finishTurnIfIdle(agentId, leaseId)
                                    }
                                }
                                RedisStreamingStore(redisB, turnStoreB, keyPrefix = namespaces.streamingKeyPrefix).use { streamingStoreB ->
                                    CloudTurnStreaming(streamingStoreB, onTurnHookEventB).use { streamingB ->
                                        onTurnStreamingB?.invoke(streamingB)
                                        RedisTurnWakeups(
                                            sharedClient = redisA,
                                            streamKey = namespaces.wakeupStreamKey,
                                            consumerGroup = namespaces.wakeupConsumerGroup,
                                        ).use { wakeupsA ->
                                            RedisTurnWakeups(
                                                sharedClient = redisB,
                                                streamKey = namespaces.wakeupStreamKey,
                                                consumerGroup = namespaces.wakeupConsumerGroup,
                                            ).use { wakeupsB ->
                                                val bridgeA = CloudEnvironmentRuntimeBridge(
                                                    dispatcher = database.ioDispatcher,
                                                    sharedRedis = redisA,
                                                )
                                                val bridgeB = CloudEnvironmentRuntimeBridge(
                                                    dispatcher = database.ioDispatcher,
                                                    sharedRedis = redisB,
                                                )
                                                val titleSettings = SessionTitleSettings(providerId = provider.id.takeIf { enableSessionTitles })
                                                var acpBridgesA: AcpBridgeRegistry? = null
                                                var acpBridgesB: AcpBridgeRegistry? = null
                                                withBackendServicesWithPersistence(
                                                    settingsPersistence = PostgresUnifiedSettingsPersistence(database, redisA, namespaces.commandAdmissionNamespace),
                                                    defaults = defaultBackendSettings().copy(
                                                        sessionTitle = titleSettings,
                                                        newSession = KodexNewSessionSettings(
                                                            providerConfig = AgentProviderSelection.Responses(provider.id, CloudTurnTestModel),
                                                        ),
                                                    ),
                                                    createLoginClient = { StubOpenAiLoginClient },
                                                    createClient = { clientA() },
                                                    providerRepository = providerRepository,
                                                    turnStore = turnStoreA,
                                                    createPersistence = { owner, deps, admission ->
                                                        createPostgresBackendPersistence(
                                                            owner = owner,
                                                            database = database,
                                                            dependencies = deps,
                                                            checkAdmission = admission,
                                                            environmentBridge = bridgeA,
                                                        ).also { acpBridgesA = it.acpBridgeRegistry }
                                                    },
                                                ) { servicesA ->
                                                    withBackendServicesWithPersistence(
                                                        settingsPersistence = PostgresUnifiedSettingsPersistence(database, redisB, namespaces.commandAdmissionNamespace),
                                                        defaults = defaultBackendSettings().copy(
                                                            sessionTitle = titleSettings,
                                                            newSession = KodexNewSessionSettings(
                                                                providerConfig = AgentProviderSelection.Responses(provider.id, CloudTurnTestModel),
                                                            ),
                                                        ),
                                                        createLoginClient = { StubOpenAiLoginClient },
                                                        createClient = { clientB() },
                                                        clock = clockB,
                                                        providerRepository = providerRepository,
                                                        turnStore = runtimeTurnStoreB,
                                                        streamingContentReader = StreamingContentReader(streamingStoreB::follow),
                                                        createPersistence = { owner, deps, admission ->
                                                            createPostgresBackendPersistence(
                                                                owner = owner,
                                                                database = database,
                                                                dependencies = deps,
                                                                checkAdmission = admission,
                                                                environmentBridge = bridgeB,
                                                                streamPublisher = streamingB,
                                                            ).also { acpBridgesB = it.acpBridgeRegistry }
                                                        },
                                                    ) { servicesB ->
                                                        val cfgA = namespaces.serverConfig(
                                                            turnLeaseTtlMs = turnLeaseTtlMs,
                                                            turnClaimTtlMs = turnClaimTtlMs,
                                                        )
                                                        val cfgB = namespaces.serverConfig(
                                                            turnLeaseTtlMs = turnLeaseTtlMs,
                                                            turnClaimTtlMs = turnClaimTtlMs,
                                                            turnWakeupPrefetch = turnWakeupPrefetchB,
                                                        )
                                                        withCloudBackendServer(
                                                            protocolVersion = TestBusinessProtocolVersion,
                                                            config = cfgA,
                                                            database = database,
                                                            tokenStore = tokenStore,
                                                            services = servicesA,
                                                            environmentBridge = bridgeA,
                                                            acpBridges = acpBridgesA,
                                                            checkRedisReady = { redisA.ping() },
                                                            turnStore = turnStoreA,
                                                            turnWakeupSource = wakeupsA.asTurnWakeupSource(),
                                                            enableTurnWakeupWorker = enableWakeupWorkerA,
                                                            enableTurnWatchdog = enableWatchdogA,
                                                            sharedRedis = redisA,
                                                        ) { handleA ->
                                                            withCloudBackendServer(
                                                                protocolVersion = TestBusinessProtocolVersion,
                                                                config = cfgB,
                                                                database = database,
                                                                tokenStore = tokenStore,
                                                                services = servicesB,
                                                                environmentBridge = bridgeB,
                                                                acpBridges = acpBridgesB,
                                                                checkRedisReady = { redisB.ping() },
                                                                turnStore = turnStoreB,
                                                                turnWakeupSource = decorateWakeupSourceB(wakeupsB.asTurnWakeupSource()),
                                                                enableTurnWakeupWorker = enableWakeupWorkerB,
                                                                enableTurnWatchdog = enableWatchdogB,
                                                                sharedRedis = redisB,
                                                                drainSessionsOnShutdown = {
                                                                    beforeDrainSessionsB()
                                                                    servicesB.shutdownSessions()
                                                                },
                                                            ) { handleB ->
                                                                val daemonToken = tokenStore.createToken(
                                                                    label = "turn-control-fixture",
                                                                    role = TokenRole.EnvironmentAgent,
                                                                    boundEnvironmentId = TurnControlDaemonId,
                                                                ).plaintextToken
                                                                val context = DualCloudContext(
                                                                    database = database,
                                                                    nodeA = CloudNodeContext(servicesA, handleA, turnStoreA),
                                                                    nodeB = CloudNodeContext(servicesB, handleB, turnStoreB, acpBridgesB),
                                                                    operatorToken = tokenStore.createToken("turn-control-operator").plaintextToken,
                                                                    turnPrefix = namespaces.turnKeyPrefix,
                                                                    namespaces = namespaces,
                                                                    redis = redisA,
                                                                )
                                                                // A owns the only daemon socket; B must discover it through Redis.
                                                                suspend fun runWhenVisible() = coroutineScope {
                                                                    withTimeout(15.seconds) {
                                                                        handleB.environmentHub.environments.first { environments ->
                                                                            environments.any {
                                                                                it.environmentId == TurnControlDaemonId && it.status == EnvironmentStatus.Online
                                                                            }
                                                                        }
                                                                    }
                                                                    block(context)
                                                                }
                                                                if (acpPeer != null) {
                                                                    acpPeer.connected(handleA, TurnControlDaemonId, daemonToken) { runWhenVisible() }
                                                                } else {
                                                                    withTrackOneCloudTestDaemon(
                                                                        "http://127.0.0.1:${handleA.boundPort}", handleA,
                                                                        TurnControlDaemonId, daemonToken, executorFactory = daemonExecutorB,
                                                                    ) { runWhenVisible() }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            redisB.close()
                        }
                    }
                }
            }
        }
    }
}

internal val TurnControlDaemonId = EnvironmentId("turn-control-test-daemon")

internal suspend fun createInitializedUnopenedRootAgent(
    ctx: DualCloudContext,
    cwd: String = "/multi-instance-work",
    runner: AgentRunnerSettings? = null,
    continuation: ((AgentCwd) -> ContinuationCursor)? = null,
): AgentId {
    val boundRunner = runner ?: AgentRunnerSettings.Responses(AgentProviderConfig.Responses(
        providerId = checkNotNull(ctx.nodeA.services.providerStore.defaultLlmProviderId()),
        model = CloudTurnTestModel,
    ))
    val repoA = ctx.nodeA.services.sessionRepository
    val workspace = AgentCwd(TurnControlDaemonId.value, cwd)
    val agentId = repoA.create(workspace, boundRunner.providerConfig)
    val storage = PostgresAgentStorage.open(ctx.database, agentId)
    storage.initialize(KodexAgentSettings(cwd = workspace, runner = boundRunner))
    continuation?.invoke(workspace)?.let { cursor ->
        storage.seedCommits(StableContinuation(cursor, storage.cacheNonce()))
    }
    return agentId
}

internal suspend fun DualCloudContext.registerAcpProfile(id: String = "controlled-acp") {
    withTestBearerBusiness("http://127.0.0.1:${nodeB.handle.boundPort}", operatorToken) { api ->
        api.global.upsertAcpClientConfig(
            id, "Controlled ACP", TurnControlDaemonId.value, "controlled-peer", emptyList(), emptyMap(),
        )
    }
}

internal suspend fun DualCloudContext.createAcpRoot(): AgentId {
    registerAcpProfile()
    val config = AgentProviderConfig.Acp("controlled-acp")
    return createInitializedUnopenedRootAgent(
        this,
        runner = AgentRunnerSettings.Acp(config),
        continuation = { cwd -> ContinuationCursor.Acp(config.clientConfigId, cwd, "external-acp", lastDispatchedCommitIndex = 0) },
    )
}

internal suspend fun HttpClient.submitToA15(ctx: DualCloudContext, id: AgentId, text: String) {
    val response = post("http://127.0.0.1:${ctx.nodeA.handle.boundPort}/api/agents/${id.value}/messages") {
        bearerAuth(ctx.operatorToken)
        testBusinessProtocol()
        contentType(ContentType.Application.Json)
        setBody(Json.encodeToString(TurnControlRequests.Submit(UUID.randomUUID().toString(), listOf(ContentItem.InputText(text)))))
    }
    assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
}

private suspend fun CloudNodeContext.submit(agentId: AgentId, text: String) =
    services.agent.submit(agentId, TurnControlRequests.Submit(UUID.randomUUID().toString(), listOf(ContentItem.InputText(text))))

private suspend fun CloudNodeContext.answer(
    id: AgentId,
    askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId,
    response: RequestUserInputResponse,
    expectedEpoch: RevertClock? = null,
) = services.agent.submitAskUserAnswer(
    id,
    askId,
    BusinessRequests.SubmitAnswer(expectedEpoch ?: services.agent.observeHead(id).first().revertClock, response),
)

private suspend fun TurnStore.awaitIdle(id: AgentId) = subscribeTurnState(id).first { it == TurnState.NotActive }

private suspend fun TurnStore.activeLease(id: AgentId) = assertIs<TurnState.Active>(getTurnState(id)).leaseId

internal suspend fun ControlledAcpPeer.nextPrompt(vararg text: String): ControlledAcpPeer.Request =
    withTimeout(8.seconds) { requests.receive() }.also {
        assertEquals("session/prompt", it.method)
        val expected = text.toList()
        if (expected == listOf("/compact")) {
            assertEquals(expected, it.texts)
        } else {
            assertEquals(expected, it.businessTexts)
        }
    }

internal suspend fun ControlledAcpPeer.nextCancel(a: ControlledAcpPeer.Request) {
    val cancel = withTimeout(8.seconds) { requests.receive() }
    assertEquals("session/cancel", cancel.method)
    assertEquals(a.bridgeId, cancel.bridgeId)
    assertEquals(a.sessionId, cancel.sessionId)
}

internal suspend fun ControlledAcpPeer.expectNoRequest() {
    assertNull(withTimeoutOrNull(350) { requests.receive() })
}

internal suspend fun ControlledAcpPeer.message(request: ControlledAcpPeer.Request, text: String) =
    update(request, buildJsonObject {
        put("sessionUpdate", "agent_message_chunk")
        put("content", buildJsonObject { put("type", "text"); put("text", text) })
    })

internal suspend fun PostgresAgentStorage.acpHistory() =
    getFirstCommitsIn(0..latestIndex(), AgentCommitType.All, limit = 100)

val acpSteerHandoffEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stackFixture = testFixture { ManagedTwoPieceStack.fromEnvironment() }
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("A15 cancels the in-flight ACP prompt before handoff on the same bridge and lease") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), adminPool = adminPool(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    val oldTurn = ctx.nodeB.turnStore.activeLease(id)
                    val oldHistoryTurn = storage.getSettingsAt(storage.latestIndex()).turnId
                    peer.update(a, Json.parseToJsonElement("""{"sessionUpdate":"tool_call","toolCallId":"old-tool","title":"Working","status":"pending"}""").jsonObject)
                    peer.message(a, "A partial answer")
                    delay(120)

                    http.submitToA15(ctx, id, "B")
                    val cancel = withTimeoutOrNull(3.seconds) { peer.requests.receive() }
                    if (cancel == null) {
                        peer.finish(a)
                        val b = peer.requests.receive()
                        assertEquals(listOf("B"), b.texts)
                        peer.finish(b)
                        error("Regression: A15 admitted B, but B only reached the peer after A returned naturally; no session/cancel")
                    }
                    assertEquals("session/cancel", cancel.method)
                    assertEquals(a.bridgeId, cancel.bridgeId)
                    assertEquals(a.sessionId, cancel.sessionId)
                    http.submitToA15(ctx, id, "C")
                    peer.expectNoRequest()
                    assertEquals(oldTurn, ctx.nodeB.turnStore.activeLease(id))

                    peer.finish(a, "cancelled")
                    val coalesced = peer.nextPrompt("B", "C")
                    assertEquals(a.bridgeId, coalesced.bridgeId)
                    assertEquals(a.sessionId, coalesced.sessionId)
                    assertEquals(oldTurn, ctx.nodeB.turnStore.activeLease(id))
                    assertEquals(oldHistoryTurn, storage.getSettingsAt(storage.latestIndex()).turnId)
                    val history = storage.acpHistory()
                    assertTrue(history.none { it.commit is StableTurnAborted })
                    val nextInput = history.filter { it.commit is StableUserMessage }.drop(1).first()
                    assertTrue(history.any { (it.commit as? StableAcpToolCall)?.status == "failed" && it.index < nextInput.index })
                    assertTrue(storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty().isEmpty())
                    assertTrue(history.any { (it.commit as? StableAssistantMessage)?.content == listOf(ContentItem.OutputText("A partial answer")) })
                    assertIs<TurnPhase.RequestLlm>(assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).phase)
                    peer.message(coalesced, "Handled B and C")
                    peer.finish(coalesced)
                    ctx.nodeA.turnStore.awaitIdle(id)
                    assertTrue(peer.requests.tryReceive().isFailure)
                }
            }
        }
    }

    test("a real ACP result wins before a late A15 submission to an old lease") {
        val peer = ControlledAcpPeer()
        val finishing = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), adminPool = adminPool(), acpPeer = peer, beforeAcpRelease = { _, turnId ->
                finishing.complete(turnId)
                release.await()
            }) { ctx ->
                try {
                    val id = ctx.createAcpRoot()
                    val storage = PostgresAgentStorage(ctx.database, id)
                    HttpClient(CIO).use { http ->
                        http.submitToA15(ctx, id, "A")
                        val a = peer.nextPrompt("A")
                        peer.message(a, "Natural answer")
                        peer.finish(a)
                        val oldTurn = finishing.await()
                        assertEquals(oldTurn, ctx.nodeB.turnStore.activeLease(id).value)
                        http.submitToA15(ctx, id, "B")
                        peer.expectNoRequest()
                        release.complete(Unit)
                        val b = peer.nextPrompt("B")
                        assertEquals(a.bridgeId, b.bridgeId)
                        assertEquals(oldTurn, ctx.nodeB.turnStore.activeLease(id).value)
                        val history = storage.acpHistory()
                        assertTrue(history.none { it.commit is StableTurnAborted })
                        assertTrue(history.any {
                            (it.commit as? StableAssistantMessage)?.content == listOf(ContentItem.OutputText("Natural answer"))
                        })
                        peer.finish(b)
                    }
                } finally {
                    release.complete(Unit)
                }
            }
        }
    }

    test("explicit A65 Stop reuses the pending ACP cancel and preserves queued input") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), adminPool = adminPool(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    delay(120)
                    http.submitToA15(ctx, id, "B")
                    peer.nextCancel(a)
                    val lease = ctx.nodeA.turnStore.activeLease(id)
                    withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) { api ->
                        assertEquals(StopResult.Requested, api.agent.stop(id, AgentControlStopRequest(lease)))
                    }
                    ctx.nodeA.turnStore.awaitIdle(id)
                    assertIs<TurnControl.Steer>(ctx.nodeA.turnStore.listControlsWithVersion(id).commands.single())
                    ctx.nodeA.services.agent.resume(id, TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), null))
                    val next = peer.nextPrompt("B")
                    assertNotEquals(a.bridgeId, next.bridgeId, "The old Bridge still has no reply to A")
                    assertEquals(a.sessionId, next.sessionId)
                    val storage = PostgresAgentStorage(ctx.database, id)
                    assertTrue(storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty().isEmpty())
                    assertEquals(listOf("A", "B"), storage.acpHistory().mapNotNull { it.commit as? StableUserMessage }
                        .flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text })
                    peer.finish(next)
                }
            }
        }
    }

    test("a stale head does not preempt; schedule, subagent, terminal and answer Steers each preempt ACP") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), adminPool = adminPool(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    val epoch = storage.currentHead().revertClock
                    val staleEpoch = RevertClock(epoch.value - 1)
                    ctx.nodeA.turnStore.enqueueControl(id, TurnControl.Steer(
                        "stale", staleEpoch, listOf(StableUserMessage(listOf(ContentItem.InputText("stale")))),
                    ))
                    peer.expectNoRequest()
                    peer.message(a, "Completed A")
                    peer.finish(a)
                    ctx.nodeA.turnStore.awaitIdle(id)
                    http.submitToA15(ctx, id, "B")
                    val b = peer.nextPrompt("B")
                    delay(120)
                    ctx.nodeA.turnStore.enqueueControl(id, TurnControl.Steer(
                        "schedule", epoch, listOf(StableScheduleEvent(7, "Scheduled work")),
                    ))
                    peer.nextCancel(b)
                    peer.finish(b, "cancelled")
                    val scheduled = peer.nextPrompt("[Scheduled event #7]\nScheduled work")
                    delay(120)

                    val repository = ctx.nodeB.services.sessionRepository as
                        io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
                    val child = repository.createChild(
                        id, storage.getSettingsAt(storage.latestIndex()).cwd, AgentProviderConfig.Acp("controlled-acp"),
                    ).agentId
                    PostgresAgentStorage.open(ctx.database, child).initialize(storage.getSettingsAt(storage.latestIndex()))
                    ctx.nodeB.services.agent.completeAgent(child, BusinessRequests.CompleteAgent())
                    peer.nextCancel(scheduled)
                    peer.finish(scheduled, "cancelled")
                    val completed = peer.nextPrompt("[${StableSubagentCompletedEvent(child).notice}]")
                    delay(120)

                    val exit = StableTerminalExitedEvent(17, "worker", "exit 7", 7)
                    val exitCommand = TurnControl.Steer("terminal-fixture", epoch, listOf(exit))
                    ctx.nodeA.services.controlSubmission.submitControl(id, exitCommand)
                    peer.nextCancel(completed)
                    peer.finish(completed, "cancelled")
                    val terminal = peer.nextPrompt("[${exit.notice}]")
                    delay(120)

                    peer.update(terminal, Json.parseToJsonElement("""
                        {"sessionUpdate":"tool_call","toolCallId":"ask-1","name":"ask_question","status":"pending",
                         "args":{"questions":[{"id":"choice","question":"Pick a value"}]}}
                    """).jsonObject)
                    val ask = withTimeout(8.seconds) {
                        while (true) {
                            val entry = storage.getAskUsersAt(storage.latestIndex()).singleOrNull()
                            if (entry != null) return@withTimeout entry
                            delay(20)
                        }
                        error("No question")
                    }
                    ctx.nodeB.answer(id, ask.askId, RequestUserInputResponse(
                        mapOf("choice" to RequestUserInputAnswer(listOf("blue"))),
                    ))
                    peer.nextCancel(terminal)
                    peer.finish(terminal, "cancelled")
                    val next = peer.nextPrompt("[User answered ask #${ask.askId.value}]\n- choice: blue")
                    for (prompt in listOf(b, scheduled, completed, terminal, next)) {
                        assertEquals(a.bridgeId, prompt.bridgeId)
                        assertEquals(a.sessionId, prompt.sessionId)
                    }
                    val commits = storage.acpHistory().map { it.commit }
                    assertEquals(listOf(StableScheduleEvent(7, "Scheduled work")), commits.filterIsInstance<StableScheduleEvent>())
                    assertEquals(
                        listOf(StableSubagentCompletedEvent(child, completionEventId = DynamicEventId.Completed(child, 0L).encode())),
                        commits.filterIsInstance<StableSubagentCompletedEvent>(),
                    )
                    assertEquals(listOf(exit), commits.filterIsInstance<StableTerminalExitedEvent>())
                    assertEquals(ask.askId, commits.filterIsInstance<StableAskUserEvent>().single().askId)
                    assertTrue(commits.none { it is StableTurnAborted })
                    peer.message(next, "Handled queued events")
                    peer.finish(next)
                    ctx.nodeA.turnStore.awaitIdle(id)
                    peer.expectNoRequest()
                }
            }
        }
    }

    test("an unanswered ask and CLI ask create --wait do not shield ACP from steer") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), adminPool = adminPool(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "Before asks")
                    val first = peer.nextPrompt("Before asks")
                    peer.update(first, Json.parseToJsonElement("""
                        {"sessionUpdate":"tool_call","toolCallId":"native-ask","name":"ask_question","status":"pending",
                         "args":{"questions":[{"id":"native","question":"Is it ready?"}]}}
                    """).jsonObject)
                    val waiter = async {
                        val cli = TestCloudCliCommands(http, "http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken)
                        cli.run(
                            "ask", "create", "--agent", id.value.toString(), "--stdin", "--wait",
                            stdin = """{"questions":[{"id":"cli","header":"Fixture","question":"Pick a value"}]}""",
                        )
                    }
                    try {
                        val asks = withTimeout(10.seconds) {
                            var entries = storage.getAskUsersAt(storage.latestIndex())
                            while (entries.size < 2 && !waiter.isCompleted) {
                                delay(20)
                                entries = storage.getAskUsersAt(storage.latestIndex())
                            }
                            assertEquals(2, entries.size, if (waiter.isCompleted) waiter.await().body else null)
                            entries
                        }
                        assertTrue(asks.all { it.answer == null })
                        val cliAsk = asks.single { it.deliveryMode == AskUserDeliveryMode.SynchronousCli }
                        delay(120)
                        http.submitToA15(ctx, id, "Steer during both asks")
                        peer.nextCancel(first)
                        peer.finish(first, "cancelled")
                        val next = peer.nextPrompt("Steer during both asks")
                        assertEquals(first.bridgeId, next.bridgeId)
                        assertEquals(first.sessionId, next.sessionId)
                        assertFalse(waiter.isCompleted)
                        val answer = RequestUserInputResponse(mapOf("cli" to RequestUserInputAnswer(listOf("blue"))))
                        ctx.nodeB.answer(id, cliAsk.askId, answer)
                        assertEquals(answer, withTimeout(8.seconds) { waiter.await() }.successfulAskAnswer())
                        peer.expectNoRequest()
                        peer.message(next, "Finished with an unanswered native ask")
                        peer.finish(next)
                        ctx.nodeA.turnStore.awaitIdle(id)
                        assertTrue(storage.acpHistory().none { it.commit is StableTurnAborted })
                    } finally {
                        waiter.cancelAndJoin()
                    }
                }
            }
        }
    }

    test("bridge exit during steer preserves the pending input for recovery") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), adminPool = adminPool(), acpPeer = peer, enableWatchdogB = true) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    peer.message(a, "Partial before disconnect")
                    delay(120)
                    http.submitToA15(ctx, id, "B")
                    peer.nextCancel(a)
                    val oldTurn = ctx.nodeB.turnStore.activeLease(id)
                    peer.disconnect(a)
                    val b = peer.nextPrompt("B")
                    assertNotEquals(a.bridgeId, b.bridgeId)
                    assertEquals(a.sessionId, b.sessionId)
                    assertNotEquals(oldTurn, ctx.nodeB.turnStore.activeLease(id))
                    assertTrue(storage.acpHistory().none { it.commit is StableTurnAborted })
                    peer.finish(b)
                }
            }
        }
    }
}

private suspend fun countSteerSnapshotRows(database: PostgresDatabase): Int = withContext(Dispatchers.IO) {
    database.transaction {
        AgentCommitsTable.selectAll().where { AgentCommitsTable.type eq "steer_snapshot" }.count().toInt()
    }
}

internal fun assistantFinalFlow(text: String) = flow {
    val msg = ResponseItem.Message(
        id = ResponseItemId("msg-${UUID.randomUUID()}"),
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText(text)),
    )
    emit(ResponsesStreamEvent.OutputItemAdded(0, msg.copy(content = emptyList())))
    emit(ResponsesStreamEvent.OutputItemDone(0, msg))
    emit(ResponsesStreamEvent.Completed(Response(id = "resp-${UUID.randomUUID()}", endTurn = true)))
}

private fun wakeupTestClient(respond: suspend FlowCollector<ResponsesStreamEvent>.(String) -> Unit): OpenAiClient =
    mockCloudTurnClient {
        createResponse { request ->
            val prompt = request.input.filterIsInstance<ResponseItem.Message>()
                .last { it.role == MessageRole.User }
                .content.filterIsInstance<ContentItem.InputText>().single().text
            flow { respond(prompt) }
        }
    }

private suspend fun DualCloudContext.awaitWakeupFinal(agentId: AgentId, text: String, timeout: Duration = 15.seconds) {
    val storage = PostgresAgentStorage(database, agentId)
    withTimeout(timeout) {
        while (storage.acpHistory().none { entry ->
                (entry.commit as? StableAssistantMessage)?.content?.filterIsInstance<ContentItem.OutputText>()
                    ?.any { it.text == text } == true
            }
        ) delay(20)
    }
}

private suspend fun DualCloudContext.awaitWakeupPendingCount(expected: Long) {
    val commands = redis.connectStrings().async()
    withTimeout(5.seconds) {
        while (commands.xpending(namespaces.wakeupStreamKey, namespaces.wakeupConsumerGroup)
                .awaitRedisCancellable().count != expected
        ) delay(20)
    }
}

val cloudTurnControlEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stackFixture = testFixture { ManagedTwoPieceStack.fromEnvironment() }
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("watchdog discards late Redis work after a committed delete without post-commit cleanup") {
        withTimeout(15.seconds) {
            withDualCloudBackend(
                stackFixture(), adminPool = adminPool(), enableWakeupWorkerB = false,
                turnLeaseTtlMs = 500, turnClaimTtlMs = 500,
            ) { ctx ->
                val root = createInitializedUnopenedRootAgent(ctx)
                val storage = PostgresAgentStorage.open(ctx.database, root)
                val settings = storage.getSettingsAt(0)
                val lease = TurnLeaseId("delete-race")
                val peer = ctx.nodeB.services.sessionRepository
                val store = ctx.nodeB.turnStore
                store.startTurn(root, lease)
                val (_, frontier) = storage.beginTurn(lease.value)
                val observed = CompletableDeferred<Unit>()
                val enqueue = CompletableDeferred<Unit>()
                val lateEntry = async {
                    assertNotNull(peer.getAgentRecord(root))
                    observed.complete(Unit)
                    enqueue.await()
                    store.enqueueControl(root, TurnControl.Compact("late-delete-control", frontier.revertClock))
                }

                // Exercise normal PG deletion but omit all post-commit Redis cleanup, as on process loss.
                observed.await()
                testKodexAgentDependencies(turnStore = ctx.nodeA.turnStore).use { dependencies ->
                    PostgresKodexSessionRepository(ctx.database, dependencies).use { it.delete(root) }
                }
                enqueue.complete(Unit)
                assertEquals(ControlAdmission.Accepted, lateEntry.await())
                assertNull(peer.getAgentRecord(root))
                assertNull(peer.newRuntime(root))
                assertTrue(runCatching {
                    peer.spawnSubagent(root, settings, StableUserMessage(listOf(ContentItem.InputText("late child"))))
                }.isFailure)
                assertTrue(runCatching {
                    storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                        listOf(StableUserMessage(listOf(ContentItem.InputText("must not persist")))),
                        expectedLeaseId = lease.value)
                }.isFailure)
                assertEquals(1, store.listControlsWithVersion(root).commands.size)
                val watchdog = assertNotNull(ctx.nodeB.handle.turnWatchdog)
                while (watchdog.reconcileExpired() == 0) delay(25)
                assertTrue(store.listControlsWithVersion(root).commands.isEmpty())
                with(store.inspectTurnRecoveryState(root)) {
                    assertNull(liveTurn)
                    assertNull(retainedState)
                    assertFalse(hasActiveClaim)
                }
                assertNull(peer.getAgentRecord(root))
            }
        }
    }

    test("completed children still receive background wakeups without reopening and soft-reopen on explicit resume and submit") {
        val inferences = AtomicInteger()
        val parentTimeline = CompletableDeferred<PostgresAgentStorage>()
        val parentTarget = CompletableDeferred<Pair<io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository, AgentId>>()
        withDualCloudBackend(stackFixture(), adminPool = adminPool(), enableWakeupWorkerB = false, clientA = {
            wakeupTestClient { prompt ->
                inferences.incrementAndGet()
                val (repo, parentId) = parentTarget.await()
                // Hold the reopened child at an explicit wait rather than triggering completion recovery.
                if (repo.getAgentRecord(parentId)?.completed == false) {
                    parentTimeline.await().createAskUser(RequestUserInputArgs(
                        listOf(RequestUserInputQuestion("confirm", "Confirm", "Continue?")),
                    ))
                }
                emitAll(assistantFinalFlow("Handled $prompt"))
            }
        }) { ctx ->
            val root = createInitializedUnopenedRootAgent(ctx)
            val repo = ctx.nodeA.services.sessionRepository as
                io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
            val settings = PostgresAgentStorage(ctx.database, root).getSettingsAt(0)
            val parent = repo.createChild(root, settings.cwd, settings.runner.providerConfig).agentId
            val parentStorage = PostgresAgentStorage.open(ctx.database, parent)
            parentStorage.initialize(settings)
            parentTarget.complete(repo to parent)
            parentTimeline.complete(parentStorage)
            val grandchild = repo.createChild(parent, settings.cwd, settings.runner.providerConfig).agentId
            assertTrue(repo.markChildCompleted(parent).transitioned)
            assertTrue(assertNotNull(repo.getAgentRecord(parent)).completed)
            assertFalse(assertNotNull(repo.getAgentRecord(root)).completed)

            val grandchildStorage = PostgresAgentStorage.open(ctx.database, grandchild)
            grandchildStorage.initialize(settings)
            val awaitArguments = AwaitEventArguments(message = "Await before completion", timeoutSeconds = 120)
            val now = Clock.System.now()
            grandchildStorage.seedCommits(StableUserMessage(listOf(ContentItem.InputText("wait for background work"))))
            val grandchildFrontier = grandchildStorage.currentMainTrackFrontier()
            val parkedIdx = grandchildStorage.commitIfAt(
                grandchildFrontier.revertClock,
                grandchildFrontier.turnClock,
                grandchildFrontier.mainTrackIndex,
                emptyList(),
                now,
                pendingDrafts = listOf(PendingToolDraft.Await(PendingAwaitIntent("completed-await", arguments = awaitArguments))),
            )
            val pending = assertIs<PendingAwait>(grandchildStorage.getUnstableAtOrNull(parkedIdx).orEmpty().single())
            val pendingAwaitId = assertNotNull(pending.awaitId)
            assertTrue(repo.markChildCompleted(grandchild).transitioned)
            assertTrue(assertNotNull(repo.getAgentRecord(grandchild)).completed)

            val turns = ctx.nodeA.turnStore
            val lateControls = listOf(
                TurnControl.Steer("late-completion", null, listOf(StableSubagentCompletedEvent(grandchild))),
                TurnControl.Steer("late-terminal", null, listOf(StableTerminalExitedEvent(17, "worker", "exit 7", 7))),
            )
            val timeout = TurnControl.BuiltinAwaitEvent(
                commandId = waitDeliveryCommandId(pendingAwaitId),
                targetEpoch = grandchildStorage.currentHead().revertClock,
                awaitId = pendingAwaitId,
                callId = pending.callId,
                outcome = EventOutcome.TimedOut(
                    eventId = "await:${pendingAwaitId.value}:timeout",
                    occurredAt = kotlin.time.Clock.System.now(),
                ),
            )
            ctx.database.suspendTransaction {
                for (control in lateControls) {
                    insertWakeupOutboxInTx(ctx.database.config.schema, parent, control)
                }
                insertWakeupOutboxInTx(ctx.database.config.schema, grandchild, timeout)
            }
            val outboxWorkerScope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
            )
            val outboxWorker = WakeupOutboxWorker(database = ctx.database, scope = outboxWorkerScope, turnStore = turns)
            try {
                withTimeout(10.seconds) {
                    while (
                        ctx.database.transaction {
                            exec("SELECT COUNT(*) FROM pg_wakeup_outbox WHERE agent_id IN (${parent.value}, ${grandchild.value})") { rs ->
                                rs.next()
                                rs.getLong(1)
                            } ?: 0L
                        } > 0L
                    ) {
                        outboxWorker.triggerWake()
                        delay(20)
                    }
                }
            } finally {
                outboxWorker.closeAndJoin()
                outboxWorkerScope.cancel()
            }
            assertTrue(assertNotNull(repo.getAgentRecord(parent)).completed)
            val parentCommandIds = turns.listControlsWithVersion(parent).commands.map(TurnControl::commandId)
            assertTrue("late-completion" in parentCommandIds, parentCommandIds.toString())
            assertTrue("late-terminal" in parentCommandIds, parentCommandIds.toString())
            assertEquals(
                listOf(timeout.commandId),
                turns.listControlsWithVersion(grandchild).commands.map(TurnControl::commandId),
            )
            assertEquals(listOf(pending), grandchildStorage.getUnstableAtOrNull(grandchildStorage.latestIndex()))

            // Completed child processes background wakeups (including grandchild's outbox notice) without reopening or completion reminder.
            handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
            withTimeout(10.seconds) {
                while (
                    ctx.database.transaction {
                        exec("SELECT COUNT(*) FROM pg_wakeup_outbox WHERE agent_id = ${parent.value}") { rs ->
                            rs.next()
                            rs.getLong(1)
                        } ?: 0L
                    } > 0L || turns.listControlsWithVersion(parent).commands.isNotEmpty()
                ) {
                    handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
                    delay(20)
                }
            }
            turns.awaitIdle(parent)
            val inferencesBeforeResume = inferences.get()
            assertTrue(inferencesBeforeResume >= 1)
            assertTrue(assertNotNull(repo.getAgentRecord(parent)).completed)

            // Seed a resumable user prompt and verify explicit interactive resume soft-reopens the child.
            parentStorage.seedCommits(StableUserMessage(listOf(ContentItem.InputText("unfinished child task"))))
            val frontier = parentStorage.currentMainTrackFrontier()
            val leaseId = TurnLeaseId("completed-child-test")
            turns.startTurn(parent, leaseId)
            val resume = TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), frontier.revertClock)
            ctx.nodeA.services.agent.resume(parent, resume)
            assertFalse(assertNotNull(repo.getAgentRecord(parent)).completed)
            handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
            assertEquals(leaseId, turns.activeLease(parent))
            assertEquals(resume.commandId, assertIs<TurnControl.Resume>(turns.listControlsWithVersion(parent).commands.single()).commandId)

            assertEquals(TurnReleasePhase.Active, turns.releaseAndWake(parent, leaseId))
            handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
            ctx.awaitWakeupFinal(parent, "Handled unfinished child task")
            turns.awaitIdle(parent)
            assertEquals(inferencesBeforeResume + 1, inferences.get())

            assertTrue(repo.markChildCompleted(parent).transitioned)
            ctx.nodeA.submit(parent, "explicit child input")
            assertFalse(assertNotNull(repo.getAgentRecord(parent)).completed)
            handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
            ctx.awaitWakeupFinal(parent, "Handled explicit child input")
            turns.awaitIdle(parent)
            assertEquals(inferencesBeforeResume + 2, inferences.get())
            assertEquals(parent, assertNotNull(repo.getAgentRecord(grandchild)).parentAgentId)
            assertTrue(assertNotNull(repo.getAgentRecord(grandchild)).completed)
            assertEquals(TurnState.NotActive, turns.getTurnState(parent))
        }
    }

    test("G: prefetch two admits four held turns and a fifth input, then isolates Stop and provider failure") {
        withTimeout(60.seconds) {
            val stack = stackFixture()
            val started = (1..4).associate { "long-$it" to CompletableDeferred<Unit>() }
            val stopped = CompletableDeferred<Unit>()
            val failProvider = CompletableDeferred<Unit>()
            val releaseSiblings = CompletableDeferred<Unit>()
            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                turnWakeupPrefetchB = 2,
                clientB = {
                    wakeupTestClient { prompt ->
                        started[prompt]?.complete(Unit)
                        when (prompt) {
                            "long-1" -> try {
                                awaitCancellation()
                            } finally {
                                stopped.complete(Unit)
                            }
                            "long-2" -> {
                                failProvider.await()
                                error("injected post-lease provider failure")
                            }
                            "long-3", "long-4" -> releaseSiblings.await()
                        }
                        emitAll(assistantFinalFlow("final for $prompt"))
                    }
                },
            ) { ctx ->
                val agents = started.keys.associateWith { createInitializedUnopenedRootAgent(ctx, cwd = "/g-$it") }
                val fifth = createInitializedUnopenedRootAgent(ctx, cwd = "/g-fifth")
                val after = createInitializedUnopenedRootAgent(ctx, cwd = "/g-after")
                for ((prompt, agent) in agents) ctx.nodeA.submit(agent, prompt)
                withTimeout(15.seconds) { started.values.forEach { it.await() } }
                val leases = agents.mapValues { (_, agent) -> ctx.nodeA.turnStore.activeLease(agent) }

                ctx.nodeA.submit(fifth, "fifth")
                ctx.awaitWakeupFinal(fifth, "final for fifth")
                ctx.awaitWakeupPendingCount(expected = 0)
                for ((prompt, agent) in agents) {
                    assertEquals(leases.getValue(prompt), ctx.nodeA.turnStore.activeLease(agent))
                }

                val stoppedAgent = agents.getValue("long-1")
                val failedAgent = agents.getValue("long-2")
                assertEquals(StopResult.Requested, ctx.nodeA.services.agent.stop(stoppedAgent, AgentControlStopRequest(leases.getValue("long-1"))))
                failProvider.complete(Unit)
                withTimeout(15.seconds) {
                    stopped.await()
                    ctx.nodeA.turnStore.awaitIdle(stoppedAgent)
                    ctx.nodeA.turnStore.awaitIdle(failedAgent)
                }
                val stoppedStorage = PostgresAgentStorage(ctx.database, stoppedAgent)
                assertTrue(stoppedStorage.getUnstableAtOrNull(stoppedStorage.latestIndex()).orEmpty().isEmpty())

                ctx.nodeA.submit(after, "after")
                ctx.awaitWakeupFinal(after, "final for after")
                for (prompt in listOf("long-3", "long-4")) {
                    assertEquals(leases.getValue(prompt), ctx.nodeA.turnStore.activeLease(agents.getValue(prompt)))
                }
                releaseSiblings.complete(Unit)
                for (prompt in listOf("long-3", "long-4")) {
                    ctx.awaitWakeupFinal(agents.getValue(prompt), "final for $prompt")
                }
            }
        }
    }

    test("G: pre-lease failure leaves the wakeup pending for Redis reclaim") {
        withTimeout(60.seconds) {
            val stack = stackFixture()
            val failStart = AtomicBoolean(true)
            val firstDisposition = CompletableDeferred<Boolean>()
            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                turnWakeupPrefetchB = 2,
                beforeStartTurnB = { check(!failStart.get()) { "injected transient lease admission failure" } },
                decorateWakeupSourceB = { source ->
                    object : TurnWakeupSource by source {
                        override suspend fun consume(prefetch: Int, onWakeup: suspend (String) -> Boolean) {
                            source.consume(prefetch) { agent -> onWakeup(agent).also { firstDisposition.complete(it) } }
                        }
                    }
                },
                clientB = { wakeupTestClient { emitAll(assistantFinalFlow("reclaimed")) } },
            ) { ctx ->
                val agent = createInitializedUnopenedRootAgent(ctx, cwd = "/g-prelease")
                ctx.nodeA.submit(agent, "retry via reclaim")
                assertFalse(withTimeout(10.seconds) { firstDisposition.await() })
                assertEquals(TurnState.NotActive, ctx.nodeA.turnStore.getTurnState(agent))
                assertTrue(ctx.nodeA.turnStore.listControlsWithVersion(agent).commands.isNotEmpty())
                ctx.awaitWakeupPendingCount(expected = 1)
                failStart.set(false)
                ctx.awaitWakeupFinal(agent, "reclaimed", timeout = 25.seconds)
                ctx.awaitWakeupPendingCount(expected = 0)
            }
        }
    }

    test("G: server cancellation joins the consumer and handed-off turn before draining sessions") {
        withTimeout(60.seconds) {
            val providerEntered = CompletableDeferred<Unit>()
            val consumerStopped = CompletableDeferred<Unit>()
            val turnCleanupEntered = CompletableDeferred<Boolean>()
            val finishTurnCleanup = CompletableDeferred<Unit>()
            val turnCleanupFinished = CompletableDeferred<Unit>()
            val sessionDrainStarted = CompletableDeferred<Boolean>()
            val server = launch {
                withDualCloudBackend(
                    stack = stackFixture(),
                    adminPool = adminPool(),
                    turnWakeupPrefetchB = 2,
                    decorateWakeupSourceB = { source ->
                        object : TurnWakeupSource by source {
                            override suspend fun consume(prefetch: Int, onWakeup: suspend (String) -> Boolean) {
                                try {
                                    source.consume(prefetch, onWakeup)
                                } finally {
                                    consumerStopped.complete(Unit)
                                }
                            }
                        }
                    },
                    beforeDrainSessionsB = {
                        sessionDrainStarted.complete(turnCleanupFinished.isCompleted)
                    },
                    clientB = {
                        wakeupTestClient {
                            try {
                                providerEntered.complete(Unit)
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) {
                                    turnCleanupEntered.complete(consumerStopped.isCompleted)
                                    finishTurnCleanup.await()
                                    turnCleanupFinished.complete(Unit)
                                }
                            }
                        }
                    },
                ) { ctx ->
                    val agent = createInitializedUnopenedRootAgent(ctx, cwd = "/g-shutdown")
                    ctx.nodeA.submit(agent, "shutdown")
                    awaitCancellation()
                }
            }
            try {
                withTimeout(15.seconds) { providerEntered.await() }
                server.cancel()
                assertTrue(withTimeout(10.seconds) { turnCleanupEntered.await() })
                assertFalse(sessionDrainStarted.isCompleted)
                finishTurnCleanup.complete(Unit)
                assertTrue(withTimeout(10.seconds) { sessionDrainStarted.await() })
                server.join()
            } finally {
                finishTurnCleanup.complete(Unit)
                server.cancelAndJoin()
            }
        }
    }

    test("Scenario 1: Dual-instance wakeup, ownership, live Redis visibility, and cross-instance delete protection") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llmCallsB = AtomicInteger(0)

            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                clientB = {
                    mockCloudTurnClient {
                        createResponse {
                            flow {
                                llmCallsB.incrementAndGet()
                                val item = ResponseItem.Message(
                                    id = ResponseItemId("msg-s1"),
                                    role = MessageRole.Assistant,
                                    content = emptyList(),
                                )
                                emit(ResponsesStreamEvent.OutputItemAdded(0, item))
                                entered.complete(Unit)
                                release.await()
                                emit(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0,
                                        item.copy(content = listOf(ContentItem.OutputText("done on B"))),
                                    ),
                                )
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-s1", endTurn = true)))
                            }
                        }
                    }
                },
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-1")

                // Instance A submits with ZERO local openSession.
                ctx.nodeA.submit(agentId, "hello from A")
                assertEquals(0, countSteerSnapshotRows(ctx.database))

                // The Redis wakeup stream wakes Instance B.
                entered.await()
                assertEquals(1, llmCallsB.get())

                // Instance A observes runningTurn, runningGroups, entry.running, and drained pendingSteer via Redis without local openSession.
                assertIs<TurnState.Active>(ctx.nodeA.turnStore.getTurnState(agentId))
                assertIs<TurnState.Active>(ctx.nodeA.services.agent.observeTurnState(agentId).first())
                assertTrue(ctx.nodeA.services.sessionRepository.getEntry(agentId).running)
                assertTrue(ctx.nodeA.services.sessionRepository.listEntries().single { it.rootAgentId == agentId }.running)
                suspend fun groupRunning(): Boolean {
                    val groups = assertIs<CatalogReadResult.GroupsOnly>(ctx.nodeA.services.global.readCatalog(CatalogReadQuery.GroupsOnly))
                    return groups.groups.single { it.cwd == "/scenario-1" }.partitions.values.any { it.hasRunning }
                }
                assertTrue(groupRunning())
                assertTrue(ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands.isEmpty())

                // Cross-instance delete() check: seed an active Turn lease on a child subagent and verify Node A refuses deletion.
                val childId = withContext(Dispatchers.IO) {
                    ctx.database.transaction {
                        val nextId = AgentsTable.insertReturning(listOf(AgentsTable.agentId)) {
                            it[rootAgentId] = agentId.value
                            it[parentAgentId] = agentId.value
                            it[cwdEnvironment] = TurnControlDaemonId.value
                            it[cwdPath] = "/scenario-1"
                            it[providerConfig] = AgentProviderConfig.Responses(providerId = "test-provider", model = CloudTurnTestModel)
                        }.single()[AgentsTable.agentId]
                        AgentId(nextId)
                    }
                }
                val childLease = TurnLeaseId("child-turn-b")
                ctx.nodeB.turnStore.startTurn(childId, childLease)
                try {
                    assertFailsWith<RunningSubagentsPreventDeletion> {
                        ctx.nodeA.services.sessionRepository.delete(agentId)
                    }
                } finally {
                    assertTrue(ctx.nodeB.turnStore.finishTurnIfIdle(childId, childLease))
                }

                // Release Instance B's LLM response and verify idle transition propagates to Node A.
                release.complete(Unit)
                ctx.nodeA.turnStore.awaitIdle(agentId)
                assertEquals(TurnState.NotActive, ctx.nodeA.turnStore.getTurnState(agentId))
                assertFalse(groupRunning())
                assertEquals(0, countSteerSnapshotRows(ctx.database))
            }
        }
    }

    test("Scenario 2: Cross-instance steer preemption & same-turn drain with zero steer_snapshot rows") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val firstCallStreaming = CompletableDeferred<Unit>()
            val firstCallCancelled = CompletableDeferred<Unit>()
            val secondCallSawBothMessages = CompletableDeferred<Boolean>()
            val callCount = AtomicInteger(0)

            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                clientB = {
                    mockCloudTurnClient {
                        createResponse { request ->
                            val attempt = callCount.incrementAndGet()
                            if (attempt == 1) {
                                flow {
                                    emit(
                                        ResponsesStreamEvent.OutputItemAdded(
                                            0,
                                            ResponseItem.Message(
                                                id = ResponseItemId("msg-s2-1"),
                                                role = MessageRole.Assistant,
                                                content = emptyList(),
                                            ),
                                        ),
                                    )
                                    firstCallStreaming.complete(Unit)
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        firstCallCancelled.complete(Unit)
                                    }
                                }
                            } else {
                                val userTexts = request.input
                                    .filterIsInstance<ResponseItem.Message>()
                                    .filter { it.role == MessageRole.User }
                                    .flatMap { it.content }
                                    .filterIsInstance<ContentItem.InputText>()
                                    .map { it.text }
                                secondCallSawBothMessages.complete(
                                    "initial prompt" in userTexts && "urgent steer from A" in userTexts,
                                )
                                assistantFinalFlow("handled steer in same turn")
                            }
                        }
                    }
                },
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-2")

                // Subscribe to Redis TurnState transitions on Node A BEFORE submitting.
                val observedStates = CopyOnWriteArrayList<TurnState>()
                val stateWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    ctx.nodeA.turnStore.subscribeTurnState(agentId).collect { state ->
                        observedStates.add(state)
                    }
                }
                try {
                    HttpClient(CIO).use { it.submitToA15(ctx, agentId, "initial prompt") }
                    firstCallStreaming.await()
                    assertIs<TurnState.Active>(ctx.nodeA.turnStore.getTurnState(agentId))

                    // While Node B is streaming, Node A enqueues a steer -> preempts LLM call 1 in same Turn.
                    HttpClient(CIO).use { it.submitToA15(ctx, agentId, "urgent steer from A") }

                    firstCallCancelled.await()
                    assertTrue(secondCallSawBothMessages.await(), "Second LLM call must see both initial and steered user messages")
                    ctx.nodeA.turnStore.awaitIdle(agentId)
                } finally {
                    stateWatcher.cancelAndJoin()
                }

                // Verify both requests used the same lease.
                val activeStates = observedStates.filterIsInstance<TurnState.Active>()
                assertTrue(
                    activeStates.isNotEmpty(),
                    "Expected active turn state in $observedStates",
                )
                assertEquals(
                    1,
                    activeStates.map { it.leaseId }.distinct().size,
                    "Expected same lease across steer preemption in $observedStates",
                )
                assertEquals(2, callCount.get())
                assertTrue(ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands.isEmpty())
                assertEquals(0, countSteerSnapshotRows(ctx.database))

                // Verify committed PG history has both user messages and the final assistant response.
                val storage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agentId)
                val commits = storage.getFirstCommitsIn(0..storage.latestIndex(), AgentCommitType.All, limit = 100)
                val committedUserTexts = commits.mapNotNull { it.commit as? StableUserMessage }
                    .flatMap { it.content }
                    .filterIsInstance<ContentItem.InputText>()
                    .map { it.text }
                assertEquals(listOf("initial prompt", "urgent steer from A"), committedUserTexts)
                assertTrue(
                    commits.mapNotNull { it.commit as? StableAssistantMessage }
                        .flatMap { it.content }
                        .filterIsInstance<ContentItem.OutputText>()
                        .any { it.text == "handled steer in same turn" },
                )
            }
        }
    }

    test("Scenario 3: Cross-instance stop() bypass cancels active Turn on Node B and is a no-op when idle") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val entered = CompletableDeferred<Unit>()
            val cancelledOnB = CompletableDeferred<Unit>()
            val llmCalls = AtomicInteger(0)

            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                clientB = {
                    mockCloudTurnClient {
                        createResponse {
                            flow {
                                if (llmCalls.incrementAndGet() > 1) {
                                    assistantFinalFlow("Preserved Responses input").collect { emit(it) }
                                    return@flow
                                }
                                emit(
                                    ResponsesStreamEvent.OutputItemAdded(
                                        0,
                                        ResponseItem.Message(
                                            id = ResponseItemId("msg-s3"),
                                            role = MessageRole.Assistant,
                                            content = emptyList(),
                                        ),
                                    ),
                                )
                                entered.complete(Unit)
                                try {
                                    awaitCancellation()
                                } finally {
                                    cancelledOnB.complete(Unit)
                                }
                            }
                        }
                    }
                },
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-3")

                // Stop with an idle observation must not start a turn.
                assertEquals(StopResult.NoActiveLease, ctx.nodeA.services.agent.stop(agentId, AgentControlStopRequest(null)))
                delay(200)
                assertEquals(TurnState.NotActive, ctx.nodeA.turnStore.getTurnState(agentId))
                assertTrue(ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands.isEmpty())
                assertEquals(0, llmCalls.get())

                // Start a Turn on Node B via Node A submit.
                ctx.nodeA.submit(agentId, "long task")
                entered.await()
                val original = ctx.nodeA.turnStore.activeLease(agentId)
                val storage = PostgresAgentStorage(ctx.database, agentId)
                val epoch = storage.currentHead().revertClock
                // Keep the Steer behind a non-Steer head so Stop, not steer preemption,
                // cancels this request. The old lease must not consume the queued input.
                val barrier = TurnControl.Resume("stop-barrier", targetEpoch = RevertClock(epoch.value - 1))
                ctx.nodeA.turnStore.enqueueControl(agentId, barrier)
                val input = StableUserMessage(listOf(ContentItem.InputText("preserve me")))
                val queued = TurnControl.Steer("stop-queued-input", epoch, listOf(input))
                ctx.nodeA.turnStore.enqueueControl(agentId, queued)
                assertEquals(listOf(barrier, queued), ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands)

                // Node A signals the observed Node B lease without opening a local session.
                assertEquals(StopResult.Requested, ctx.nodeA.services.agent.stop(agentId, AgentControlStopRequest(original)))
                cancelledOnB.await()
                ctx.nodeA.turnStore.awaitIdle(agentId)
                assertEquals(listOf(barrier, queued), ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands)
                ctx.nodeA.services.agent.resume(agentId, TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), epoch))
                ctx.awaitWakeupFinal(agentId, "Preserved Responses input")
                ctx.nodeA.turnStore.awaitIdle(agentId)
                val history = storage.acpHistory()
                assertEquals(1, history.count { it.commit == input })
                assertTrue(storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty().isEmpty())
                assertTrue(ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands.isEmpty())
                assertEquals(2, llmCalls.get())
            }
        }
    }

    test("Scenario 4: Watchdog recovery clears a crash-leftover tool without dispatching it again") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val reply = "recovered cleanly"
            val llmCalls = AtomicInteger(0)

            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                turnLeaseTtlMs = 400L,
                turnClaimTtlMs = 2_000L,
                clientB = {
                    mockCloudTurnClient {
                        createResponse {
                            llmCalls.incrementAndGet()
                            assistantFinalFlow(reply)
                        }
                    }
                },
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-4")

                // Seed a crash-leftover non-await PendingToolCall directly in PG.
                val directStorage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agentId)
                val staleCall = PendingSpawnTerminal(
                    callId = "stale-crash-call-1",
                    arguments = SpawnTerminalArguments(cmd = "echo never-replay", name = "stale", timeout = 1),
                )
                directStorage.seedCommits(StableUserMessage(listOf(ContentItem.InputText("run tool before crash"))))
                directStorage.seedCommits(
                    UnstableSnapshot(listOf(staleCall)),
                )

                // Seed an active Turn lease that expires (simulating dead worker).
                ctx.nodeB.turnStore.startTurn(
                    agentId = agentId,
                    leaseId = TurnLeaseId("dead-worker-turn"),
                )

                // Pure-read inspectPostgresAgentSnapshot sees stale non-await pending WITHOUT opening any session.
                val preSnap = assertNotNull(inspectPostgresAgentSnapshot(ctx.database, agentId))
                assertIs<AgentState.ToolPending>(directStorage.getStateAt(preSnap.frontier.revertClock, preSnap.frontier.mainTrackIndex))
                assertEquals(WatchdogAgentPhase.ToolPending, preSnap.phase)

                // Submit/Steer must NOT auto-re-execute stale tool and MUST keep steer visible in Redis.
                ctx.nodeA.submit(agentId, "steer while crashed")
                delay(550) // Expire the abandoned lease before the explicit sweep.
                assertEquals(0, llmCalls.get(), "Submit/Steer must not auto-re-execute crash-leftover pending tools")
                val pendingSteers = ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands.filterIsInstance<TurnControl.Steer>()
                assertEquals(1, pendingSteers.size, "Steer must remain visible in Redis while parked on stale pending tool")
                assertEquals(listOf(staleCall), directStorage.getUnstableAtOrNull(directStorage.latestIndex()))

                // Watchdog marks interrupted inference without replacing the queued steer, then wakes the control worker.
                val watchdog = assertNotNull(ctx.nodeA.handle.turnWatchdog)
                val reconciled = watchdog.reconcileExpired()
                assertEquals(1, reconciled)

                // Worker on Node B clears stale pending tool, consumes queued steer, runs LLM, and finishes cleanly.
                ctx.awaitWakeupFinal(agentId, reply)
                ctx.nodeA.turnStore.awaitIdle(agentId)

                val postSnap = assertNotNull(inspectPostgresAgentSnapshot(ctx.database, agentId))
                assertTrue(directStorage.getUnstableAtOrNull(directStorage.latestIndex()).orEmpty().isEmpty())
                assertEquals(WatchdogAgentPhase.Parked, postSnap.phase)
                assertTrue(ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands.isEmpty())
                assertEquals(1, llmCalls.get())
                assertEquals(0, countSteerSnapshotRows(ctx.database))
            }
        }
    }

    test("Scenario 5: AskUser single-Agent admission commits AskUserSnapshot, enqueues Redis Steer, and drives turn") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val reply = "received ask_user answer"

            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                clientB = {
                    mockCloudTurnClient {
                        createResponse { assistantFinalFlow(reply) }
                    }
                },
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-5")

                val directStorage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agentId)
                val now = Clock.System.now()
                val created = directStorage.createAskUser(
                    questions = RequestUserInputArgs(
                        questions = listOf(
                            RequestUserInputQuestion(
                                id = "q1",
                                header = "Deploy",
                                question = "Proceed with deployment?",
                            ),
                        ),
                    ),
                    timestamp = now,
                )
                // Submit answer via single-Agent admission on nodeB: enqueues StableAskUserEvent in Redis + commits AskUserSnapshot in PG.
                ctx.nodeB.answer(
                    id = agentId,
                    askId = created.askId,
                    response = RequestUserInputResponse(
                        answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                    ),
                )

                // Consumes the steer, commits event_ask_user in PG, runs LLM, and finishes.
                ctx.awaitWakeupFinal(agentId, reply)
                ctx.nodeB.turnStore.awaitIdle(agentId)

                val askCommits = directStorage.getFirstCommitsIn(
                    0..directStorage.latestIndex(),
                    setOf(AgentCommitType.EventAskUser),
                    limit = 10,
                )
                assertEquals(1, askCommits.size)
                val askEvent = assertIs<StableAskUserEvent>(askCommits.single().commit)
                assertEquals(created.askId, askEvent.askId)
                assertEquals(listOf("yes"), askEvent.response.answers.getValue("q1").answers)
                assertEquals(0, countSteerSnapshotRows(ctx.database))
            }
        }
    }

    test("Scenario 6: PostgreSQL revert and Redis pruning fence writes and controls from the old generation") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            withDualCloudBackend(
                stack = stack,
                adminPool = adminPool(),
                enableWakeupWorkerA = false,
                enableWakeupWorkerB = false,
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-6")
                val directStorage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agentId)

                // Commit a user message at index 1 while at initial epoch.
                directStorage.seedCommits(StableUserMessage(listOf(ContentItem.InputText("turn-to-revert"))))
                val initialFrontier = directStorage.currentMainTrackFrontier()
                val initialEpoch = initialFrontier.revertClock
                val nextEpoch = RevertClock(initialEpoch.value + 1)
                assertEquals(1, initialFrontier.mainTrackIndex)

                // Enqueue a stale control at initialEpoch AND a newer-epoch control at initialEpoch + 1 in Redis.
                val staleSteer = StableUserMessage(listOf(ContentItem.InputText("stale-epoch-steer")))
                val newerSteer = StableUserMessage(listOf(ContentItem.InputText("newer-epoch-steer")))
                ctx.nodeA.turnStore.enqueueControl(
                    agentId = agentId,
                    control = TurnControl.Steer(
                        commandId = "cmd-initial-epoch",
                        targetEpoch = initialEpoch,
                        events = listOf(staleSteer),
                    ),
                )
                ctx.nodeA.turnStore.enqueueControl(
                    agentId = agentId,
                    control = TurnControl.Steer(
                        commandId = "cmd-next-epoch",
                        targetEpoch = nextEpoch,
                        events = listOf(newerSteer),
                    ),
                )

                // This fencing scenario disables both wakeup workers, so exercise the atomic
                // PostgreSQL history cut and Redis epoch-prune primitives directly.
                directStorage.revertTo(initialEpoch, initialFrontier.turnClock, commitIndex = 0)
                val pruned = ctx.nodeA.turnStore.pruneControls(agentId, oldRevertClock = initialEpoch)
                assertEquals(listOf(staleSteer), pruned.filterIsInstance<TurnControl.Steer>().flatMap { it.events })

                val postRevertFrontier = directStorage.currentMainTrackFrontier()
                assertEquals(nextEpoch, postRevertFrontier.revertClock)
                assertEquals(0, postRevertFrontier.mainTrackIndex)

                // Stale-epoch steer was pruned while newer-epoch steer survived intact in Redis.
                val remainingSteers = ctx.nodeA.turnStore.listControlsWithVersion(agentId).commands
                    .filterIsInstance<TurnControl.Steer>().flatMap { it.events }
                assertEquals(listOf(newerSteer), remainingSteers)

                // PostgreSQL rejects the former worker's write against the old generation.
                assertFailsWith<RevertClockMismatchException> {
                    directStorage.commitIfAt(
                        revertClock = initialEpoch,
                        turnClock = initialFrontier.turnClock,
                        mainTrackIndex = initialFrontier.mainTrackIndex,
                        commits = listOf(StableUserMessage(listOf(ContentItem.InputText("zombie-write")))),
                    )
                }

                // Fresh worker at the new frontier succeeds.
                val committedIndex = directStorage.seedCommits(StableUserMessage(listOf(ContentItem.InputText("fresh-next-epoch-write"))))
                assertEquals(1, committedIndex)
                assertEquals(0, countSteerSnapshotRows(ctx.database))
            }
        }
    }

    test("Scenario 7: dual-node +-30s wall clock skew with 600ms lease streams cleanly via CloudTurnStreaming and emits completion hook once") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            for (skew in listOf(30.seconds, (-30).seconds)) {
                val heartbeats = AtomicInteger(0)
                val hookEvents = CopyOnWriteArrayList<CloudNotificationHookEvent>()
                val hookDelivered = CompletableDeferred<Unit>()
                var streamingBRef: CloudTurnStreaming? = null
                val skewedClock = object : Clock {
                    override fun now(): Instant = Clock.System.now() + skew
                }
                val streamingClient = wakeupTestClient { prompt ->
                    val itemId = "msg-${UUID.randomUUID()}"
                    val msg = ResponseItem.Message(
                        id = ResponseItemId(itemId),
                        role = MessageRole.Assistant,
                        content = listOf(ContentItem.OutputText("streamed-$prompt")),
                    )
                    emit(ResponsesStreamEvent.OutputItemAdded(0, msg.copy(content = emptyList())))
                    emit(ResponsesStreamEvent.OutputTextDelta(itemId, 0L, 0L, "streamed-"))
                    delay(350)
                    emit(ResponsesStreamEvent.OutputTextDelta(itemId, 0L, 0L, prompt))
                    delay(350)
                    emit(ResponsesStreamEvent.OutputItemDone(0, msg))
                    emit(ResponsesStreamEvent.Completed(Response(id = "resp-${UUID.randomUUID()}", endTurn = true)))
                }
                withDualCloudBackend(
                    stack = stack,
                    adminPool = adminPool(),
                    clientB = { streamingClient },
                    turnLeaseTtlMs = 600L,
                    turnClaimTtlMs = 2_000L,
                    enableWakeupWorkerA = false,
                    enableWakeupWorkerB = true,
                    clockB = skewedClock,
                    onHeartbeatB = { heartbeats.incrementAndGet() },
                    onTurnHookEventB = { event ->
                        hookEvents += event
                        if (event is CloudNotificationHookEvent.TurnCompleted) hookDelivered.complete(Unit)
                    },
                    onTurnStreamingB = { streamingBRef = it },
                ) { ctx ->
                    val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-7-${skew.inWholeSeconds}")
                    ctx.nodeA.submit(agentId, "hello")
                    ctx.awaitWakeupFinal(agentId, "streamed-hello")
                    ctx.nodeA.turnStore.awaitIdle(agentId)
                    // Redis publishes idle before node B delivers its local completion hook.
                    hookDelivered.await()

                    val hbCount = heartbeats.get()
                    assertTrue(
                        hbCount in 2..10,
                        "Expected bounded ttlMs/3 heartbeats (not 10ms spin loop) for skew=$skew, got $hbCount",
                    )
                    val completed = hookEvents.filterIsInstance<CloudNotificationHookEvent.TurnCompleted>()
                    assertEquals(1, completed.size, "finishTurnIfIdle must emit StopAssistantMessage once for skew=$skew")
                    assertEquals(agentId, completed.single().agentId)
                    val streaming = assertNotNull(streamingBRef)
                    assertEquals(0, streaming.activeStreamCount())
                    assertEquals(0, streaming.pendingCompletionCount())
                }
            }
        }
    }
}
