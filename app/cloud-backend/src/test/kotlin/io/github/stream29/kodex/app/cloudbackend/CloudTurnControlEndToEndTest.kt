@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.selectAll
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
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

internal class ManagedTwoPieceStack(
    val pgHost: String,
    val pgPort: Int,
    val pgDb: String,
    val pgUser: String,
    val pgPassword: String,
    val redisUri: String,
    private val managedContainers: List<String>,
) {
    private val shutdownHook: Thread? = if (managedContainers.isNotEmpty()) {
        Thread { removeContainersQuietly(managedContainers) }.also {
            Runtime.getRuntime().addShutdownHook(it)
        }
    } else {
        null
    }

    fun stop() {
        shutdownHook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
        if (managedContainers.isNotEmpty()) {
            removeContainersQuietly(managedContainers)
        }
    }

    companion object {
        fun start(): ManagedTwoPieceStack {
            val pgPortFromEnv = System.getenv("KODEX_TEST_CLOUD_PG_PORT")?.toIntOrNull()
            val redisUriFromEnv = System.getenv("KODEX_TEST_CLOUD_REDIS_URI")
            if (pgPortFromEnv != null && !redisUriFromEnv.isNullOrBlank()) {
                return ManagedTwoPieceStack(
                    pgHost = System.getenv("KODEX_TEST_CLOUD_PG_HOST") ?: "127.0.0.1",
                    pgPort = pgPortFromEnv,
                    pgDb = System.getenv("KODEX_TEST_CLOUD_PG_DB") ?: "kodex_test",
                    pgUser = System.getenv("KODEX_TEST_CLOUD_PG_USER") ?: "postgres",
                    pgPassword = System.getenv("KODEX_TEST_CLOUD_PG_PASSWORD") ?: "postgres",
                    redisUri = redisUriFromEnv,
                    managedContainers = emptyList(),
                )
            }
            val suffix = UUID.randomUUID().toString().take(8)
            val pgContainer = "kodex-test-pg-turn-$suffix"
            val redisContainer = "kodex-test-redis-turn-$suffix"
            val allContainers = listOf(pgContainer, redisContainer)

            try {
                // 1. PostgreSQL 17
                val pgRun = execCommand(
                    "docker", "run", "-d",
                    "--name", pgContainer,
                    "-e", "POSTGRES_USER=postgres",
                    "-e", "POSTGRES_PASSWORD=postgres",
                    "-e", "POSTGRES_DB=kodex_test",
                    "-p", "127.0.0.1:0:5432",
                    "postgres:17-alpine",
                )
                check(pgRun.exitCode == 0) { "Failed to start PostgreSQL 17 container: ${pgRun.output}" }

                // 2. Redis 7 with AOF enabled + noeviction
                val redisRun = execCommand(
                    "docker", "run", "-d",
                    "--name", redisContainer,
                    "-p", "127.0.0.1:0:6379",
                    "redis:7-alpine",
                    "redis-server", "--appendonly", "yes", "--maxmemory-policy", "noeviction",
                )
                check(redisRun.exitCode == 0) { "Failed to start Redis 7 container: ${redisRun.output}" }

                val pgPort = mappedHostPort(pgContainer, "5432/tcp")
                val redisPort = mappedHostPort(redisContainer, "6379/tcp")

                waitUntilReady("PostgreSQL 17", maxAttempts = 60, sleepMs = 250L) {
                    val res = execCommand(
                        "docker", "exec", pgContainer,
                        "psql", "-h", "127.0.0.1", "-U", "postgres", "-d", "kodex_test", "-c", "SELECT 1",
                    )
                    res.exitCode == 0
                }
                waitUntilReady("Redis 7 (AOF)", maxAttempts = 60, sleepMs = 150L) {
                    val ping = execCommand("docker", "exec", redisContainer, "redis-cli", "ping")
                    if (ping.exitCode != 0 || ping.output.trim() != "PONG") return@waitUntilReady false
                    val aof = execCommand("docker", "exec", redisContainer, "redis-cli", "config", "get", "appendonly")
                    aof.exitCode == 0 && aof.output.lines().any { it.trim().equals("yes", ignoreCase = true) }
                }

                return ManagedTwoPieceStack(
                    pgHost = "127.0.0.1",
                    pgPort = pgPort,
                    pgDb = "kodex_test",
                    pgUser = "postgres",
                    pgPassword = "postgres",
                    redisUri = "redis://127.0.0.1:$redisPort",
                    managedContainers = allContainers,
                )
            } catch (e: Throwable) {
                removeContainersQuietly(allContainers)
                throw e
            }
        }

        private fun mappedHostPort(container: String, containerPort: String): Int {
            val res = execCommand("docker", "port", container, containerPort)
            check(res.exitCode == 0) { "Failed to inspect port $containerPort for $container: ${res.output}" }
            return res.output.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.substringAfterLast(':')
                ?.toIntOrNull()
                ?: error("Unexpected docker port output for $container: ${res.output}")
        }

        private fun waitUntilReady(label: String, maxAttempts: Int, sleepMs: Long, check: () -> Boolean) {
            repeat(maxAttempts) {
                if (check()) return
                Thread.sleep(sleepMs)
            }
            error("$label container did not become ready within ${maxAttempts * sleepMs}ms")
        }

        private fun removeContainersQuietly(names: List<String>) {
            for (name in names) {
                runCatching { execCommand("docker", "rm", "-f", "-v", name) }
            }
        }

        private data class CmdOutput(val exitCode: Int, val output: String)

        private fun execCommand(vararg cmd: String): CmdOutput {
            val process = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(30, TimeUnit.SECONDS)) {
                "Command timed out: ${cmd.joinToString(" ")}"
            }
            return CmdOutput(process.exitValue(), output)
        }
    }
}

private object TurnTestLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused")
}

internal data class CloudNodeContext(
    val services: BackendServices,
    val handle: CloudBackendHandle,
    val turnStore: TurnStore,
)

internal data class DualCloudContext(
    val database: PostgresDatabase,
    val nodeA: CloudNodeContext,
    val nodeB: CloudNodeContext,
    val operatorToken: String,
    val turnPrefix: String,
)

