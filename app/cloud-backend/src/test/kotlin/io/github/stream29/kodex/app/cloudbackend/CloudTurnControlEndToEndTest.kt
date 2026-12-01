@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.selectAll
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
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
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqBroker
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqConfig
import io.github.stream29.kodex.utils.stream.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.stream.redis.RedisStreamService
import io.github.stream29.kodex.utils.stream.redis.SharedRedisClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private const val PG_CONTAINER_505 = "kodex-test-pg-505"
private const val REDIS_CONTAINER_505 = "kodex-test-redis-505"
private const val RMQ_CONTAINER_505 = "kodex-test-rmq-505"

private class ManagedThreePieceStack(
    val pgHost: String,
    val pgPort: Int,
    val pgDb: String,
    val pgUser: String,
    val pgPassword: String,
    val redisUri: String,
    val rabbitMqUri: String,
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
        fun start(): ManagedThreePieceStack {
            val allContainers = listOf(PG_CONTAINER_505, REDIS_CONTAINER_505, RMQ_CONTAINER_505)
            removeContainersQuietly(allContainers)

            try {
                // 1. PostgreSQL 17
                val pgRun = execCommand(
                    "docker", "run", "-d",
                    "--name", PG_CONTAINER_505,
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
                    "--name", REDIS_CONTAINER_505,
                    "-p", "127.0.0.1:0:6379",
                    "redis:7-alpine",
                    "redis-server", "--appendonly", "yes", "--maxmemory-policy", "noeviction",
                )
                check(redisRun.exitCode == 0) { "Failed to start Redis 7 container: ${redisRun.output}" }

                // 3. RabbitMQ 4
                val rmqRun = execCommand(
                    "docker", "run", "-d",
                    "--name", RMQ_CONTAINER_505,
                    "-p", "127.0.0.1:0:5672",
                    "rabbitmq:4-alpine",
                )
                check(rmqRun.exitCode == 0) { "Failed to start RabbitMQ 4 container: ${rmqRun.output}" }

                val pgPort = mappedHostPort(PG_CONTAINER_505, "5432/tcp")
                val redisPort = mappedHostPort(REDIS_CONTAINER_505, "6379/tcp")
                val rmqPort = mappedHostPort(RMQ_CONTAINER_505, "5672/tcp")

                waitUntilReady("PostgreSQL 17", maxAttempts = 60, sleepMs = 250L) {
                    val res = execCommand("docker", "exec", PG_CONTAINER_505, "pg_isready", "-U", "postgres", "-d", "kodex_test")
                    res.exitCode == 0
                }
                waitUntilReady("Redis 7 (AOF)", maxAttempts = 60, sleepMs = 150L) {
                    val ping = execCommand("docker", "exec", REDIS_CONTAINER_505, "redis-cli", "ping")
                    if (ping.exitCode != 0 || ping.output.trim() != "PONG") return@waitUntilReady false
                    val aof = execCommand("docker", "exec", REDIS_CONTAINER_505, "redis-cli", "config", "get", "appendonly")
                    aof.exitCode == 0 && aof.output.lines().any { it.trim().equals("yes", ignoreCase = true) }
                }
                val rabbitUri = "amqp://guest:guest@127.0.0.1:$rmqPort/"
                waitUntilReady("RabbitMQ 4", maxAttempts = 90, sleepMs = 500L) {
                    val diag = execCommand("docker", "exec", RMQ_CONTAINER_505, "rabbitmq-diagnostics", "-q", "check_port_connectivity")
                    if (diag.exitCode != 0) return@waitUntilReady false
                    runCatching {
                        RabbitMqBroker(RabbitMqConfig(uri = rabbitUri)).use { broker ->
                            kotlinx.coroutines.runBlocking {
                                broker.declareQueue("kodex.505.readyz")
                            }
                        }
                        true
                    }.getOrDefault(false)
                }

                return ManagedThreePieceStack(
                    pgHost = "127.0.0.1",
                    pgPort = pgPort,
                    pgDb = "kodex_test",
                    pgUser = "postgres",
                    pgPassword = "postgres",
                    redisUri = "redis://127.0.0.1:$redisPort",
                    rabbitMqUri = rabbitUri,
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
                runCatching { execCommand("docker", "rm", "-f", name) }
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

private data class CloudNodeContext(
    val services: BackendServices,
    val handle: CloudBackendHandle,
    val turnStore: TurnStore,
    val broker: RabbitMqBroker,
)

private data class DualCloudContext(
    val database: PostgresDatabase,
    val nodeA: CloudNodeContext,
    val nodeB: CloudNodeContext,
)

private suspend fun withDualCloudBackend(
    stack: ManagedThreePieceStack,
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
    block: suspend CoroutineScope.(DualCloudContext) -> Unit,
) {
    val tempRoot = Files.createTempDirectory("kodex-turn-505-").toFile()
    val workspaceA = File(tempRoot, "ws-a").apply { mkdirs() }
    val workspaceB = File(tempRoot, "ws-b").apply { mkdirs() }
    val schemaName = "turn_505_${Random.nextLong().toULong().toString(16)}"
    val turnPrefix = "kodex:turn:505:${UUID.randomUUID()}"
    val streamPrefix = "kodex:stream:505:${UUID.randomUUID()}:"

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
            val redisCfg = RedisConnectionConfig(uri = stack.redisUri)
            val rabbitCfg = RabbitMqConfig(uri = stack.rabbitMqUri)

            SharedRedisClient.open(redisCfg).use { redisA ->
                SharedRedisClient.open(redisCfg).use { redisB ->
                    RedisStreamService(redisA, keyPrefix = streamPrefix).use { streamA ->
                        RedisStreamService(redisB, keyPrefix = streamPrefix).use { streamB ->
                            RedisTurnStore(
                                client = redisA,
                                keyPrefix = turnPrefix,
                                leaseTtlMs = turnLeaseTtlMs,
                                claimTtlMs = turnClaimTtlMs,
                            ).use { turnStoreA ->
                                RedisTurnStore(
                                    client = redisB,
                                    keyPrefix = turnPrefix,
                                    leaseTtlMs = turnLeaseTtlMs,
                                    claimTtlMs = turnClaimTtlMs,
                                ).use { turnStoreB ->
                                    RabbitMqBroker(rabbitCfg).use { brokerA ->
                                        RabbitMqBroker(rabbitCfg).use { brokerB ->
                                            val oauthA = CloudOAuthCallbackHub()
                                            val oauthB = CloudOAuthCallbackHub()
                                            withBackendServicesWithPersistence(
                                                home = Path(File(tempRoot, "home-a").absolutePath),
                                                codexHome = Path(File(tempRoot, "codex-a").absolutePath),
                                                agentsHome = Path(File(tempRoot, "agents-a").absolutePath),
                                                defaults = defaultBackendSettings().copy(
                                                    sessionTitle = SessionTitleSettings(enabled = false),
                                                    newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                                                ),
                                                createLoginClient = { TurnTestLoginClient },
                                                createClient = { clientA() },
                                                broker = brokerA,
                                                streamService = streamA,
                                                turnStore = turnStoreA,
                                                createPersistence = { owner, deps, activeBroker, admission ->
                                                    createPostgresBackendPersistence(
                                                        owner = owner,
                                                        database = database,
                                                        dependencies = deps,
                                                        broker = activeBroker,
                                                        checkAdmission = admission,
                                                    )
                                                },
                                            ) { servicesA ->
                                                withBackendServicesWithPersistence(
                                                    home = Path(File(tempRoot, "home-b").absolutePath),
                                                    codexHome = Path(File(tempRoot, "codex-b").absolutePath),
                                                    agentsHome = Path(File(tempRoot, "agents-b").absolutePath),
                                                    defaults = defaultBackendSettings().copy(
                                                        sessionTitle = SessionTitleSettings(enabled = false),
                                                        newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                                                    ),
                                                    createLoginClient = { TurnTestLoginClient },
                                                    createClient = { clientB() },
                                                    broker = brokerB,
                                                    streamService = streamB,
                                                    turnStore = turnStoreB,
                                                    createPersistence = { owner, deps, activeBroker, admission ->
                                                        createPostgresBackendPersistence(
                                                            owner = owner,
                                                            database = database,
                                                            dependencies = deps,
                                                            broker = activeBroker,
                                                            checkAdmission = admission,
                                                        )
                                                    },
                                                ) { servicesB ->
                                                    val cfgA = CloudBackendServerConfig(
                                                        host = "127.0.0.1",
                                                        port = 0,
                                                        insecureHttp = true,
                                                        workingDirectory = workspaceA.absolutePath,
                                                        turnKeyPrefix = turnPrefix,
                                                        turnLeaseTtlMs = turnLeaseTtlMs,
                                                        turnClaimTtlMs = turnClaimTtlMs,
                                                    )
                                                    val cfgB = CloudBackendServerConfig(
                                                        host = "127.0.0.1",
                                                        port = 0,
                                                        insecureHttp = true,
                                                        workingDirectory = workspaceB.absolutePath,
                                                        turnKeyPrefix = turnPrefix,
                                                        turnLeaseTtlMs = turnLeaseTtlMs,
                                                        turnClaimTtlMs = turnClaimTtlMs,
                                                    )
                                                    withCloudBackendServer(
                                                        config = cfgA,
                                                        database = database,
                                                        tokenStore = tokenStore,
                                                        services = servicesA,
                                                        oauthCallbackHub = oauthA,
                                                        checkRedisReady = { true },
                                                        checkRabbitMqReady = { true },
                                                        turnStore = turnStoreA,
                                                        mqBroker = brokerA,
                                                        enableTurnWakeupWorker = enableWakeupWorkerA,
                                                        enableTurnWatchdog = enableWatchdogA,
                                                    ) { handleA ->
                                                        withCloudBackendServer(
                                                            config = cfgB,
                                                            database = database,
                                                            tokenStore = tokenStore,
                                                            services = servicesB,
                                                            oauthCallbackHub = oauthB,
                                                            checkRedisReady = { true },
                                                            checkRabbitMqReady = { true },
                                                            turnStore = turnStoreB,
                                                            mqBroker = brokerB,
                                                            enableTurnWakeupWorker = enableWakeupWorkerB,
                                                            enableTurnWatchdog = enableWatchdogB,
                                                        ) { handleB ->
                                                            block(
                                                                DualCloudContext(
                                                                    database = database,
                                                                    nodeA = CloudNodeContext(servicesA, handleA, turnStoreA, brokerA),
                                                                    nodeB = CloudNodeContext(servicesB, handleB, turnStoreB, brokerB),
                                                                ),
                                                            )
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

private suspend fun createInitializedUnopenedRootAgent(
    ctx: DualCloudContext,
    cwd: String = "/multi-instance-work",
): AgentId {
    val repoA = ctx.nodeA.services.sessionRepository
    val agentId = repoA.create()
    val session = repoA.open(agentId)
    session.runtime.modify { storage ->
        storage.initialize(KodexAgentSettings(model = OpenAiModelId("test-model"), cwd = Path(cwd)))
    }
    repoA.closeSession(agentId)
    assertNull(repoA.openSessions.value[agentId], "Node A must not retain a local openSession")
    assertNull(ctx.nodeB.services.sessionRepository.openSessions.value[agentId], "Node B must not retain a local openSession")
    return agentId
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

val cloudTurnControlEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stackFixture = testFixture {
        ManagedThreePieceStack.start()
    } closeWith {
        stop()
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
                assertTrue(ctx.nodeA.services.global.listSessionGroups().single { it.cwd == "/scenario-1" }.hasRunning)
                assertIs<TurnState.RequestLlm.Streaming>(ctx.nodeA.turnStore.getTurnState(agentId))
                assertEquals(emptyList(), ctx.nodeA.services.runtime.getPendingSteer(agentId))

                // Cross-instance delete() check: seed an active Turn lease on a child subagent and verify Node A refuses deletion.
                val childId = withContext(Dispatchers.IO) {
                    ctx.database.transaction {
                        val nextId = AgentsTable.insertReturning(listOf(AgentsTable.agentId)) {
                            it[rootAgentId] = agentId.value
                            it[parentAgentId] = agentId.value
                        }.single()[AgentsTable.agentId]
                        AgentId(nextId)
                    }
                }
                ctx.nodeB.turnStore.startTurn(childId, "child-turn-b", TurnState.RequestLlm.Streaming(0L, 0))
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
                assertFalse(ctx.nodeA.services.global.listSessionGroups().single { it.cwd == "/scenario-1" }.hasRunning)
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

                // Subscribe to Redis TurnState transitions on Node A BEFORE submitting.
                val observedStates = CopyOnWriteArrayList<TurnState>()
                val stateWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    ctx.nodeA.turnStore.subscribeTurnState(agentId).collect { state ->
                        observedStates.add(state)
                    }
                }
                try {
                    ctx.nodeA.services.runtime.submit(agentId, listOf(ContentItem.InputText("initial prompt")))
                    firstCallStreaming.await()
                    assertIs<TurnState.RequestLlm.Streaming>(ctx.nodeA.turnStore.getTurnState(agentId))

                    // While Node B is streaming, Node A enqueues a steer -> atomic RequestLlm.Streaming -> RequestLlm.Steered.
                    ctx.nodeA.services.runtime.submit(agentId, listOf(ContentItem.InputText("urgent steer from A")))

                    firstCallCancelled.await()
                    assertTrue(secondCallSawBothMessages.await(), "Second LLM call must see both initial and steered user messages")
                    ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }
                } finally {
                    stateWatcher.cancelAndJoin()
                }

                // Verify atomic RequestLlm.Streaming -> RequestLlm.Steered occurred, and Turn never went idle between call 1 & call 2.
                val activeStates = observedStates.dropWhile { it is TurnState.NotActive }
                    .takeWhile { it !is TurnState.NotActive }
                assertTrue(
                    activeStates.any { it is TurnState.RequestLlm.Streaming },
                    "Expected RequestLlm.Streaming in $observedStates",
                )
                assertTrue(
                    activeStates.any { it is TurnState.RequestLlm.Steered },
                    "Expected RequestLlm.Steered in $observedStates",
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
                                llmCalls.incrementAndGet()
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
                assertEquals(TurnState.NotActive, ctx.nodeA.turnStore.getTurnState(agentId))
                assertTrue(ctx.nodeA.turnStore.listControls(agentId).isEmpty())
                assertEquals(0, llmCalls.get())

                // Start a Turn on Node B via Node A submit.
                ctx.nodeA.services.runtime.submit(agentId, listOf(ContentItem.InputText("long task")))
                entered.await()
                assertTrue(ctx.nodeA.services.runtime.getRunningTurn(agentId))

                // Node A calls cancelRunningTurn() with NO local openSession -> signalCancel cancels Node B cooperatively.
                assertNull(ctx.nodeA.services.sessionRepository.openSessions.value[agentId])
                ctx.nodeA.services.runtime.cancelRunningTurn(agentId)
                cancelledOnB.await()
                ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }
                assertEquals(TurnState.NotActive, ctx.nodeA.turnStore.getTurnState(agentId))
                assertFalse(ctx.nodeA.services.runtime.getRunningTurn(agentId))
                assertEquals(1, llmCalls.get())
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
                val staleCall = PendingFunctionToolCall(
                    callId = "stale-crash-call-1",
                    name = "exec_command",
                    arguments = buildJsonObject { put("cmd", "echo never-replay") },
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
                    initialState = TurnState.ExecuteTool.Executing(frontier.epoch, frontier.latestIndex),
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

                // Run TurnWatchdog.reconcileExpired(): claims expired lease, enqueues Resume via enqueueControlIfIdle + publishes RabbitMQ wakeup.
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

    test("Scenario 5: AskUser PG + TurnWatchdog fallback recovers answer written without Redis/MQ push") {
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

                // Commit an AskUser entry AND its answer directly in PG WITHOUT pushing to Redis or RabbitMQ.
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
                directStorage.answerAskUser(
                    askId = created.askId,
                    response = RequestUserInputResponse(
                        answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                    ),
                    timestamp = now,
                )

                // Redis has NO pending steer yet, while PG reports 1 undelivered ask_user answer.
                assertEquals(emptyList(), ctx.nodeA.turnStore.listPendingSteers(agentId))
                val undeliveredBefore = ctx.nodeA.services.sessionRepository.listUndeliveredAskUserAnswers(16)
                assertEquals(1, undeliveredBefore.size)
                assertEquals(created.askId, undeliveredBefore.single().entry.askId)

                // TurnWatchdog.reconcileUndeliveredAskUser() scans PG, pushes StableAskUserEvent to Redis + RabbitMQ wakeup.
                val watchdog = assertNotNull(ctx.nodeA.handle.turnWatchdog)
                val recovered = watchdog.reconcileUndeliveredAskUser()
                assertEquals(1, recovered)

                // Worker on Node B consumes the wakeup, commits event_ask_user in PG, runs LLM, and finishes.
                llmCompleted.await()
                ctx.nodeA.services.runtime.getRunningTurnFlow(agentId).first { !it }

                val askCommits = directStorage.getFirstCommitsIn(
                    0..directStorage.latestIndex(),
                    setOf(AgentCommitType.EventAskUser),
                    limit = 10,
                )
                assertEquals(1, askCommits.size)
                val askEvent = assertIs<StableAskUserEvent>(askCommits.single().commit)
                assertEquals(created.askId, askEvent.askId)
                assertEquals(listOf("yes"), askEvent.response.answers.getValue("q1").answers)

                // Subsequent reconciliation is a complete no-op (returns 0).
                assertEquals(0, watchdog.reconcileUndeliveredAskUser())
                assertEquals(emptyList(), ctx.nodeA.services.sessionRepository.listUndeliveredAskUserAnswers(16))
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
                    interruptMode = TurnControlInterruptMode.None,
                )
                ctx.nodeA.turnStore.enqueueControl(
                    agentId = agentId,
                    control = TurnControl.Steer(
                        commandId = "cmd-next-epoch",
                        targetEpoch = initialEpoch + 1L,
                        events = listOf(newerSteer),
                    ),
                    interruptMode = TurnControlInterruptMode.None,
                )

                // Execute stateless revertHistory from Node A (uses PG revertIfAt + Redis pruneControls).
                ctx.nodeA.services.runtime.revertHistory(
                    agentId = agentId,
                    untilExclusive = 1,
                    expectedCacheNonce = initialEpoch,
                )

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
