package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.InvocationVerifierPort
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.StreamingContentReader
import io.github.stream29.kodex.agentsession.asTimelineHeadBus
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.backend.persistence.BusinessCommandAdmission
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.cli.server.core.CliEngine
import io.github.stream29.kodex.cli.server.core.CliHandlers
import io.github.stream29.kodex.cli.server.core.registerCoreSessionAndAgentCommands
import io.github.stream29.kodex.cli.server.streaming.registerCliAskWaitCommands
import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.eventbus.contract.AgentControlTargetPort
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val crossInstanceRedisUrl = System.getenv("KODEX_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }
private val crossInstancePgDb = System.getenv("KODEX_TEST_PG_DATABASE")?.takeIf { it.isNotBlank() }

private fun testControlSubmission(store: io.github.stream29.kodex.agentturn.contract.TurnStore): AgentControlSubmission =
    AgentControlSubmission(
        object : AgentControlTargetPort {
            override suspend fun exists(agentId: AgentId): Boolean = true
            override suspend fun currentRevertClock(agentId: AgentId): RevertClock? = null
        },
        store,
    )

private fun jdkTransport(baseUrl: String): BusinessHttpTransport {
    val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    return object : BusinessHttpTransport {
        override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
            val builder = HttpRequest.newBuilder(URI.create("$baseUrl${request.target}"))
                .header("Accept", request.accept)
            request.commandNonce?.let { builder.header(BusinessCommandNonceHeader, it) }
            if (request.body != null) {
                builder.header("Content-Type", "application/json; charset=utf-8")
                builder.method(request.method.name, HttpRequest.BodyPublishers.ofString(request.body))
            } else {
                builder.method(request.method.name, HttpRequest.BodyPublishers.noBody())
            }
            val response = withContext(Dispatchers.IO) {
                http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            }
            val stream: InputStream = response.body()
            return object : BusinessHttpReply {
                override val status: Int = response.statusCode()
                override val contentType: String? = response.headers().firstValue("Content-Type").orElse(null)
                override val requestId: String? = request.requestId
                override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int =
                    withContext(Dispatchers.IO) { stream.read(destination, offset, length) }

                override fun close() {
                    runCatching { stream.close() }
                }
            }
        }
    }
}