internal suspend fun withDualCloudBackend(
    stack: ManagedTwoPieceStack,
    clientA: () -> OpenAiClient = {
        mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } }
    },
    clientB: () -> OpenAiClient = {
        mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } }
    },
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
    decorateWakeupSourceB: (TurnWakeupSource) -> TurnWakeupSource = { it },
    beforeDrainSessionsB: suspend () -> Unit = {},
    block: suspend CoroutineScope.(DualCloudContext) -> Unit,
) {
    val tempRoot = Files.createTempDirectory("kodex-turn-505-").toFile()
    val schemaName = "turn_505_${Random.nextLong().toULong().toString(16)}"
    val turnPrefix = "kodex:turn:505:${UUID.randomUUID()}"
    val wakeupStreamKey = "$turnPrefix:wakeups"

    val adminConfig = PostgresConfig(
        host = stack.pgHost,
        port = stack.pgPort,
        database = stack.pgDb,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
    )
    val creds = PostgresCredentials(stack.pgUser, stack.pgPassword)
    PostgresDatabase.open(adminConfig, creds).use { adminDb ->
        adminDb.transaction { exec("""CREATE SCHEMA "$schemaName"""") }
    }

    try {
        PostgresDatabase.open(adminConfig.copy(schema = schemaName), creds).use { database ->
            ensureKodexCloudPostgresSchema(database)
            val tokenStore = PostgresDeviceTokenStore(database)
            val providerRepository = PostgresProviderRepository(database)
            val provider = assertIs<ProviderMutationResult.Success>(providerRepository.upsertCodexApi(
                UpsertCodexApiProviderRequest(
                    label = "Fixture Responses",
                    baseUrl = "https://responses.fixture.invalid",
                    apiKey = "fixture-only",
                ),
                Clock.System.now(),
            )).record
            val redisCfg = RedisConnectionConfig(uri = stack.redisUri)

            SharedRedisClient.open(redisCfg).use { redisA ->
                SharedRedisClient.open(redisCfg).use { redisB ->
                    RedisTurnStore(
                        client = redisA,
                        keyPrefix = turnPrefix,
                        wakeupStreamKey = wakeupStreamKey,
                        leaseTtlMs = turnLeaseTtlMs,
                        claimTtlMs = turnClaimTtlMs,
                    ).use { turnStoreA ->
                        RedisTurnStore(
                            client = redisB,
                            keyPrefix = turnPrefix,
                            wakeupStreamKey = wakeupStreamKey,
                            leaseTtlMs = turnLeaseTtlMs,
                            claimTtlMs = turnClaimTtlMs,
                        ).use { turnStoreB ->
                            val runtimeTurnStoreB = object : TurnStore by turnStoreB {
                                override suspend fun startTurn(agentId: AgentId, turnId: String): TurnLease {
                                    beforeStartTurnB?.invoke(agentId)
                                    return turnStoreB.startTurn(agentId, turnId)
                                }

                                override suspend fun releaseIfIdle(
                                    agentId: AgentId,
                                    leaseId: io.github.stream29.kodex.agentturn.contract.TurnLeaseId,
                                ): io.github.stream29.kodex.agentturn.contract.TurnReleaseResult {
                                    beforeAcpRelease?.invoke(agentId, leaseId.value)
                                    return turnStoreB.releaseIfIdle(agentId, leaseId)
                                }
                            }
                            RedisTurnWakeups(sharedClient = redisA, streamKey = wakeupStreamKey).use { wakeupsA ->
                                RedisTurnWakeups(sharedClient = redisB, streamKey = wakeupStreamKey).use { wakeupsB ->
                                    val oauthA = CloudOAuthCallbackHub()
                                    val oauthB = CloudOAuthCallbackHub()
                                    val bridgeA = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher)
                                    val bridgeB = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher)
                                    withBackendServicesWithPersistence(
                                        home = Path(File(tempRoot, "home-a").absolutePath),
                                        codexHome = Path(File(tempRoot, "codex-a").absolutePath),
                                        agentsHome = Path(File(tempRoot, "agents-a").absolutePath),
                                        defaults = defaultBackendSettings().copy(
                                            sessionTitle = SessionTitleSettings(enabled = false),
                                            newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(provider.id, OpenAiModelId("test-model"))),
                                        ),
                                        createLoginClient = { TurnTestLoginClient },
                                        createClient = { clientA() },
                                        providerRepository = providerRepository,
                                        turnStore = turnStoreA,
                                        openOAuthListener = { scope, target, candidates ->
                                            oauthA.openListener(scope, target, candidates)
                                        },
                                        createPersistence = { owner, deps, admission ->
                                            createPostgresBackendPersistence(
                                                owner = owner,
                                                database = database,
                                                dependencies = deps,
                                                checkAdmission = admission,
                                                environmentBridge = bridgeA,
                                            )
                                        },
                                    ) { servicesA ->
                                        withBackendServicesWithPersistence(
                                            home = Path(File(tempRoot, "home-b").absolutePath),
                                            codexHome = Path(File(tempRoot, "codex-b").absolutePath),
                                            agentsHome = Path(File(tempRoot, "agents-b").absolutePath),
                                            defaults = defaultBackendSettings().copy(
                                                sessionTitle = SessionTitleSettings(enabled = false),
                                                newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(provider.id, OpenAiModelId("test-model"))),
                                            ),
                                            createLoginClient = { TurnTestLoginClient },
                                            createClient = { clientB() },
                                            providerRepository = providerRepository,
                                            turnStore = runtimeTurnStoreB,
                                            openOAuthListener = { scope, target, candidates ->
                                                oauthB.openListener(scope, target, candidates)
                                            },
                                            createPersistence = { owner, deps, admission ->
                                                createPostgresBackendPersistence(
                                                    owner = owner,
                                                    database = database,
                                                    dependencies = deps,
                                                    checkAdmission = admission,
                                                    environmentBridge = bridgeB,
                                                )
                                            },
                                        ) { servicesB ->
                                            val cfgA = CloudBackendServerConfig(
                                                host = "127.0.0.1",
                                                port = 0,
                                                insecureHttp = true,
                                                turnKeyPrefix = turnPrefix,
                                                turnLeaseTtlMs = turnLeaseTtlMs,
                                                turnClaimTtlMs = turnClaimTtlMs,
                                            )
                                            val cfgB = CloudBackendServerConfig(
                                                host = "127.0.0.1",
                                                port = 0,
                                                insecureHttp = true,
                                                turnKeyPrefix = turnPrefix,
                                                turnLeaseTtlMs = turnLeaseTtlMs,
                                                turnClaimTtlMs = turnClaimTtlMs,
                                                turnWakeupPrefetch = turnWakeupPrefetchB,
                                            )
                                            withCloudBackendServer(
                                                config = cfgA,
                                                database = database,
                                                tokenStore = tokenStore,
                                                services = servicesA,
                                                oauthCallbackHub = oauthA,
                                                environmentBridge = bridgeA,
                                                checkRedisReady = { true },
                                                turnStore = turnStoreA,
                                                turnWakeupSource = wakeupsA.asTurnWakeupSource(),
                                                enableTurnWakeupWorker = enableWakeupWorkerA,
                                                enableTurnWatchdog = enableWatchdogA,
                                                sharedRedis = redisA,
                                            ) { handleA ->
                                                withCloudBackendServer(
                                                    config = cfgB,
                                                    database = database,
                                                    tokenStore = tokenStore,
                                                    services = servicesB,
                                                    oauthCallbackHub = oauthB,
                                                    environmentBridge = bridgeB,
                                                    checkRedisReady = { true },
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
                                                        nodeB = CloudNodeContext(servicesB, handleB, turnStoreB),
                                                        operatorToken = tokenStore.createToken("turn-control-operator").plaintextToken,
                                                        turnPrefix = turnPrefix,
                                                    )
                                                    withTrackOneCloudTestDaemon("http://127.0.0.1:${handleA.boundPort}", handleA, TurnControlDaemonId, daemonToken) {
                                                        if (acpPeer != null) {
                                                            acpPeer.connected(handleB, TurnControlDaemonId, daemonToken) { block(context) }
                                                        } else {
                                                            withTrackOneCloudTestDaemon("http://127.0.0.1:${handleB.boundPort}", handleB, TurnControlDaemonId, daemonToken) {
                                                                block(context)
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
                }
            }
        }
    } finally {
        runCatching {
            PostgresDatabase.open(adminConfig, creds).use { adminDb ->
                adminDb.transaction { exec("""DROP SCHEMA IF EXISTS "$schemaName" CASCADE""") }
            }
        }
        runCatching { tempRoot.deleteRecursively() }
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
        model = OpenAiModelId("test-model"),
    ))
    val repoA = ctx.nodeA.services.sessionRepository
    val workspace = AgentCwd(TurnControlDaemonId.value, cwd)
    val agentId = repoA.create(workspace, boundRunner.providerConfig)
    val session = repoA.open(agentId)
    session.runtime.modify { storage ->
        storage.initialize(
            KodexAgentSettings(
                cwd = workspace,
                runner = boundRunner,
            ),
        )
        continuation?.invoke(workspace)?.let { cursor ->
            storage.commit(StableContinuation(cursor, storage.currentFrontier().epoch))
        }
    }
    repoA.closeSession(agentId)
    assertNull(repoA.openSessions.value[agentId], "Node A must not retain a local openSession")
    assertNull(ctx.nodeB.services.sessionRepository.openSessions.value[agentId], "Node B must not retain a local openSession")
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
        continuation = { cwd -> ContinuationCursor.Acp(config.clientConfigId, cwd, "external-acp") },
    )
}

internal suspend fun HttpClient.submitToA15(ctx: DualCloudContext, id: AgentId, text: String) {
    postAgentCommand(ctx, id, "messages", """{"content":[{"type":"input_text","text":"$text"}]}""")
}

private suspend fun HttpClient.postAgentCommand(ctx: DualCloudContext, id: AgentId, path: String, body: String? = null) {
    val response = post("http://127.0.0.1:${ctx.nodeA.handle.boundPort}/api/agents/${id.value}/$path") {
        bearerAuth(ctx.operatorToken)
        header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
        if (body != null) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }
    assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
}

internal suspend fun ControlledAcpPeer.nextPrompt(vararg text: String): ControlledAcpPeer.Request =
    withTimeout(8.seconds) { requests.receive() }.also {
        assertEquals("session/prompt", it.method)
        assertEquals(text.toList(), it.texts)
    }

private suspend fun ControlledAcpPeer.nextCancel(a: ControlledAcpPeer.Request) {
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
    val stackFixture = testFixture { ManagedTwoPieceStack.start() } closeWith { stop() }

    test("A15 cancels the in-flight ACP prompt before handoff on the same bridge and lease") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    val oldTurn = assertNotNull(ctx.nodeB.turnStore.getTurnState(id))
                    val oldHistoryTurn = storage.getSettingsAt(storage.latestIndex()).turnId
                    peer.update(a, Json.parseToJsonElement("""{"sessionUpdate":"tool_call","toolCallId":"old-tool","title":"Working","status":"pending"}""").jsonObject)
                    peer.message(a, "A partial answer")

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
                    assertEquals(oldTurn, ctx.nodeB.turnStore.getTurnState(id))

                    peer.finish(a, "cancelled")
                    val b = peer.nextPrompt("B", "C")
                    assertEquals(a.bridgeId, b.bridgeId)
                    assertEquals(a.sessionId, b.sessionId)
                    assertEquals(oldTurn.turnId, assertNotNull(ctx.nodeB.turnStore.getTurnState(id)).turnId)
                    assertEquals(oldHistoryTurn, storage.getSettingsAt(storage.latestIndex()).turnId)
                    val history = storage.acpHistory()
                    assertTrue(history.none { it.commit is StableTurnAborted })
                    val nextInput = history.filter { it.commit is StableUserMessage }.drop(1).first()
                    assertTrue(history.any { (it.commit as? StableAcpToolCall)?.status == "failed" && it.index < nextInput.index })
                    assertTrue(storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty().isEmpty())
                    assertTrue(history.any { (it.commit as? StableAssistantMessage)?.content == listOf(ContentItem.OutputText("A partial answer")) })
                    assertTrue(ctx.nodeB.services.sessionRepository.openSessions.value.getValue(id).runtime.state.value
                        is io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue.RequestResponse.Started)
                    peer.finish(b)
                    ctx.nodeA.services.runtime.getRunningTurnFlow(id).first { !it }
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
            withDualCloudBackend(stackFixture(), acpPeer = peer, beforeAcpRelease = { _, turnId ->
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
                        assertEquals(oldTurn, ctx.nodeB.turnStore.getTurnState(id)?.turnId)
                        http.submitToA15(ctx, id, "B")
                        peer.expectNoRequest()
                        release.complete(Unit)
                        val b = peer.nextPrompt("B")
                        assertEquals(a.bridgeId, b.bridgeId)
                        assertEquals(oldTurn, ctx.nodeB.turnStore.getTurnState(id)?.turnId)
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

    test("explicit A34 Stop reuses the pending ACP cancel and preserves queued input") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    http.submitToA15(ctx, id, "B")
                    peer.nextCancel(a)
                    http.postAgentCommand(ctx, id, "turn/stop")
                    val next = peer.nextPrompt("B")
                    assertNotEquals(a.bridgeId, next.bridgeId, "The old Bridge still has no reply to A")
                    assertEquals(a.sessionId, next.sessionId)
                    val aborted = PostgresAgentStorage(ctx.database, id).acpHistory().map { it.commit }
                        .filterIsInstance<StableTurnAborted>().single()
                    assertEquals(io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason.Cancelled, aborted.reason)
                    peer.finish(next)
                }
            }
        }
    }

    test("a stale head does not preempt; schedule, subagent, terminal and answer Steers each preempt ACP") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    val epoch = storage.currentFrontier().epoch
                    ctx.nodeA.turnStore.enqueueControl(id, TurnControl.Steer(
                        "stale", epoch - 1, listOf(StableUserMessage(listOf(ContentItem.InputText("stale")))),
                    ))
                    peer.expectNoRequest()
                    peer.message(a, "Completed A")
                    peer.finish(a)
                    ctx.nodeA.services.runtime.getRunningTurnFlow(id).first { !it }
                    http.submitToA15(ctx, id, "B")
                    val b = peer.nextPrompt("B")
                    ctx.nodeA.turnStore.enqueueScheduleTriggerIfNotRecorded(id, "schedule", TurnControl.Steer(
                        "schedule", epoch, listOf(StableScheduleEvent(7, "Scheduled work")),
                    ))
                    peer.nextCancel(b)
                    peer.finish(b, "cancelled")
                    val scheduled = peer.nextPrompt("[Scheduled event #7]\nScheduled work")

                    val repository = ctx.nodeB.services.sessionRepository as
                        io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
                    val child = repository.createChild(
                        id, storage.getSettingsAt(storage.latestIndex()).cwd, AgentProviderConfig.Acp("controlled-acp"),
                    ).agentId
                    val childSession = assertNotNull(ctx.nodeB.services.sessionRepository.openAgent(child))
                    childSession.runtime.modify { it.initialize(storage.getSettingsAt(storage.latestIndex())) }
                    ctx.nodeB.services.runtime.completeAgent(child)
                    peer.nextCancel(scheduled)
                    peer.finish(scheduled, "cancelled")
                    val completed = peer.nextPrompt("[${StableSubagentCompletedEvent(child).notice}]")

                    val exit = StableTerminalExitedEvent(17, "worker", "exit 7", 7)
                    val exitCommand = TurnControl.Steer("terminal-fixture", epoch, listOf(exit))
                    ctx.nodeA.services.runtime.submitControl(id, exitCommand)
                    peer.nextCancel(completed)
                    peer.finish(completed, "cancelled")
                    val terminal = peer.nextPrompt("[Terminal #17 (worker) exited with code 7]")
                    assertIs<ControlResult.Applied>(storage.getControlResult(exitCommand.commandId))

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
                    ctx.nodeB.services.runtime.submitAskUserAnswer(id, ask.askId, RequestUserInputResponse(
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
                    assertEquals(listOf(StableSubagentCompletedEvent(child)), commits.filterIsInstance<StableSubagentCompletedEvent>())
                    assertEquals(listOf(exit), commits.filterIsInstance<StableTerminalExitedEvent>())
                    assertEquals(ask.askId, commits.filterIsInstance<StableAskUserEvent>().single().askId)
                    assertTrue(commits.none { it is StableTurnAborted })
                    peer.message(next, "Handled queued events")
                    peer.finish(next)
                    ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }
                    peer.expectNoRequest()
                }
            }
        }
    }

    test("an unanswered ask and native ask create --wait do not shield ACP from steer") {
        val executable = System.getenv("KODEX_TEST_CLOUD_CLI")
            ?: java.nio.file.Path.of(
                System.getProperty("user.dir"), "../../app/cli/build/bin/macosArm64/debugExecutable/kodex-cli.kexe",
            ).normalize().toString()
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "Before asks")
                    val first = peer.nextPrompt("Before asks")
                    peer.update(first, Json.parseToJsonElement("""
                        {"sessionUpdate":"tool_call","toolCallId":"native-ask","name":"ask_question","status":"pending",
                         "args":{"questions":[{"id":"native","question":"Is it ready?"}]}}
                    """).jsonObject)
                    val waiter = ProcessBuilder(executable, "ask", "create", "--agent", id.value.toString(), "--stdin", "--wait")
                        .redirectErrorStream(true)
                        .apply {
                            environment()["KODEX_BACKEND_URL"] = "http://127.0.0.1:${ctx.nodeB.handle.boundPort}"
                            environment()["KODEX_BACKEND_TOKEN"] = ctx.operatorToken
                        }.start()
                    try {
                        waiter.outputStream.bufferedWriter().use {
                            it.write("""{"questions":[{"id":"cli","header":"Fixture","question":"Pick a value"}]}""")
                        }
                        val asks = withTimeout(10.seconds) {
                            var entries = storage.getAskUsersAt(storage.latestIndex())
                            while (entries.size < 2 && waiter.isAlive) {
                                delay(20)
                                entries = storage.getAskUsersAt(storage.latestIndex())
                            }
                            assertEquals(2, entries.size, if (waiter.isAlive) null else waiter.inputStream.bufferedReader().readText())
                            entries
                        }
                        assertTrue(asks.all { it.answer == null })
                        val cliAsk = asks.single { it.deliveryMode == AskUserDeliveryMode.SynchronousCli }
                        http.submitToA15(ctx, id, "Steer during both asks")
                        peer.nextCancel(first)
                        peer.finish(first, "cancelled")
                        val next = peer.nextPrompt("Steer during both asks")
                        assertEquals(first.bridgeId, next.bridgeId)
                        assertEquals(first.sessionId, next.sessionId)
                        assertTrue(waiter.isAlive)
                        val answer = RequestUserInputResponse(mapOf("cli" to RequestUserInputAnswer(listOf("blue"))))
                        ctx.nodeB.services.runtime.submitAskUserAnswer(id, cliAsk.askId, answer)
                        withContext(Dispatchers.IO) {
                            assertTrue(waiter.waitFor(8, TimeUnit.SECONDS), "CLI did not receive the answer")
                            val output = waiter.inputStream.bufferedReader().readText()
                            assertEquals(0, waiter.exitValue(), output)
                            assertEquals(answer, Json.decodeFromString<RequestUserInputResponse>(output))
                        }
                        peer.expectNoRequest()
                        peer.message(next, "Finished with an unanswered native ask")
                        peer.finish(next)
                        ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }
                        assertTrue(storage.acpHistory().none { it.commit is StableTurnAborted })
                    } finally {
                        if (waiter.isAlive) waiter.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
                    }
                }
            }
        }
    }

    test("bridge exit during steer preserves the pending input for recovery") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stackFixture(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "A")
                    val a = peer.nextPrompt("A")
                    peer.message(a, "Partial before disconnect")
                    http.submitToA15(ctx, id, "B")
                    peer.nextCancel(a)
                    val oldTurn = assertNotNull(ctx.nodeB.turnStore.getTurnState(id)).turnId
                    peer.disconnect(a)
                    ctx.nodeA.turnStore.subscribeTurnState(id).first { it?.turnId != oldTurn }
                    if (ctx.nodeB.turnStore.getTurnState(id) == null) {
                        // The background watchdog can claim this entry before this explicit sweep.
                        assertNotNull(ctx.nodeB.handle.turnWatchdog).reconcileExpired()
                    }
                    val b = peer.nextPrompt("B")
                    assertNotEquals(a.bridgeId, b.bridgeId)
                    assertEquals(a.sessionId, b.sessionId)
                    assertNotEquals(oldTurn, ctx.nodeB.turnStore.getTurnState(id)?.turnId)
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

