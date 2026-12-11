package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private const val CompletedPrompt = "turn-shutdown-already-completed"
private const val StoppedPrompt = "turn-shutdown-user-stopped"
private const val ModelPrompt = "turn-shutdown-waiting-for-model"
private const val ToolPrompt = "turn-shutdown-waiting-for-tool"
private const val ToolCallId = "unknown-result-call"
private const val LeaseTtlMs = 4_000L

val cloudTurnControlEndToEndTestShutdown by testSuite(compartment = { TestCompartment.RealTime }) {
    val stackFixture = testFixture { ManagedTwoPieceStack.fromEnvironment() }
    for (signal in listOf("TERM", "KILL")) {
        test("SIG$signal: unfinished native turns recover without replaying an unknown tool or reviving stopped work") {
            val stack = stackFixture()
            withTimeout(65.seconds) { verifyTurnRecoveryAfterSignal(stack, signal) }
        }
    }
}

private suspend fun verifyTurnRecoveryAfterSignal(stack: ManagedTwoPieceStack, signal: String) {
    val namespace = "turn_shutdown_${UUID.randomUUID().toString().replace("-", "")}"
    val prefix = "kodex:test:$namespace"
    val scratch = Files.createTempDirectory(namespace).toFile()
    val pg = PostgresConfig(host = stack.pgHost, port = stack.pgPort, database = stack.pgDb, sslMode = PostgresSslMode.Disable)
    val credentials = PostgresCredentials(stack.pgUser, stack.pgPassword)
    try {
        PostgresDatabase.open(pg, credentials).use { admin ->
            admin.transaction { exec("""CREATE SCHEMA "$namespace"""") }
            try {
                PostgresDatabase.open(pg.copy(schema = namespace), credentials).use { database ->
                    SharedRedisClient.open(RedisConnectionConfig(stack.redisUri)).use { redis ->
                        try {
                            RedisTurnStore(redis, keyPrefix = prefix, leaseTtlMs = LeaseTtlMs).use { turns ->
                                runTurnShutdownScenario(stack, namespace, prefix, scratch, database, turns, signal)
                            }
                        } finally {
                            withContext(NonCancellable) {
                                redis.connectStrings().use { connection ->
                                    val command = connection.sync()
                                    var cursor: ScanCursor = ScanCursor.INITIAL
                                    while (!cursor.isFinished) {
                                        val page = command.scan(cursor, ScanArgs.Builder.matches("$prefix:*"))
                                        if (page.keys.isNotEmpty()) command.del(*page.keys.toTypedArray())
                                        cursor = page
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                admin.transaction { exec("""DROP SCHEMA "$namespace" CASCADE""") }
            }
        }
    } catch (failure: Throwable) {
        for (name in listOf("old.log", "new.log")) {
            val output = File(scratch, name)
            if (output.isFile) failure.addSuppressed(AssertionError("$name:\n${output.readText()}"))
        }
        throw failure
    } finally {
        scratch.deleteRecursively()
    }
}

private suspend fun runTurnShutdownScenario(
    stack: ManagedTwoPieceStack,
    namespace: String,
    prefix: String,
    scratch: File,
    database: PostgresDatabase,
    turns: TurnStore,
    signal: String,
) {
    ensureKodexCloudPostgresSchema(database)
    val tokenStore = PostgresDeviceTokenStore(database)
    val frontendToken = tokenStore.createToken("shutdown frontend", TokenRole.FrontendClient).plaintextToken
    val daemonId = EnvironmentId(namespace)
    val daemonToken = tokenStore.createToken("shutdown daemon", TokenRole.EnvironmentAgent, daemonId).plaintextToken
    val executions = AtomicInteger()
    val executing = CompletableDeferred<Unit>()
    val model = ShutdownModelEndpoint()
    val tool: suspend (EnvironmentOperation) -> EnvironmentOperationResult? = { operation ->
        if (operation is EnvironmentOperation.ExecCommand) {
            executions.incrementAndGet()
            executing.complete(Unit)
            awaitCancellation()
        } else null
    }
    model.start()
    try {
        val provider = assertIs<ProviderMutationResult.Success>(
            PostgresProviderRepository(database).upsertCodexApi(
                UpsertCodexApiProviderRequest(label = "Shutdown fixture", baseUrl = model.url, apiKey = "loopback-only"),
                Clock.System.now(),
            ),
        ).record
        val defaults = defaultBackendSettings()
        PostgresUnifiedSettingsPersistence(database).save(
            UnifiedSettings(
                defaults.copy(
                    newSession = defaults.newSession.copy(
                        providerConfig = (defaults.newSession.providerConfig as AgentProviderSelection.Responses).copy(providerId = provider.id),
                    ),
                    sessionTitle = defaults.sessionTitle.copy(enabled = false),
                ),
                CliFrontendSettings(),
            ),
        )
        val activeTurnIds = mutableMapOf<AgentId, String>()
        val old = RecoveryBackendProcess(stack, namespace, prefix, File(scratch, "old.log"))
        val (waiting, inFlight, completed, stopped) = old.use {
            val baseUrl = old.awaitReady()
            withTrackOneCloudTestDaemon(baseUrl, null, daemonId, daemonToken, handleOperation = tool) {
                withTestBearerBusiness(baseUrl, frontendToken) { frontend ->
                    frontend.global.getEnvironmentsFlow().first { entries ->
                        entries.any { it.environmentId == daemonId && it.status == EnvironmentStatus.Online }
                    }
                    suspend fun submit(prompt: String): AgentId {
                        val result = frontend.global.spawnSession(
                            SessionSpawnRequest(AgentCwd(daemonId.value, "/shutdown-test")),
                        )
                        return assertIs<SessionSpawnResult.Created>(result, "$result").rootAgentId.also {
                            frontend.turns.submit(it, TurnControlRequests.Submit(
                                UUID.randomUUID().toString(), listOf(ContentItem.InputText(prompt)),
                            ))
                        }
                    }
                    val completed = submit(CompletedPrompt)
                    awaitCondition { database.hasFinalAnswer(completed) && turns.getTurnState(completed) == TurnState.NotActive }
                    val stopped = submit(StoppedPrompt)
                    model.stoppedRequest.await()
                    val stoppedLease = assertIs<TurnState.Active>(turns.getTurnState(stopped)).leaseId
                    assertEquals(StopResult.Requested, frontend.turns.stop(stopped, AgentControlStopRequest(stoppedLease)))
                    awaitCondition { turns.getTurnState(stopped) == TurnState.NotActive }

                    val waiting = submit(ModelPrompt)
                    model.waitingRequest.await()
                    assertIs<TurnState.Active>(turns.getTurnState(waiting))
                    val inFlight = submit(ToolPrompt)
                    try {
                        withTimeout(8.seconds) { executing.await() }
                    } catch (failure: CancellationException) {
                        throw AssertionError("The environment did not receive the tool call:\n${old.log()}", failure)
                    }
                    for (id in listOf(waiting, inFlight)) {
                        val storage = PostgresAgentStorage.open(database, id)
                        val index = storage.latestIndex()
                        assertEquals(1, storage.getCommitsIn(0..index, setOf(AgentCommitType.UserMessage)).size)
                        activeTurnIds[id] = storage.getSettingsAt(index).turnId
                        assertTrue(turns.listControlsWithVersion(id).commands.isEmpty(), "No queued control may act as a recovery entry")
                    }
                    assertIs<AgentState.ToolPending>(database.stateAtHead(inFlight))
                    val leases = listOf(waiting, inFlight).associateWith { assertIs<TurnState.Active>(turns.getTurnState(it)) }
                    old.signal(signal)
                    for ((id, lease) in leases) {
                        val after = assertIs<TurnState.Active>(turns.getTurnState(id), "SIG$signal must leave the old lease for the watchdog")
                        assertEquals(lease.leaseId, after.leaseId, "SIG$signal must leave the old lease for the watchdog")
                        assertEquals(lease.turnClock, after.turnClock, "SIG$signal must leave the old lease for the watchdog")
                    }
                    assertIs<AgentState.ToolPending>(database.stateAtHead(inFlight), old.log())
                    listOf(waiting, inFlight, completed, stopped)
                }
            }
        }

        model.recovering = true
        RecoveryBackendProcess(stack, namespace, prefix, File(scratch, "new.log")).use { replacement ->
            val baseUrl = replacement.awaitReady()
            withTrackOneCloudTestDaemon(baseUrl, null, daemonId, daemonToken, handleOperation = tool) {
                // No frontend commands at all on the replacement. Read only from the durable stores.
                try {
                    withTimeout(20.seconds) {
                        awaitCondition {
                            listOf(waiting, inFlight).all { database.hasFinalAnswer(it) && turns.getTurnState(it) == TurnState.NotActive }
                        }
                    }
                } catch (failure: CancellationException) {
                    throw AssertionError("Replacement did not recover both turns:\n${replacement.log()}", failure)
                }
                assertFalse(database.hasFinalAnswer(stopped), "Explicitly stopped work must not resume")
                assertTrue(database.hasFinalAnswer(completed))
                assertEquals(1, model.requests(CompletedPrompt).size)
                assertEquals(1, model.requests(StoppedPrompt).size)
                assertEquals(2, model.requests(ModelPrompt).size)
                val toolRequests = model.requests(ToolPrompt)
                assertEquals(2, toolRequests.size)
                assertTrue(toolRequests.last().contains("tool execution interrupted before completion"), toolRequests.last())
                assertEquals(1, executions.get(), "The dispatched tool must never be executed a second time")
                for ((id, turnId) in activeTurnIds) {
                    val storage = PostgresAgentStorage.open(database, id)
                    val index = storage.latestIndex()
                    assertEquals(turnId, storage.getSettingsAt(index).turnId)
                    assertEquals(1, storage.getCommitsIn(0..index, setOf(AgentCommitType.UserMessage)).size)
                }
                val storage = PostgresAgentStorage.open(database, inFlight)
                val completion = assertIs<StableCommandExecution>(
                    storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.ToolCommandExecution)).single().commit,
                )
                assertEquals(ToolCallId, completion.callId)
                assertIs<StableCommandExecutionResult.Failure>(completion.result)
            }
            replacement.signal("TERM")
        }
    } finally {
        model.stop()
    }
}

private suspend fun PostgresDatabase.hasFinalAnswer(id: AgentId): Boolean {
    val storage = PostgresAgentStorage.open(this, id)
    return storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.AssistantMessageFinal)).isNotEmpty()
}

private suspend fun PostgresDatabase.stateAtHead(id: AgentId): AgentState {
    val storage = PostgresAgentStorage.open(this, id)
    val frontier = storage.currentMainTrackFrontier()
    return storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
}

private suspend fun awaitCondition(condition: suspend () -> Boolean) {
    while (!condition()) delay(25)
}

private class ShutdownModelEndpoint {
    private val requests = CopyOnWriteArrayList<String>()
    private val release = CompletableDeferred<Unit>()
    val waitingRequest = CompletableDeferred<Unit>()
    val stoppedRequest = CompletableDeferred<Unit>()
    @Volatile var recovering = false

    private val server = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
        routing {
            get("/models") { call.respondText("""{"models":[]}""", ContentType.Application.Json) }
            post("/responses") {
                val request = call.receiveText()
                requests.add(request)
                val prompt = listOf(CompletedPrompt, StoppedPrompt, ModelPrompt, ToolPrompt).single { it in request }
                if (!recovering && (prompt == ModelPrompt || prompt == StoppedPrompt)) {
                    call.respondTextWriter(ContentType.Text.EventStream) {
                        write(": waiting\n\n")
                        if (prompt == ModelPrompt) {
                            val commentary = ResponseItem.Message(
                                id = ResponseItemId("item-commentary"),
                                role = MessageRole.Assistant,
                                content = listOf(ContentItem.OutputText("working on it")),
                                phase = MessagePhase.Commentary,
                            )
                            val event = Json.encodeToString<ResponsesStreamEvent>(ResponsesStreamEvent.OutputItemDone(0, commentary))
                            write("event: response.output_item.done\ndata: $event\n\n")
                        }
                        flush()
                        (if (prompt == ModelPrompt) waitingRequest else stoppedRequest).complete(Unit)
                        release.await()
                    }
                } else {
                    val tool = !recovering && prompt == ToolPrompt
                    val item = if (tool) {
                        ResponseItem.FunctionCall(
                            id = ResponseItemId("item-$prompt"),
                            name = UnifiedExecTools.SpawnTerminalName,
                            arguments = """{"cmd":"echo never-executed-on-a-real-shell","name":"Unknown result","timeout":5}""",
                            callId = ToolCallId,
                        )
                    } else {
                        ResponseItem.Message(
                            id = ResponseItemId("item-$prompt"),
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("finished $prompt")),
                            phase = MessagePhase.FinalAnswer,
                        )
                    }
                    val done = Json.encodeToString<ResponsesStreamEvent>(ResponsesStreamEvent.OutputItemDone(0, item))
                    val complete = Json.encodeToString<ResponsesStreamEvent>(
                        ResponsesStreamEvent.Completed(Response(id = "response-$prompt", endTurn = !tool)),
                    )
                    call.respondText(
                        "event: response.output_item.done\ndata: $done\n\nevent: response.completed\ndata: $complete\n\n",
                        ContentType.Text.EventStream,
                    )
                }
            }
        }
    }
    lateinit var url: String
        private set

    suspend fun start() {
        server.startSuspend()
        url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
    }

    fun requests(prompt: String): List<String> = requests.filter { prompt in it }

    suspend fun stop() {
        release.complete(Unit)
        withContext(NonCancellable) { server.stopSuspend(0, 2_000) }
    }
}

private class RecoveryBackendProcess(
    stack: ManagedTwoPieceStack,
    schema: String,
    prefix: String,
    private val output: File,
) : AutoCloseable {
    private val process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").absolutePath,
        "-XX:ActiveProcessorCount=2", "-cp", checkNotNull(System.getProperty("kodex.test.backend-classpath")),
        "io.github.stream29.kodex.app.cloudbackend.CloudBackendMainKt", "serve", "--insecure-http",
        "--host", "127.0.0.1", "--port", "0",
        "--pg-host", stack.pgHost, "--pg-port", stack.pgPort.toString(), "--pg-database", stack.pgDb,
        "--pg-user", stack.pgUser, "--pg-schema", schema,
        "--redis-uri", stack.redisUri, "--turn-key-prefix", prefix, "--command-admission-namespace", schema,
        "--turn-lease-ttl-ms", LeaseTtlMs.toString(), "--turn-watchdog-interval-ms", "100",
    ).apply {
        directory(output.parentFile)
        environment().keys.removeIf { it.startsWith("KODEX_") }
        environment()["KODEX_PG_PASSWORD"] = stack.pgPassword
        redirectErrorStream(true)
        redirectOutput(output)
    }.start()

    fun log(): String = output.readText()

    suspend fun awaitReady(): String = withTimeout(20.seconds) {
        val listening = Regex("""kodex-cloud-backend listening on (http://127\.0\.0\.1:\d+)""")
        var url: String? = null
        HttpClient(CIO).use { client ->
            awaitCondition {
                check(process.isAlive) { "Backend exited before becoming ready:\n${log()}" }
                url = listening.find(log())?.groupValues?.get(1)
                url?.let { client.get("$it/readyz").status == HttpStatusCode.OK } == true
            }
        }
        checkNotNull(url)
    }

    fun signal(signal: String) {
        val kill = ProcessBuilder("kill", "-$signal", process.pid().toString()).start()
        check(kill.waitFor(5, TimeUnit.SECONDS) && kill.exitValue() == 0) { "Could not send SIG$signal" }
        check(process.waitFor(15, TimeUnit.SECONDS)) { "SIG$signal did not stop backend:\n${log()}" }
        assertEquals(if (signal == "TERM") 143 else 137, process.exitValue(), log())
    }

    override fun close() {
        if (process.isAlive) {
            process.destroyForcibly()
            check(process.waitFor(5, TimeUnit.SECONDS)) { "Backend process did not exit" }
        }
    }
}