private suspend fun withTwoInstances(
    block: suspend CoroutineScope.(
        db: PostgresDatabase,
        writerRepo: PostgresKodexSessionRepository,
        readerRepo: PostgresKodexSessionRepository,
        writerStore: io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle,
        readerStore: io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle,
    ) -> Unit,
) = coroutineScope {
    val schema = "xinst_${UUID.randomUUID().toString().replace("-", "")}"
    val redisPrefix = "kodex:test:xinst:${UUID.randomUUID()}"
    val config = PostgresConfig(
        host = System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(crossInstancePgDb),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 4),
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            val provider = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
            ownedProviderModelCatalog(OfflineModelClient, provider).use { catalog ->
                val redisCfg = RedisConnectionConfig(checkNotNull(crossInstanceRedisUrl))
                SharedRedisClient.open(redisCfg).use { writerRedis ->
                    SharedRedisClient.open(redisCfg).use { readerRedis ->
                        val writerStore = RedisTurnStore(writerRedis, keyPrefix = redisPrefix)
                        val readerStore = RedisTurnStore(readerRedis, keyPrefix = redisPrefix)
                        try {
                            val writerDeps = KodexAgentDependencies(
                                OfflineModelClient, catalog, TestAgentContextSettings, turnStore = writerStore,
                            )
                            val readerDeps = KodexAgentDependencies(
                                OfflineModelClient, catalog, TestAgentContextSettings, turnStore = readerStore,
                            )
                            val writerRepo = PostgresKodexSessionRepository(db, writerDeps)
                            val readerRepo = PostgresKodexSessionRepository(db, readerDeps)
                            try {
                                block(db, writerRepo, readerRepo, writerStore, readerStore)
                            } finally {
                                readerRepo.closeAndJoin()
                                writerRepo.closeAndJoin()
                            }
                        } finally {
                            readerStore.close()
                            writerStore.close()
                            val cmds = writerRedis.connectStrings().async()
                            val keys = cmds.keys("$redisPrefix:*").awaitRedisCancellable()
                            if (keys.isNotEmpty()) cmds.del(*keys.toTypedArray()).awaitRedisCancellable()
                        }
                    }
                }
            }
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

internal val postgresCrossInstanceAskPropagationTest by testSuite(
    testConfig = if (crossInstancePgDb == null || crossInstanceRedisUrl == null) TestConfig.disable() else integrationConfig,
) {
    test("cross-instance CLI ask create and spawnSubagent propagate via PG+Redis+A50+A67 well before 30s reconcile") {
        withTwoInstances { db, writerRepo, readerRepo, writerStore, readerStore ->
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test-env", "/work"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test")),
                ),
            )
            val root = writerRepo.create(settings.cwd, settings.runner.providerConfig)
            val writerStorage = PostgresAgentStorage.open(db, root)
            writerStorage.commitInitial(writerStorage.currentHead().revertClock, listOf(settings), Instant.fromEpochSeconds(1))

            val writerAsks = AskOperations(writerRepo, writerStore.asTimelineHeadBus(), InvocationVerifierPort { _, _ -> true })
            val readerAsks = AskOperations(readerRepo, readerStore.asTimelineHeadBus(), InvocationVerifierPort { _, _ -> true })
            val readerSessions = SessionOperations(readerRepo, InvocationVerifierPort { _, _ -> true })
            val readerAgent = AgentControlOperations(
                sessions = readerRepo,
                turnStore = readerStore,
                controls = testControlSubmission(readerStore),
                streaming = StreamingContentReader { _, _ -> emptyFlow() },
                invocations = InvocationVerifierPort { _, _ -> true },
                headBus = readerStore.asTimelineHeadBus(),
                sessionTitles = readerSessions,
            )

            val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
            val credential = BusinessCredential(BusinessCredentialKey.Device("xinst-test"), null, null) { true }
            val auth = BusinessAuthenticator { CloudBusinessIdentity(BusinessCaller.OperatorBearer, credential) }
            val server = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
                routing {
                    route(BusinessHttpPrefix) {
                        CloudBusinessRoutes(this, auth, subscriptions, BusinessCommandAdmission { })
                            .registerAgentDomains(readerAgent, readerSessions, readerAsks)
                    }
                }
            }.start(wait = false)
            try {
                val port = server.engine.resolvedConnectors().single().port
                val client = httpAgentBusiness(businessHttpClient("test", jdkTransport("http://127.0.0.1:$port")))
                val heads = Channel<TimelineHead>(Channel.UNLIMITED)
                val observer = launch {
                    client.observeHead(root).collect { heads.send(it) }
                }
                try {
                    val initialHead = withTimeout(5.seconds) { heads.receive() }
                    assertEquals(1L, initialHead.headIndex)
                    val initialSnap = assertIs<AgentSnapshotResult.Core>(
                        client.snapshot(root, AgentSnapshotQuery.Core(initialHead)),
                    )
                    assertTrue(initialSnap.core.ask?.entries.orEmpty().isEmpty())

                    // 1) Cross-instance CLI ask create on writer must wake reader's A50 well before 30s reconcile.
                    val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Ship", "Ship v0.15.0?")))
                    val (created, epoch) = writerAsks.createAskUserWithRevertClock(root, questions)
                    val askHead = withTimeout(5.seconds) {
                        var h = heads.receive()
                        while (h.headIndex <= initialHead.headIndex) h = heads.receive()
                        h
                    }
                    val askSnap = assertIs<AgentSnapshotResult.Core>(
                        client.snapshot(root, AgentSnapshotQuery.Core(askHead)),
                    )
                    val pending = assertNotNull(askSnap.core.ask).entries.single()
                    assertEquals(created.askId, pending.askId)
                    assertTrue(pending.isPending)

                    // 2) Cross-instance spawnSubagent on writer must publish parent head to reader's A50.
                    writerRepo.spawnSubagent(
                        root,
                        settings.copy(name = "worker"),
                        StableUserMessage(listOf(ContentItem.InputText("run"))),
                    )
                    val childHead = withTimeout(5.seconds) {
                        var h = heads.receive()
                        while (h.headIndex <= askHead.headIndex) h = heads.receive()
                        h
                    }
                    assertTrue(childHead.headIndex > askHead.headIndex)

                    // 3) Answer via A58 on reader clears the pending ask on subsequent A50 + A67.
                    val response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                    client.submitAskUserAnswer(root, created.askId, BusinessRequests.SubmitAnswer(epoch, response))
                    val answeredHead = withTimeout(5.seconds) {
                        var h = heads.receive()
                        while (h.headIndex <= childHead.headIndex) h = heads.receive()
                        h
                    }
                    val answeredSnap = assertIs<AgentSnapshotResult.Core>(
                        client.snapshot(root, AgentSnapshotQuery.Core(answeredHead)),
                    )
                    assertTrue(assertNotNull(answeredSnap.core.ask).entries.none { it.isPending })
                } finally {
                    observer.cancelAndJoin()
                }
                withTimeout(5.seconds) {
                    while (subscriptions.snapshot().open > 0) delay(20)
                }
                assertEquals(0, subscriptions.snapshot().open)
            } finally {
                server.stop(100, 1_000)
            }
        }
    }

    test("closing the A50 SSE connection cancels the blocking upstream flow cleanly") {
        coroutineScope {
            val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
            val credential = BusinessCredential(BusinessCredentialKey.Device("sse-cancel-test"), null, null) { true }
            val auth = BusinessAuthenticator { CloudBusinessIdentity(BusinessCaller.OperatorBearer, credential) }
            val sourceCancelled = CompletableDeferred<Unit>()
            val server = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
                routing {
                    route(BusinessHttpPrefix) {
                        val routes = CloudBusinessRoutes(this, auth, subscriptions, BusinessCommandAdmission { })
                        routes.agentStream(StatelessAgentRoutes.headChanges) { _, _ ->
                            flow {
                                emit(TimelineHead(RevertClock(1), 5))
                                try {
                                    awaitCancellation()
                                } finally {
                                    sourceCancelled.complete(Unit)
                                }
                            }
                        }
                    }
                }
            }.start(wait = false)
            try {
                val port = server.engine.resolvedConnectors().single().port
                val client = httpAgentBusiness(businessHttpClient("test", jdkTransport("http://127.0.0.1:$port")))
                val firstFrame = CompletableDeferred<TimelineHead>()
                val job = launch {
                    client.observeHead(AgentId(42)).collect {
                        firstFrame.complete(it)
                    }
                }
                assertEquals(TimelineHead(RevertClock(1), 5), withTimeout(5.seconds) { firstFrame.await() })
                job.cancelAndJoin()
                withTimeout(5.seconds) { sourceCancelled.await() }
                withTimeout(5.seconds) {
                    while (subscriptions.snapshot().open > 0) delay(20)
                }
                assertEquals(0, subscriptions.snapshot().open)
            } finally {
                server.stop(100, 1_000)
            }
        }
    }

    test("cross-instance CLI ask create --wait and ask wait wake via Redis and recover on missed invalidation") {
        withTwoInstances { db, writerRepo, readerRepo, writerStore, readerStore ->
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test-env", "/work"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test")),
                ),
            )
            val root = writerRepo.create(settings.cwd, settings.runner.providerConfig)
            val storage = PostgresAgentStorage.open(db, root)
            storage.commitInitial(storage.currentHead().revertClock, listOf(settings), Instant.fromEpochSeconds(1))

            val createdSignal = CompletableDeferred<Unit>()
            val readerAsks = AskOperations(readerRepo, readerStore.asTimelineHeadBus(), InvocationVerifierPort { _, _ -> true }) {
                createdSignal.complete(Unit)
            }
            val writerAsks = AskOperations(writerRepo, writerStore.asTimelineHeadBus(), InvocationVerifierPort { _, _ -> true })
            val readerCli = CliEngine(CliHandlers().apply {
                registerCoreSessionAndAgentCommands(unusedPorts)
                registerCliAskWaitCommands(readerAsks)
            })

            val createWait = async {
                readerCli.waitResult(
                    "ask", "create", "--agent=$root", "--wait", "--json",
                    """{"questions":[{"id":"q","header":"Go","question":"Ready?"}]}""",
                )
            }
            withTimeout(5.seconds) { createdSignal.await() }
            val entry = storage.getAskUsersAt(storage.latestIndex()).single()
            val observerWait = async { readerCli.waitResult("ask", "wait", "$root:${entry.askId}") }

            val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("go"))))
            writerAsks.answer(root, entry.askId, response, storage.currentHead().revertClock)
            val createdOut = withTimeout(5.seconds) { createWait.await() }
            val observerOut = withTimeout(5.seconds) { observerWait.await() }
            assertEquals(0, createdOut.exitCode, createdOut.stderr)
            assertEquals(0, observerOut.exitCode, observerOut.stderr)
            assertTrue("go" in createdOut.stdout)
            assertTrue("go" in observerOut.stdout)

            // Missed invalidation recovery against real PG when headBus emits no follow-up event.
            val (second, secondEpoch) = writerAsks.createAskUserWithRevertClock(
                root,
                RequestUserInputArgs(listOf(RequestUserInputQuestion("q2", "Retry", "Recover?"))),
            )
            val silentBus = object : TimelineHeadBus {
                override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {}
                override fun subscribeHead(agentId: AgentId): Flow<TimelineHead> = emptyFlow()
                override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
                    emit(Unit)
                    awaitCancellation()
                }
            }
            val silentAsks = AskOperations(readerRepo, silentBus, InvocationVerifierPort { _, _ -> true })
            val recovered = async {
                silentAsks.awaitAskUserAnswer(root, second.askId, secondEpoch, reconcileInterval = 50.milliseconds)
            }
            val secondResponse = RequestUserInputResponse(mapOf("q2" to RequestUserInputAnswer(listOf("recovered"))))
            storage.answerAskUser(second.askId, secondResponse, Clock.System.now(), expectedRevertClock = secondEpoch)
            assertEquals(secondResponse, withTimeout(5.seconds) { recovered.await() }.answer?.response)
        }
    }
}