private fun assistantFinalFlow(text: String) = flow {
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
    mockOpenAiClient {
        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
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

private suspend fun DualCloudContext.awaitWakeupPendingCount(stack: ManagedTwoPieceStack, expected: Long) {
    SharedRedisClient.open(RedisConnectionConfig(uri = stack.redisUri)).use { redis ->
        redis.connectStrings().use { connection ->
            val commands = connection.async()
            withTimeout(5.seconds) {
                while (commands.xpending("$turnPrefix:wakeups", RedisTurnWakeups.DEFAULT_CONSUMER_GROUP)
                        .awaitRedisCancellable().count != expected
                ) delay(20)
            }
        }
    }
}

val cloudTurnControlEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stackFixture = testFixture {
        ManagedTwoPieceStack.start()
    } closeWith {
        stop()
    }

    test("completed child wakeup discards Redis controls without opening a session or revoking a live lease") {
        withDualCloudBackend(stackFixture()) { ctx ->
            val root = createInitializedUnopenedRootAgent(ctx)
            val repo = ctx.nodeA.services.sessionRepository as
                io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
            val settings = PostgresAgentStorage(ctx.database, root).getSettingsAt(0)
            val parent = repo.createChild(root, settings.cwd, settings.runner.providerConfig).agentId
            val grandchild = repo.createChild(parent, settings.cwd, settings.runner.providerConfig).agentId
            assertEquals(root, repo.markChildCompleted(parent))
            assertTrue(assertNotNull(inspectPostgresAgentSnapshot(ctx.database, parent)).isCompletedChild)
            assertFalse(assertNotNull(inspectPostgresAgentSnapshot(ctx.database, root)).isCompletedChild)

            val session = assertNotNull(repo.openAgent(grandchild))
            session.runtime.modify { it.initialize(settings) }
            ctx.nodeA.services.runtime.completeAgent(grandchild)
            assertTrue(assertNotNull(repo.getAgentRecord(grandchild)).completed)

            val turns = ctx.nodeA.turnStore
            assertTrue(turns.listControls(parent).isEmpty())
            val prefix = ctx.turnPrefix
            val controlsKey = "$prefix:{${parent.value}}:controls"
            val watchdogKey = "$prefix:watchdog:active_turns"
            val member = parent.value.toString()
            SharedRedisClient.open(RedisConnectionConfig(uri = stackFixture().redisUri)).use { redis ->
                redis.connectStrings().use { connection ->
                    val raw = connection.async()
                    assertEquals(0L, raw.exists(controlsKey).awaitRedisCancellable())
                    assertNull(raw.zscore(watchdogKey, member).awaitRedisCancellable())
                    val dirty = TurnControl.Steer(
                        "late-completion", null, listOf(StableSubagentCompletedEvent(grandchild)),
                    )
                    raw.rpush(controlsKey, TurnControlJson.encodeToString(TurnControl.serializer(), dirty))
                        .awaitRedisCancellable()
                    raw.zadd(watchdogKey, 0.0, member).awaitRedisCancellable()
                    val wakeups = raw.xlen("$prefix:wakeups").awaitRedisCancellable()
                    val watchdog = assertNotNull(ctx.nodeB.handle.turnWatchdog)
                    assertEquals(1, watchdog.reconcileExpired())
                    assertEquals(0L, raw.exists(controlsKey).awaitRedisCancellable())
                    assertNull(raw.zscore(watchdogKey, member).awaitRedisCancellable())
                    assertNull(raw.hget("$prefix:watchdog:claims", member).awaitRedisCancellable())
                    assertEquals(wakeups, raw.xlen("$prefix:wakeups").awaitRedisCancellable())
                    assertEquals(0, watchdog.reconcileExpired())
                }
            }
            val leaseId = "completed-child-test"
            turns.startTurn(parent, leaseId)
            val oldControl = TurnControl.Resume("legacy-recovery", targetEpoch = null)
            turns.enqueueControl(parent, oldControl)
            handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
            assertEquals(leaseId, turns.getTurnState(parent)?.turnId)
            assertEquals(oldControl, turns.listControls(parent).single().control)

            turns.finishTurnAndWake(parent, leaseId)
            handleCloudTurnWakeup(parent, turns, repo, turnScope = this)
            assertTrue(turns.listControls(parent).isEmpty())
            assertNull(turns.getTurnState(parent))
            assertNull(repo.openSessions.value[parent])
            assertNull(ctx.nodeB.services.sessionRepository.openSessions.value[parent])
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
                val submitter = ctx.nodeA.services.runtime
                for ((prompt, agent) in agents) submitter.submit(agent, listOf(ContentItem.InputText(prompt)))
                withTimeout(15.seconds) { started.values.forEach { it.await() } }
                val leases = agents.mapValues { (_, agent) -> assertNotNull(ctx.nodeA.turnStore.getTurnState(agent)).turnId }

                submitter.submit(fifth, listOf(ContentItem.InputText("fifth")))
                ctx.awaitWakeupFinal(fifth, "final for fifth")
                ctx.awaitWakeupPendingCount(stack, expected = 0)
                for ((prompt, agent) in agents) {
                    assertEquals(leases.getValue(prompt), ctx.nodeA.turnStore.getTurnState(agent)?.turnId)
                }

                val stoppedAgent = agents.getValue("long-1")
                val failedAgent = agents.getValue("long-2")
                submitter.cancelRunningTurn(stoppedAgent)
                failProvider.complete(Unit)
                withTimeout(15.seconds) {
                    stopped.await()
                    submitter.getRunningTurnFlow(stoppedAgent).first { !it }
                    submitter.getRunningTurnFlow(failedAgent).first { !it }
                }
                assertTrue(PostgresAgentStorage(ctx.database, stoppedAgent).acpHistory().any {
                    it.commit is StableTurnAborted
                })

                submitter.submit(after, listOf(ContentItem.InputText("after")))
                ctx.awaitWakeupFinal(after, "final for after")
                for (prompt in listOf("long-3", "long-4")) {
                    assertEquals(leases.getValue(prompt), ctx.nodeA.turnStore.getTurnState(agents.getValue(prompt))?.turnId)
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
                ctx.nodeA.services.runtime.submit(agent, listOf(ContentItem.InputText("retry via reclaim")))
                assertFalse(withTimeout(10.seconds) { firstDisposition.await() })
                assertNull(ctx.nodeA.turnStore.getTurnState(agent))
                assertTrue(ctx.nodeA.turnStore.hasPendingControls(agent))
                ctx.awaitWakeupPendingCount(stack, expected = 1)
                failStart.set(false)
                ctx.awaitWakeupFinal(agent, "reclaimed", timeout = 25.seconds)
                ctx.awaitWakeupPendingCount(stack, expected = 0)
            }
        }
    }

    test("G: server cancellation joins the consumer and handed-off turn before draining sessions") {
        withTimeout(60.seconds) {
            val providerEntered = CompletableDeferred<Unit>()
            val consumerStopped = CompletableDeferred<Unit>()
            val turnCleanupEntered = CompletableDeferred<Boolean>()
            val finishTurnCleanup = CompletableDeferred<Unit>()
            val turnJob = CompletableDeferred<Job>()
            val sessionDrainStarted = CompletableDeferred<Boolean>()
            val server = launch {
                withDualCloudBackend(
                    stack = stackFixture(),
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
                        sessionDrainStarted.complete(turnJob.isCompleted && turnJob.await().isCompleted)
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
                                }
                            }
                        }
                    },
                ) { ctx ->
                    val agent = createInitializedUnopenedRootAgent(ctx, cwd = "/g-shutdown")
                    ctx.nodeA.services.runtime.submit(agent, listOf(ContentItem.InputText("shutdown")))
                    providerEntered.await()
                    val session = assertNotNull(ctx.nodeB.services.sessionRepository.openSessions.value[agent])
                    turnJob.complete(assertNotNull(session.runtime.runningTurn.value))
                    awaitCancellation()
                }
            }
            try {
                withTimeout(15.seconds) { turnJob.await() }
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
                clientB = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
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
                ctx.nodeA.services.runtime.submit(agentId, listOf(ContentItem.InputText("hello from A")))
                assertNull(ctx.nodeA.services.sessionRepository.openSessions.value[agentId])
                assertEquals(0, countSteerSnapshotRows(ctx.database))

                // RabbitMQ kodex.turn.wakeups wakes Instance B.
                entered.await()
                assertEquals(1, llmCallsB.get())

                // Instance A observes runningTurn, runningGroups, entry.running, and drained pendingSteer via Redis without local openSession.
                assertNull(ctx.nodeA.services.sessionRepository.openSessions.value[agentId])
                assertTrue(ctx.nodeA.services.runtime.getRunningTurn(agentId))
                assertTrue(ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { it })
                assertTrue(ctx.nodeA.services.sessionRepository.getEntry(agentId).running)
                assertTrue(ctx.nodeA.services.sessionRepository.listEntries().single { it.rootAgentId == agentId }.running)
                assertTrue(ctx.nodeA.services.global.listSessionGroups().single { it.cwd.path == "/scenario-1" }.hasRunning)
                assertNotNull(ctx.nodeA.turnStore.getTurnState(agentId))
                assertEquals(emptyList(), ctx.nodeA.services.runtime.getPendingSteer(agentId))

                // Cross-instance delete() check: seed an active Turn lease on a child subagent and verify Node A refuses deletion.
                val childId = withContext(Dispatchers.IO) {
                    ctx.database.transaction {
                        val nextId = AgentsTable.insertReturning(listOf(AgentsTable.agentId)) {
                            it[rootAgentId] = agentId.value
                            it[parentAgentId] = agentId.value
                            it[cwdEnvironment] = TurnControlDaemonId.value
                            it[cwdPath] = "/scenario-1"
                            it[providerConfig] = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))
                        }.single()[AgentsTable.agentId]
                        AgentId(nextId)
                    }
                }
                ctx.nodeB.turnStore.startTurn(childId, "child-turn-b")
                try {
                    assertFailsWith<RunningSubagentsPreventDeletion> {
                        ctx.nodeA.services.sessionRepository.delete(agentId)
                    }
                } finally {
                    ctx.nodeB.turnStore.finishTurn(childId, "child-turn-b", force = true)
                }

                // Release Instance B's LLM response and verify idle transition propagates to Node A.
                release.complete(Unit)
                ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }
                assertFalse(ctx.nodeA.services.runtime.getRunningTurn(agentId))
                assertFalse(ctx.nodeA.services.global.listSessionGroups().single { it.cwd.path == "/scenario-1" }.hasRunning)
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
                clientB = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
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

                // Subscribe to Redis TurnLeaseState transitions on Node A BEFORE submitting.
                val observedStates = CopyOnWriteArrayList<TurnLeaseState?>()
                val stateWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    ctx.nodeA.turnStore.subscribeTurnState(agentId).collect { state ->
                        observedStates.add(state)
                    }
                }
                try {
                    HttpClient(CIO).use { it.submitToA15(ctx, agentId, "initial prompt") }
                    firstCallStreaming.await()
                    assertNotNull(ctx.nodeA.turnStore.getTurnState(agentId))

                    // While Node B is streaming, Node A enqueues a steer -> preempts LLM call 1 in same Turn.
                    HttpClient(CIO).use { it.submitToA15(ctx, agentId, "urgent steer from A") }

                    firstCallCancelled.await()
                    assertTrue(secondCallSawBothMessages.await(), "Second LLM call must see both initial and steered user messages")
                    ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }
                } finally {
                    stateWatcher.cancelAndJoin()
                }

                // Verify Turn stayed active with a single turnId across both LLM calls.
                val activeStates = observedStates.dropWhile { it == null }
                    .takeWhile { it != null }
                assertTrue(
                    activeStates.isNotEmpty(),
                    "Expected active TurnLeaseState in $observedStates",
                )
                assertEquals(
                    1,
                    activeStates.map { it!!.turnId }.distinct().size,
                    "Expected same turnId across steer preemption in $observedStates",
                )
                assertEquals(2, callCount.get())
                assertEquals(emptyList(), ctx.nodeA.services.runtime.getPendingSteer(agentId))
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
                clientB = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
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

                // Calling cancelRunningTurn() when idle is a no-op and starts ZERO Turns.
                ctx.nodeA.services.runtime.cancelRunningTurn(agentId)
                delay(200)
                assertNull(ctx.nodeA.turnStore.getTurnState(agentId))
                assertTrue(ctx.nodeA.turnStore.listControls(agentId).isEmpty())
                assertEquals(0, llmCalls.get())

                // Start a Turn on Node B via Node A submit.
                ctx.nodeA.services.runtime.submit(agentId, listOf(ContentItem.InputText("long task")))
                entered.await()
                assertTrue(ctx.nodeA.services.runtime.getRunningTurn(agentId))
                val original = assertNotNull(ctx.nodeA.turnStore.getTurnState(agentId))
                val storage = PostgresAgentStorage(ctx.database, agentId)
                val epoch = storage.currentFrontier().epoch
                // Keep the Steer behind a non-Steer head so Stop, not steer preemption,
                // cancels this request. The old lease must not consume the queued input.
                val barrier = TurnControl.Resume("stop-barrier", targetEpoch = epoch - 1)
                ctx.nodeA.turnStore.enqueueControl(agentId, barrier)
                val input = StableUserMessage(listOf(ContentItem.InputText("preserve me")))
                val queued = TurnControl.Steer("stop-queued-input", epoch, listOf(input))
                ctx.nodeA.turnStore.enqueueControl(agentId, queued)
                assertEquals(listOf(barrier, queued), ctx.nodeA.turnStore.listControls(agentId).map { it.control })

                // Node A calls cancelRunningTurn() with NO local openSession -> signalCancel cancels Node B cooperatively.
                assertNull(ctx.nodeA.services.sessionRepository.openSessions.value[agentId])
                ctx.nodeA.services.runtime.cancelRunningTurn(agentId)
                cancelledOnB.await()
                withTimeout(10.seconds) {
                    while (storage.getControlResult(queued.commandId) == null) delay(20)
                }
                val applied = assertIs<ControlResult.Applied>(storage.getControlResult(queued.commandId))
                val history = storage.acpHistory()
                val abort = history.single { it.commit is StableTurnAborted }
                assertEquals(io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason.Cancelled,
                    assertIs<StableTurnAborted>(abort.commit).reason)
                assertTrue(applied.commitIndex > abort.index)
                assertEquals(listOf(applied.commitIndex), history.filter { it.commit == input }.map { it.index })
                assertNotEquals(original.turnId, ctx.nodeA.turnStore.getTurnState(agentId)?.turnId)
                ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }
                assertNull(ctx.nodeA.turnStore.getTurnState(agentId))
                assertFalse(ctx.nodeA.services.runtime.getRunningTurn(agentId))
                assertEquals(2, llmCalls.get())
            }
        }
    }

    test("Scenario 4: Crash recovery via TurnWatchdog + ownedBatchId stale pending-tool protection") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val recoveredLlmDone = CompletableDeferred<Unit>()
            val llmCalls = AtomicInteger(0)

            withDualCloudBackend(
                stack = stack,
                turnLeaseTtlMs = 400L,
                turnClaimTtlMs = 2_000L,
                clientB = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        createResponse {
                            llmCalls.incrementAndGet()
                            flow {
                                val msg = ResponseItem.Message(
                                    id = ResponseItemId("msg-s4"),
                                    role = MessageRole.Assistant,
                                    content = listOf(ContentItem.OutputText("recovered cleanly")),
                                )
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg.copy(content = emptyList())))
                                emit(ResponsesStreamEvent.OutputItemDone(0, msg))
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-s4", endTurn = true)))
                                recoveredLlmDone.complete(Unit)
                            }
                        }
                    }
                },
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-4")

                // Seed a crash-leftover non-await PendingToolCall directly in PG.
                val directStorage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agentId)
                val staleCall = PendingCommandExecution(
                    callId = "stale-crash-call-1",
                    action = PendingCommandExecutionAction.ExecCommand(
                        ExecCommandArguments(command = "echo never-replay", name = "stale", yieldTimeMillis = 1000),
                    ),
                )
                directStorage.commit(
                    listOf(
                        StableUserMessage(listOf(ContentItem.InputText("run tool before crash"))),
                        UnstableSnapshot(listOf(staleCall)),
                    ),
                )
                val frontier = directStorage.currentFrontier()

                // Seed an active Turn lease that expires (simulating dead worker).
                ctx.nodeB.turnStore.startTurn(
                    agentId = agentId,
                    turnId = "dead-worker-turn",
                )
                delay(550) // Exceed 400ms leaseTtlMs.

                // Pure-read inspectPostgresAgentSnapshot sees stale non-await pending WITHOUT opening any session.
                val preSnap = assertNotNull(inspectPostgresAgentSnapshot(ctx.database, agentId))
                assertTrue(preSnap.hasNonAwaitPending)
                assertFalse(preSnap.isLegallyParked)
                assertNull(ctx.nodeA.services.sessionRepository.openSessions.value[agentId])
                assertNull(ctx.nodeB.services.sessionRepository.openSessions.value[agentId])

                // Submit/Steer must NOT auto-re-execute stale tool and MUST keep steer visible in Redis.
                ctx.nodeA.services.runtime.submit(agentId, listOf(ContentItem.InputText("steer while crashed")))
                delay(400)
                assertEquals(0, llmCalls.get(), "Submit/Steer must not auto-re-execute crash-leftover pending tools")
                val pendingSteers = ctx.nodeA.services.runtime.getPendingSteer(agentId)
                assertEquals(1, pendingSteers.size, "Steer must remain visible in Redis while parked on stale pending tool")
                assertTrue(assertNotNull(inspectPostgresAgentSnapshot(ctx.database, agentId)).hasNonAwaitPending)

                // Watchdog marks interrupted inference without replacing the queued steer, then wakes the control worker.
                val watchdog = assertNotNull(ctx.nodeA.handle.turnWatchdog)
                val reconciled = watchdog.reconcileExpired()
                assertEquals(1, reconciled)

                // Worker on Node B clears stale pending tool, consumes queued steer, runs LLM, and finishes cleanly.
                recoveredLlmDone.await()
                ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }

                val postSnap = assertNotNull(inspectPostgresAgentSnapshot(ctx.database, agentId))
                assertFalse(postSnap.hasNonAwaitPending)
                assertTrue(postSnap.isLegallyParked)
                assertEquals(emptyList(), ctx.nodeA.services.runtime.getPendingSteer(agentId))
                assertEquals(1, llmCalls.get())
                assertEquals(0, countSteerSnapshotRows(ctx.database))
            }
        }
    }

    test("Scenario 5: AskUser single-Agent admission commits AskUserSnapshot, enqueues Redis Steer, and drives turn") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            val llmCompleted = CompletableDeferred<Unit>()

            withDualCloudBackend(
                stack = stack,
                clientB = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        createResponse {
                            flow {
                                val msg = ResponseItem.Message(
                                    id = ResponseItemId("msg-s5"),
                                    role = MessageRole.Assistant,
                                    content = listOf(ContentItem.OutputText("received ask_user answer")),
                                )
                                emit(ResponsesStreamEvent.OutputItemAdded(0, msg.copy(content = emptyList())))
                                emit(ResponsesStreamEvent.OutputItemDone(0, msg))
                                emit(ResponsesStreamEvent.Completed(Response(id = "resp-s5", endTurn = true)))
                                llmCompleted.complete(Unit)
                            }
                        }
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
                ctx.nodeB.services.runtime.submitAskUserAnswer(
                    agentId = agentId,
                    askId = created.askId,
                    response = RequestUserInputResponse(
                        answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                    ),
                )

                // Consumes the steer, commits event_ask_user in PG, runs LLM, and finishes.
                llmCompleted.await()
                ctx.nodeB.services.runtime.getRunningTurnFlow(agentId).first { !it }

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

    test("Scenario 6: RevertTo PG revertIfAt + Redis pruneControls + PG frontier fencing rejects zombie worker") {
        val stack = stackFixture()
        withTimeout(60.seconds) {
            withDualCloudBackend(
                stack = stack,
                enableWakeupWorkerA = false,
                enableWakeupWorkerB = false,
            ) { ctx ->
                val agentId = createInitializedUnopenedRootAgent(ctx, cwd = "/scenario-6")
                val directStorage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agentId)

                // Commit a user message at index 1 while at initial epoch.
                directStorage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("turn-to-revert")))))
                val initialFrontier = directStorage.currentFrontier()
                val initialEpoch = initialFrontier.epoch
                assertEquals(1, initialFrontier.latestIndex)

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
                        targetEpoch = initialEpoch + 1L,
                        events = listOf(newerSteer),
                    ),
                )

                // This fencing scenario disables both wakeup workers, so exercise the atomic
                // PostgreSQL history cut and Redis epoch-prune primitives directly.
                directStorage.revertIfAt(expectedEpoch = initialEpoch, untilExclusive = 1)
                ctx.nodeA.turnStore.pruneControls(agentId, maxEpoch = initialEpoch)

                val postRevertFrontier = directStorage.currentFrontier()
                assertEquals(initialEpoch + 1L, postRevertFrontier.epoch)
                assertEquals(0, postRevertFrontier.latestIndex)

                // Stale-epoch steer was pruned while newer-epoch steer survived intact in Redis.
                val remainingSteers = ctx.nodeA.turnStore.listPendingSteers(agentId)
                assertEquals(listOf(newerSteer), remainingSteers)

                // Zombie worker holding stale StorageFrontier(epoch = initialEpoch, latestIndex = 1) is rejected by PostgreSQL.
                assertFailsWith<StorageFrontierMismatchException> {
                    directStorage.commitIfAt(
                        expected = StorageFrontier(epoch = initialEpoch, latestIndex = 1),
                        commits = listOf(StableUserMessage(listOf(ContentItem.InputText("zombie-write")))),
                    )
                }

                // Fresh worker at the new frontier succeeds.
                val committedIndex = directStorage.commitIfAt(
                    expected = postRevertFrontier,
                    commits = listOf(StableUserMessage(listOf(ContentItem.InputText("fresh-next-epoch-write")))),
                )
                assertEquals(1, committedIndex)
                assertEquals(0, countSteerSnapshotRows(ctx.database))
            }
        }
    }
}
