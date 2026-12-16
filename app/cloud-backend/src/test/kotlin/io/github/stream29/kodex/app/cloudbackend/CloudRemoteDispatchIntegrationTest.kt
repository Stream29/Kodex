@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlinx.serialization.json.jsonArray

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.channels.Channel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import org.jetbrains.exposed.v1.core.VarCharColumnType
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DiscoveredContextFile
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.DirectoryEntry
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.TerminalReportRequest
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlock
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.contentType
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Clock

internal typealias Stage404PgEnv = CloudTestPostgres

private val Stage404Json = Json { ignoreUnknownKeys = true }

internal data class Stage404ServerContext(
    val lease: IsolatedCloudStorageLease,
    val database: PostgresDatabase,
    val tokenStore: PostgresDeviceTokenStore,
    val services: BackendServices,
    val handle: CloudBackendHandle,
    val httpClient: HttpClient,
    val baseHttp: String,
    val baseWs: String,
)

private val Stage404TestShell = ResolvedShellSpec(
    name = "bash",
    kind = ShellKind.Bash,
    baseKind = ShellKind.Bash,
    baseExecutable = "/bin/bash",
    baseLogin = true,
)

internal suspend fun <T> AgentCliCredentialRegistry.withTestCliToken(
    host: AgentCliHostKey,
    block: suspend (String) -> T,
): T {
    val credential = issue(host)
    return try {
        block(credential.plaintextToken)
    } finally {
        withContext(NonCancellable) { revokeByCredentialId(credential.credentialId) }
    }
}

internal suspend fun withStage404LiveServerLease(
    adminPool: CloudPostgresAdminPool? = null,
    sharedRedis: CloudSharedRedisFixture? = null,
    postgres: Stage404PgEnv? = null,
    hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(),
    useRedisTurns: Boolean = false,
    enableReadOnlyPool: Boolean = true,
    protocolVersion: String = TestBusinessProtocolVersion,
    createClient: () -> OpenAiClient = {
        mockOpenAiClient {
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
        }
    },
    block: suspend (Stage404ServerContext) -> Unit,
) {
    val resolvedPg = adminPool?.postgres ?: postgres ?: requireCloudTestPostgres()
    val servicesEnv = CloudTestServices.fromEnvironment()
    withIsolatedCloudStorage(
        adminPool = adminPool,
        sharedRedis = sharedRedis,
        services = if (adminPool == null && postgres == null) servicesEnv else null,
        prefix = "stage404",
        enableReadOnlyPool = enableReadOnlyPool,
        maxAppPoolSize = 6,
        maxReadOnlyPoolSize = 2,
        tempDirPrefix = "kodex-stage404-",
    ) { lease ->
        check(lease.postgres == resolvedPg)
        val database = lease.database
        val sharedRedisClient = lease.redis
        val tempRoot = lease.tempDir
        val tokenStore = PostgresDeviceTokenStore(database)
        val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher, sharedRedis = sharedRedisClient)
        val turnStore = RedisTurnStore(
            client = sharedRedisClient,
            keyPrefix = lease.turnKeyPrefix,
            wakeupStreamKey = lease.wakeupStreamKey,
            leaseTtlMs = 60_000,
        )
        val redisWakeups = if (useRedisTurns) {
            RedisTurnWakeups(
                sharedClient = sharedRedisClient,
                streamKey = lease.wakeupStreamKey,
                consumerGroup = lease.wakeupConsumerGroup,
            )
        } else {
            null
        }
        try {
            val settings = PostgresUnifiedSettingsPersistence(database, sharedRedisClient, lease.commandAdmissionNamespace)
            withBackendServicesWithPersistence(
                defaults = defaultBackendSettings().copy(
                    sessionTitle = SessionTitleSettings(),
                    newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model"))),
                ),
                providerRepository = cloudTestProviderRepository(),
                createLoginClient = { StubOpenAiLoginClient },
                createClient = createClient,
                turnStore = turnStore,
                settingsPersistence = settings,
                mcpRuntime = environmentBridge.cloudMcpRuntime(tokenStore, settings),
                createPersistence = { owner, deps, admission ->
                    createPostgresBackendPersistence(
                        owner = owner,
                        database = database,
                        dependencies = deps,
                        checkAdmission = admission,
                        environmentBridge = environmentBridge,
                    )
                },
            ) { services ->
                val serverConfig = lease.namespaces.serverConfig(
                    host = "127.0.0.1",
                    port = 0,
                    insecureHttp = true,
                    environmentHub = hubConfig,
                )
                withCloudBackendServer(
                    protocolVersion = protocolVersion,
                    config = serverConfig,
                    database = database,
                    tokenStore = tokenStore,
                    services = services,
                    checkRedisReady = { sharedRedisClient.ping() },
                    turnStore = turnStore,
                    turnWakeupSource = redisWakeups?.asTurnWakeupSource(),
                    environmentBridge = environmentBridge,
                    sharedRedis = sharedRedisClient,
                ) { handle ->
                    val baseHttp = "http://127.0.0.1:${handle.boundPort}"
                    val baseWs = "ws://127.0.0.1:${handle.boundPort}"
                    val httpClient = HttpClient(CIO) {
                        followRedirects = false
                        install(WebSockets)
                    }
                    try {
                        block(
                            Stage404ServerContext(
                                lease = lease,
                                database = database,
                                tokenStore = tokenStore,
                                services = services,
                                handle = handle,
                                httpClient = httpClient,
                                baseHttp = baseHttp,
                                baseWs = baseWs,
                            ),
                        )
                    } finally {
                        httpClient.close()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                redisWakeups?.close()
                turnStore.close()
            }
        }
    }
}

internal suspend fun withStage404LiveServer(
    env: Stage404PgEnv,
    hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(),
    enableTurnWakeups: Boolean = false,
    protocolVersion: String = TestBusinessProtocolVersion,
    adminPool: CloudPostgresAdminPool? = null,
    sharedRedis: CloudSharedRedisFixture? = null,
    enableReadOnlyPool: Boolean = true,
    createClient: () -> OpenAiClient = {
        mockOpenAiClient {
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
        }
    },
    block: suspend (
        database: PostgresDatabase,
        tokenStore: PostgresDeviceTokenStore,
        services: BackendServices,
        handle: CloudBackendHandle,
        httpClient: HttpClient,
        baseHttp: String,
        baseWs: String,
    ) -> Unit,
) {
    withStage404LiveServerLease(
        adminPool = adminPool,
        sharedRedis = sharedRedis,
        postgres = env,
        hubConfig = hubConfig,
        useRedisTurns = enableTurnWakeups,
        enableReadOnlyPool = enableReadOnlyPool,
        protocolVersion = protocolVersion,
        createClient = createClient,
    ) { ctx ->
        block(ctx.database, ctx.tokenStore, ctx.services, ctx.handle, ctx.httpClient, ctx.baseHttp, ctx.baseWs)
    }
}

private suspend fun DefaultClientWebSocketSession.sendControlFrame(frame: EnvironmentControlFrame) {
    send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)))
}

private suspend fun DefaultClientWebSocketSession.receiveNextControlFrameUnbounded(): EnvironmentControlFrame {
    while (true) {
        val frame = incoming.receive()
        if (frame is Frame.Text) {
            return EnvironmentControlJson.decodeFromString(
                EnvironmentControlFrame.serializer(),
                frame.readText(),
            )
        }
    }
}

private suspend fun DefaultClientWebSocketSession.receiveControlFrame(timeoutMs: Long = 5_000L): EnvironmentControlFrame =
    withTimeout(timeoutMs) { receiveNextControlFrameUnbounded() }

private suspend fun DefaultClientWebSocketSession.receiveNextNonHeartbeatFrame(
    timeoutMs: Long = 5_000L,
): EnvironmentControlFrame = withTimeout(timeoutMs) {
    while (true) {
        val frame = receiveNextControlFrameUnbounded()
        if (frame !is EnvironmentControlFrame.Heartbeat) {
            return@withTimeout frame
        }
    }
    @Suppress("UNREACHABLE_CODE")
    error("Unreachable")
}

private suspend fun DefaultClientWebSocketSession.receiveNextNonHeartbeatFrameOrNull(
    timeoutMs: Long = 250L,
): EnvironmentControlFrame? = withTimeoutOrNull(timeoutMs) {
    while (true) {
        val frame = receiveNextControlFrameUnbounded()
        if (frame !is EnvironmentControlFrame.Heartbeat) {
            return@withTimeoutOrNull frame
        }
    }
    @Suppress("UNREACHABLE_CODE")
    null
}

private suspend fun connectAgentAndWelcome(
    httpClient: HttpClient,
    baseWs: String,
    token: String,
    hello: EnvironmentControlFrame.AgentHello,
    consumeInitialEmptyStdioSync: Boolean = true,
): Pair<DefaultClientWebSocketSession, EnvironmentControlFrame.BackendWelcome> {
    val socket = httpClient.webSocketSession(
        urlString = "$baseWs$AgentConnectWebSocketPath",
        block = { header(HttpHeaders.Authorization, "Bearer $token") },
    )
    socket.sendControlFrame(hello)
    val reply = socket.receiveControlFrame()
    val welcome = assertIs<EnvironmentControlFrame.BackendWelcome>(reply)
    if (consumeInitialEmptyStdioSync) {
        val sync = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(socket.receiveNextNonHeartbeatFrame())
        assertEquals(welcome.connectionGeneration, sync.generation)
        assertTrue(sync.servers.isEmpty())
    }
    return socket to welcome
}

private suspend fun DefaultClientWebSocketSession.replyToDirectoryValidation(
    expectedPath: String,
    result: EnvironmentOperationResult.FileStat,
) {
    val call = assertIs<EnvironmentControlFrame.DispatchCall>(receiveNextNonHeartbeatFrame())
    assertEquals(EnvironmentOperation.StatFile(expectedPath), call.operation)
    assertTrue(call.injectedEnv.isEmpty())
    sendControlFrame(
        EnvironmentControlFrame.CallResult(
            callId = call.callId,
            generation = call.generation,
            outcome = EnvironmentCallOutcome.Succeeded(result),
        ),
    )
}

private suspend fun <T> DefaultClientWebSocketSession.withDirectoryValidation(
    expectedPath: String,
    result: EnvironmentOperationResult.FileStat,
    request: suspend () -> T,
): T = coroutineScope {
    val response = async { request() }
    replyToDirectoryValidation(expectedPath, result)
    response.await()
}

val cloudRemoteDispatchUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("formatRemoteCallFailureForAgent explicitly distinguishes FAILED_NOT_DISPATCHED vs FAILED_DISCONNECTED_UNKNOWN_OUTCOME") {
        val envId = EnvironmentId("env-unit-1")

        for (reason in NotDispatchedReason.entries) {
            val state = RemoteCallState.FailedNotDispatched(reason = reason, message = "reason=$reason")
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertFalse(state.sideEffectsPossible)
            assertTrue(msg.contains("FAILED_NOT_DISPATCHED"), "Missing FAILED_NOT_DISPATCHED in: $msg")
            assertTrue(msg.contains("no side effects occurred"), "Missing no-side-effects assurance in: $msg")
            assertTrue(msg.contains(envId.value))
        }

        for (reason in DisconnectReason.entries) {
            val state = RemoteCallState.FailedDisconnectedUnknownOutcome(
                generation = ConnectionGeneration(3L),
                reason = reason,
                message = "dropped",
            )
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue(state.sideEffectsPossible)
            assertTrue(msg.contains("FAILED_DISCONNECTED_UNKNOWN_OUTCOME"), "Missing code in: $msg")
            assertTrue(msg.contains("generation 3"), "Missing generation in: $msg")
            assertTrue(msg.contains("side effects MAY have occurred"), "Missing side-effect warning in: $msg")
            assertTrue(msg.contains(reason.name), "Missing reason in: $msg")
        }

        val toolErr = formatRemoteCallFailureForAgent(
            envId,
            RemoteCallState.FailedToolError(message = "patch conflict", code = "PATCH_FAILED"),
        )
        assertTrue(toolErr.contains("FAILED_TOOL_ERROR") && toolErr.contains("PATCH_FAILED"))

        val cancelled = formatRemoteCallFailureForAgent(
            envId,
            RemoteCallState.CancelledByBackend(reason = "user aborted"),
        )
        assertTrue(cancelled.contains("CANCELLED_BY_BACKEND") && cancelled.contains("user aborted"))
    }

    test("EnvironmentHubConfig validation and CLI role/env subcommands work without Docker") {
        val defaults = EnvironmentHubConfig()
        assertEquals(15_000L, defaults.heartbeatIntervalMillis)
        assertEquals(40_000L, defaults.deadTimeoutMillis)
        assertEquals(900L, defaults.agentCliTokenTtlSeconds)

        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(heartbeatIntervalMillis = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(heartbeatIntervalMillis = 500L, deadTimeoutMillis = 500L)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(agentCliTokenTtlSeconds = -1L)
        }

        assertEquals(TokenRole.FrontendClient, parseCliTokenRole("frontend"))
        assertEquals(TokenRole.FrontendClient, parseCliTokenRole("FrontendClient"))
        assertEquals(TokenRole.EnvironmentAgent, parseCliTokenRole("agent"))
        assertEquals(TokenRole.EnvironmentAgent, parseCliTokenRole("ENVIRONMENTAGENT"))
        assertFailsWith<IllegalArgumentException> { parseCliTokenRole("agentcli") }
        assertFailsWith<IllegalArgumentException> { parseCliTokenRole("admin") }

        val cli = buildCloudBackendCli()
        val subcommandNames = cli.registeredSubcommandNames().toSet()
        assertTrue("token" in subcommandNames)
        assertTrue("env" in subcommandNames)
    }

    test("B1a pre-decode identifies mismatched protocolVersion on legacy AgentHello with removed capabilities") {
        assertEquals(
            "0.14.2",
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"agent_hello","protocolVersion":"0.14.2","capabilities":{"maxFrameBytes":16777216,"maxConcurrentCalls":32}}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertEquals(
            "5",
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"agent_hello","protocolVersion":5,"capabilities":{}}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertNull(
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"agent_hello","protocolVersion":"0.15.0","capabilities":{}}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertNull(
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"heartbeat","protocolVersion":"0.14.2"}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertNull(mismatchedAgentHelloProtocolVersion("not-json", expectedProtocolVersion = "0.15.0"))
    }

    test("B2 AgentSessionOutgoing prioritizes coalesced heartbeats, enforces binary ACP backpressure/tail-barrier/sealing/anti-starvation, and reclaims quota on drain/urgent/close") {
        val gen = ConnectionGeneration(7L)
        val outgoing = AgentSessionOutgoing(
            generation = gen,
            controlMaxBytes = 1024L,
            acpDataMaxFrames = 2,
            acpDataMaxBytes = 1024L,
        )

        // 1. Coalesced heartbeat slot preempts both controlOutgoing and acpDataOutgoing without blocking.
        val dispatch1 = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-1"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/work"),
        )
        val acpWire1 = encodeAcpBinaryFrame(gen, "b-1", AcpBinaryEncoding.Identity, "aaa".encodeToByteArray())
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(dispatch1))
        assertTrue(outgoing.sendAcpBinaryFrame("b-1", acpWire1))
        assertEquals(acpWire1.size.toLong(), outgoing.acpDataQueuedBytesForTest())
        assertEquals(1, outgoing.acpDataQueuedFramesForTest())
        outgoing.requestHeartbeat(100L)
        outgoing.requestHeartbeat(250L)

        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.Heartbeat(gen, 250L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(dispatch1), outgoing.nextItemOrNull())
        val firstAcp = assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull())
        assertEquals("b-1", firstAcp.bridgeId)
        assertTrue(firstAcp.frame.fin)
        assertContentEquals(acpWire1, firstAcp.frame.data)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertEquals(0, outgoing.acpDataQueuedFramesForTest())

        // 2. McpStdioConfigSync -> McpCallTool order + sync coalescing even under saturated control budget.
        val largeDispatch = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-large"),
            generation = gen,
            operation = EnvironmentOperation.ApplyPatch(workingDirectory = "/work", patch = "p".repeat(1200)),
        )
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(largeDispatch))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 2L, mapOf("s" to StdioMcpSpec("old")))))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 3L, mapOf("s" to StdioMcpSpec("new")))))
        assertEquals(OutboundWsItem.Control(largeDispatch), outgoing.nextItemOrNull())

        val mcpCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-mcp"),
            generation = gen,
            operation = EnvironmentOperation.McpCallTool("s", "echo", buildJsonObject {}),
        )
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(mcpCall))
        val syncFrame = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(
            assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull()).frame,
        )
        assertEquals(3L, syncFrame.revision)
        assertEquals("new", syncFrame.servers.getValue("s").command)
        assertEquals(OutboundWsItem.Control(mcpCall), outgoing.nextItemOrNull())

        // 3. ACP bounded backpressure, normal AcpBridgeClose tail barrier (even when full), bridge sealing,
        //    anti-starvation, and urgent close preemption with quota reclamation.
        coroutineScope {
            val chunkA = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "A".encodeToByteArray())
            val chunkB = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "B".encodeToByteArray())
            val chunkC = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "C".encodeToByteArray())
            assertTrue(outgoing.sendAcpBinaryFrame("b-2", chunkA))
            assertTrue(outgoing.sendAcpBinaryFrame("b-2", chunkB))

            val blockedChunk = async { outgoing.sendAcpBinaryFrame("b-2", chunkC) }
            delay(20.milliseconds)
            assertFalse(blockedChunk.isCompleted, "3rd ACP chunk must wait for acpDataOutgoing capacity")

            val poppedA = assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull())
            assertContentEquals(chunkA, poppedA.frame.data)
            assertTrue(withTimeout(2.seconds) { blockedChunk.await() })

            // Queue is currently full (2/2 frames); normal close barrier must STILL queue at acpData tail
            // and seal b-2 so no further chunk can be admitted after the barrier.
            val normalClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-2")
            val barrierUtf8Bytes = EnvironmentControlJson
                .encodeToString(EnvironmentControlFrame.serializer(), normalClose)
                .encodeToByteArray().size.toLong()
            assertTrue(outgoing.enqueueAcpCloseBarrier(normalClose))
            assertEquals(chunkB.size.toLong() + chunkC.size.toLong() + barrierUtf8Bytes, outgoing.acpDataQueuedBytesForTest())
            assertFalse(outgoing.sendAcpBinaryFrame("b-2", encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "LATE".encodeToByteArray())))

            // Queue 9 control frames while ACP frames are pending -> anti-starvation yields an ACP frame after 8 controls.
            val burstControl = List(9) { idx ->
                EnvironmentControlFrame.DispatchCall(
                    callId = ExecutionCallId("burst-$idx"),
                    generation = gen,
                    operation = EnvironmentOperation.StatFile("/work/$idx"),
                )
            }
            burstControl.forEach { assertTrue(outgoing.enqueuePriorityControl(it)) }

            val drained = List(12) { checkNotNull(outgoing.nextItemOrNull()) }
            for (i in 0 until 8) {
                assertEquals(OutboundWsItem.Control(burstControl[i]), drained[i])
            }
            assertContentEquals(chunkB, assertIs<OutboundWsItem.AcpData>(drained[8]).frame.data, "Anti-starvation must serve ACP after 8 consecutive control writes")
            assertEquals(OutboundWsItem.Control(burstControl[8]), drained[9])
            assertContentEquals(chunkC, assertIs<OutboundWsItem.AcpData>(drained[10]).frame.data)
            val barrierItem = assertIs<OutboundWsItem.AcpCloseBarrier>(drained[11])
            assertEquals(normalClose, barrierItem.controlFrame, "Normal AcpBridgeClose must not overtake earlier ACP chunks")
            assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
            assertEquals(0, outgoing.acpDataQueuedFramesForTest())

            // Urgent close on controlOutgoing preempts queued ACP chunks and discards unsent data for the failed bridge,
            // while preserving queued chunks for healthy sibling bridges.
            val failedChunk = encodeAcpBinaryFrame(gen, "b-3", AcpBinaryEncoding.Identity, "D".encodeToByteArray())
            val siblingChunk = encodeAcpBinaryFrame(gen, "b-4", AcpBinaryEncoding.Identity, "E".encodeToByteArray())
            val urgentClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-3")
            assertTrue(outgoing.sendAcpBinaryFrame("b-3", failedChunk))
            assertTrue(outgoing.sendAcpBinaryFrame("b-4", siblingChunk))
            assertTrue(outgoing.enqueueUrgentAcpClose(urgentClose))
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertEquals(OutboundWsItem.Control(urgentClose), outgoing.nextItemOrNull())
            assertContentEquals(siblingChunk, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
            assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        }

        // 4. closeAndCollectUnsentCallIds returns only DispatchCalls still queued when closed and clears all quotas.
        val sentCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-popped"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/sent"),
        )
        val unsentCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-unsent"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/unsent"),
        )
        assertTrue(outgoing.enqueuePriorityControl(sentCall))
        assertTrue(outgoing.enqueuePriorityControl(unsentCall))
        assertEquals(OutboundWsItem.Control(sentCall), outgoing.nextItemOrNull())
        val unsent = outgoing.closeAndCollectUnsentCallIds()
        assertEquals(setOf(unsentCall.callId), unsent)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertNull(outgoing.nextItemOrNull())
    }
}

val cloudRemoteDispatchIntegrationTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }
    val dispatchModels = listOf(CloudTurnTestModel, OpenAiModelId("switched-model"), OpenAiModelId("peer-model"))

    suspend fun withLiveServer(
        hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(),
        enableTurnWakeups: Boolean = false,
        enableReadOnlyPool: Boolean = false,
        createClient: () -> OpenAiClient = { mockCloudTurnClient(dispatchModels) },
        block: suspend (
            database: PostgresDatabase,
            tokenStore: PostgresDeviceTokenStore,
            services: BackendServices,
            handle: CloudBackendHandle,
            httpClient: HttpClient,
            baseHttp: String,
            baseWs: String,
        ) -> Unit,
    ) = withStage404LiveServer(
        env = adminPool().postgres,
        hubConfig = hubConfig,
        enableTurnWakeups = enableTurnWakeups,
        adminPool = adminPool(),
        sharedRedis = sharedRedis(),
        enableReadOnlyPool = enableReadOnlyPool,
        createClient = createClient,
    ) { database, tokens, services, handle, http, baseHttp, baseWs ->
        if (enableTurnWakeups) {
            // The provider initially publishes its built-in fallback while the mock catalog loads.
            services.global.getProviderCatalogsFlow().first { catalogs ->
                val models = catalogs.singleOrNull()?.baseModels.orEmpty()
                dispatchModels.all { expected -> models.any { it.slug == expected } }
            }
        }
        block(database, tokens, services, handle, http, baseHttp, baseWs)
    }

    test("a connected daemon reports invalid roots as failures and scan limits as partial results") {
        withTimeout(30.seconds) {
            withLiveServer { _, tokens, _, handle, http, baseHttp, _ ->
                val id = EnvironmentId("context-error-daemon")
                val token = tokens.createToken("context-error", TokenRole.EnvironmentAgent, id)
                withTrackOneCloudTestDaemon(baseHttp, handle, id, token.plaintextToken, httpClient = http,
                    handleOperation = { operation ->
                        if (operation is EnvironmentOperation.ScanEnvironmentContext) {
                            if (operation.workingDirectory == "/invalid") error("Invalid context root")
                            EnvironmentOperationResult.EnvironmentContextScanned(
                                operation.workingDirectory,
                                listOf(DiscoveredContextFile("/AGENTS.md", "user", "agents_md", "rules")),
                                truncated = true,
                            )
                        } else null
                    },
                ) {
                    val bridge = CloudEnvironmentRuntimeBridge(initialHub = handle.environmentHub)
                    val failure = assertFailsWith<IllegalStateException> {
                        bridge.provideRemoteContext(AgentId(0), AgentCwd(id.value, "/invalid"), AgentContextSourceSettings())
                    }
                    assertTrue("Invalid context root" in failure.message.orEmpty(), failure.message)
                    val partial = assertIs<RemoteContextScan.Available>(
                        bridge.provideRemoteContext(AgentId(0), AgentCwd(id.value, "/limited"), AgentContextSourceSettings()),
                    )
                    assertTrue(partial.truncated)
                    assertEquals("rules", partial.documents.single().content)
                }
            }
        }
    }

    test("agent config validates on the chosen daemon, commits canonical paths and retires its old terminal") {
        withTimeout(40.seconds) {
            withLiveServer(enableTurnWakeups = true) { _, tokens, services, handle, http, baseHttp, _ ->
                val a = EnvironmentId("config-a")
                val b = EnvironmentId("config-b")
                val tokenA = tokens.createToken("config-a", TokenRole.EnvironmentAgent, a)
                val tokenB = tokens.createToken("config-b", TokenRole.EnvironmentAgent, b)
                val operator = tokens.createToken("config-operator", TokenRole.FrontendClient)
                val cli = TestCloudCliCommands(http, baseHttp, operator.plaintextToken)
                val killed = CompletableDeferred<EnvironmentOperation.KillTerminal>()
                withTrackOneCloudTestDaemon(baseHttp, handle, a, tokenA.plaintextToken, httpClient = http,
                    handleOperation = { operation ->
                        when (operation) {
                            is EnvironmentOperation.StatFile -> {
                                val resolved = mapOf("/start" to "/start", "/start/child" to "/canonical/child",
                                    "/absolute" to "/absolute", "~" to "/home/a")[operation.path]
                                resolved?.let(::fixtureDirectoryStat) ?: fixtureMissingStat(operation.path)
                            }
                            is EnvironmentOperation.SpawnTerminal -> {
                                assertEquals("/home/a", operation.workingDirectory)
                                EnvironmentOperationResult.SpawnTerminalStarted
                            }
                            is EnvironmentOperation.KillTerminal -> {
                                killed.complete(operation)
                                EnvironmentOperationResult.KillTerminalAccepted
                            }
                            else -> null
                        }
                    },
                ) {
                    val id = assertIs<SessionSpawnResult.Created>(
                        services.global.spawnSession(SessionSpawnRequest(
                            AgentCwd(a.value, "/start"),
                            AgentProviderSelection.Responses(checkNotNull(services.providerStore.defaultLlmProviderId()), CloudTurnTestModel),
                        )),
                    ).rootAgentId
                    val owner = services.sessionRepository.open(id)
                    val storage = assertIs<PostgresAgentStorage>(owner.storage)
                    val turns = services.sessionRepository.turnStore
                    suspend fun set(cwd: String) = cli.run("agent", "config", "set", "--agent", id.value.toString(), "--cwd", cwd)
                    suspend fun assertRejected(cwd: String, code: String) {
                        val head = storage.currentHead()
                        val controls = turns.listControlsWithVersion(id)
                        val result = set(cwd)
                        assertEquals(1, result.exitCode)
                        assertTrue(code in result.body)
                        assertEquals(head, storage.currentHead())
                        assertEquals(controls, turns.listControlsWithVersion(id))
                    }
                    suspend fun apply(cwd: String, expected: AgentCwd) {
                        val reply = set(cwd)
                        assertEquals(HttpStatusCode.Accepted, reply.status, reply.body)
                        while (storage.getWorkspace() != expected) delay(10.milliseconds)
                    }
                    val envAName = "Cloud test daemon ${a.value}"
                    val envBName = "Cloud test daemon ${b.value}"
                    apply("child", AgentCwd(a.value, "/canonical/child"))
                    apply("~", AgentCwd(a.value, "/home/a"))
                    assertRejected("missing-env:/absolute", "InvalidWorkspace")
                    assertRejected("$envAName:/missing", "InvalidWorkspace")
                    withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http) { }
                    services.global.getEnvironmentsFlow().first { list -> list.any {
                        it.environmentId == b && it.status == EnvironmentStatus.Offline
                    } }
                    assertRejected("$envBName:/new", "TargetUnavailable")
                    val exec = assertNotNull(owner.runtime.spawnTerminalClient)
                    val started = exec.spawnTerminal(
                        SpawnTerminalArguments(
                            "printf ok", "Check daemon", timeout = 0, notifyOnExit = false,
                        ),
                        EnvironmentTerminalRef.random(),
                        UUID.randomUUID().toString(),
                    )
                    withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http,
                        handleOperation = { op ->
                            if (op is EnvironmentOperation.StatFile)
                                if (op.path == "~/new") fixtureDirectoryStat("/home/b/new") else fixtureMissingStat(op.path)
                            else null
                        },
                    ) {
                        assertRejected("$envBName:child", "InvalidWorkspace")
                        apply("$envBName:~/new", AgentCwd(b.value, "/home/b/new"))
                        assertEquals(started.terminalId, killed.await().terminalId)
                        val store = checkNotNull(handle.environmentHub.terminalStore)
                        assertEquals(TerminalLifecycle.Killed, store.observe(started.terminalId)
                            .first { it?.lifecycle != TerminalLifecycle.Running }?.lifecycle)
                        assertTrue(services.global.revokeEnvironment(a))
                        assertRejected("$envAName:/start", "TargetUnavailable")
                    }
                }
            }
        }
    }

    test("root and child switch independently through agent config and A61; only root moves sidebar groups") {
        withTimeout(60.seconds) {
            withLiveServer(enableTurnWakeups = true) { _, tokens, services, handle, http, baseHttp, _ ->
                val a = EnvironmentId("ws-http-a")
                val b = EnvironmentId("ws-http-b")
                val feToken = tokens.createToken("ws-http-fe", TokenRole.FrontendClient)
                val tokenA = tokens.createToken("ws-http-a", TokenRole.EnvironmentAgent, a)
                val tokenB = tokens.createToken("ws-http-b", TokenRole.EnvironmentAgent, b)
                val sharedDir = "/shared/repo"
                val childDir = "/shared/repo/child"
                val dirs = setOf("/start", sharedDir, childDir)
                val spawnedOn = mutableListOf<String>()
                suspend fun handleWsOp(tag: String, op: EnvironmentOperation): EnvironmentOperationResult? = when (op) {
                    is EnvironmentOperation.StatFile ->
                        if (op.path in dirs) fixtureDirectoryStat(op.path)
                        else fixtureMissingStat(op.path, "/")
                    is EnvironmentOperation.ListDirectory -> {
                        assertTrue(op.directoriesOnly)
                        EnvironmentOperationResult.DirectoryEntries(
                            op.path.orEmpty(), "/", listOf(DirectoryEntry(childDir.substringAfterLast('/'), childDir, FileKind.Directory)),
                            truncated = false, totalCount = 1,
                        )
                    }
                    is EnvironmentOperation.SpawnTerminal -> {
                        spawnedOn += tag
                        EnvironmentOperationResult.SpawnTerminalStarted
                    }
                    is EnvironmentOperation.KillTerminal ->
                        EnvironmentOperationResult.KillTerminalAccepted
                    else -> null
                }
                withTrackOneCloudTestDaemon(baseHttp, handle, a, tokenA.plaintextToken, httpClient = http,
                    handleOperation = { op -> handleWsOp("A", op) },
                ) {
                    withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http,
                        handleOperation = { op -> handleWsOp("B", op) },
                    ) {
                        withTestBearerBusiness(baseHttp, feToken.plaintextToken) { ports ->
                            val created = ports.global.spawnTestSession(
                                sharedDir, a.value,
                                AgentProviderSelection.Responses(checkNotNull(services.providerStore.defaultLlmProviderId()), CloudTurnTestModel),
                            )
                            val initial = ports.agent.getWorkspace(created)
                            assertEquals(AgentCwd(a.value, sharedDir), initial)

                            // Start a live terminal on environment A; cross-env switch must retire it.
                            val owner = services.sessionRepository.open(created)
                            val execClient = assertIs<RemoteSpawnTerminalClient>(owner.runtime.spawnTerminalClient)
                            val termA = execClient.spawnTerminal(
                                SpawnTerminalArguments("cat", "ws-term-a", timeout = 0, notifyOnExit = false),
                                EnvironmentTerminalRef.random(),
                                UUID.randomUUID().toString(),
                            )
                            val termAId = termA.terminalId

                            // Same logical path across environment A -> B succeeds atomically and moves group.
                            suspend fun setCwd(id: AgentId, environment: EnvironmentId, path: String) {
                                val before = ports.turns.getHead(id)
                                val reply = TestCloudCliCommands(http, baseHttp, feToken.plaintextToken).run(
                                    "agent", "config", "set", "--agent", id.value.toString(),
                                    "--cwd", "Cloud test daemon ${environment.value}:$path",
                                )
                                assertEquals(HttpStatusCode.Accepted, reply.status, reply.body)
                                ports.turns.observeHead(id).first { it.headIndex > before.headIndex }
                            }
                            setCwd(created, b, sharedDir)
                            assertEquals(AgentCwd(b.value, sharedDir), ports.agent.getWorkspace(created))
                            val groups = ports.global.listSessionGroupHeads()
                            assertTrue(groups.any { it.environmentId == b.value && it.cwd == sharedDir })
                            assertFalse(groups.any { it.environmentId == a.value && it.cwd == sharedDir })
                            val store = checkNotNull(handle.environmentHub.terminalStore)
                            assertEquals(
                                TerminalLifecycle.Killed,
                                store.observe(termAId).first { it?.lifecycle != TerminalLifecycle.Running }?.lifecycle,
                            )
                            assertEquals(
                                BusinessErrorCode.SHELL_STDIN_CLOSED,
                                assertIs<BusinessCallFailure.Reported>(
                                    assertFailsWith<BusinessCallException> {
                                        ports.global.writeEnvironmentTerminal(
                                            termAId,
                                            EnvironmentTerminalWriteRequest("after-switch", closeInput = false),
                                        )
                                    }.failure,
                                ).error.code,
                            )

                            // Spawn on A while the root is on B; the token must bind to A, not the root's host.
                            val parentOwner = services.sessionRepository.open(created)
                            val registry = handle.environmentHub.agentCliRegistry
                            val turnStore = services.sessionRepository.turnStore
                            val parentLease = TurnLeaseId("workspace-spawn")
                            ports.turns.observeTurnState(created).first { it == io.github.stream29.kodex.agentturn.contract.TurnState.NotActive }
                            turnStore.startTurn(created, parentLease)
                            val spawned = try {
                                val parentHost = AgentCliHostKey(
                                    created, parentOwner.runtime.invocationId, b,
                                    checkNotNull(handle.environmentHub.activeGeneration(b)),
                                )
                                registry.withTestCliToken(parentHost) { token ->
                                    TestCloudCliCommands(http, baseHttp, token).run(
                                        "agent", "spawn", "--name", "worker", "--message", "child task",
                                        "--cwd", "Cloud test daemon ${a.value}:$sharedDir",
                                    ).spawnedSubagent()
                                }
                            } finally {
                                withContext(NonCancellable) { turnStore.releaseAndWake(created, parentLease) }
                            }
                            val childId = spawned.agentId
                            val childInitial = ports.agent.getWorkspace(childId)
                            assertEquals(AgentCwd(a.value, sharedDir), childInitial)
                            ports.turns.observeTurnState(childId).first { it == io.github.stream29.kodex.agentturn.contract.TurnState.NotActive }
                            val childOwner = checkNotNull(services.sessionRepository.openAgent(childId))
                            suspend fun host(environment: EnvironmentId) = AgentCliHostKey(
                                childId, childOwner.runtime.invocationId, environment,
                                checkNotNull(handle.environmentHub.activeGeneration(environment)),
                            )
                            val childLease = TurnLeaseId("workspace-credential-check")
                            turnStore.startTurn(childId, childLease)
                            try {
                                registry.withTestCliToken(host(a)) { correct ->
                                    registry.withTestCliToken(host(b)) { wrong ->
                                        withTestBearerBusiness(baseHttp, correct) { assertEquals(childInitial, it.agent.getWorkspace(childId)) }
                                        withTestBearerBusiness(baseHttp, wrong) {
                                            assertEquals(BusinessErrorCode.UNAUTHENTICATED,
                                                assertIs<BusinessCallFailure.Reported>(
                                                    assertFailsWith<BusinessCallException> { it.agent.getWorkspace(childId) }.failure,
                                                ).error.code)
                                        }
                                    }
                                }
                            } finally {
                                withContext(NonCancellable) { turnStore.releaseAndWake(childId, childLease) }
                            }
                            val childExec = assertIs<RemoteSpawnTerminalClient>(childOwner.runtime.spawnTerminalClient)
                            setCwd(childId, b, childDir)
                            assertEquals(AgentCwd(b.value, childDir), ports.agent.getWorkspace(childId))
                            assertEquals(AgentCwd(b.value, sharedDir), ports.agent.getWorkspace(created))
                            val childTerm = childExec.spawnTerminal(
                                SpawnTerminalArguments("cat", "child-terminal", timeout = 0, notifyOnExit = false),
                                EnvironmentTerminalRef.random(),
                                UUID.randomUUID().toString(),
                            )
                            assertEquals("B", spawnedOn.last())
                            assertEquals(b.value, store.get(childTerm.terminalId)?.environmentId)
                            assertEquals(listOf(b.value to sharedDir), ports.global.listSessionGroupHeads().map { it.environmentId to it.cwd })

                            val profile = ports.global.upsertAcpClientConfig(
                                null, "Workspace ACP", a.value, "fixture-acp", emptyList(), emptyMap(),
                            )
                            suspend fun switch(id: AgentId, workspace: AgentCwd) {
                                val before = ports.turns.getHead(id)
                                val command = io.github.stream29.kodex.rpc.models.TurnControlRequests.SwitchLlm(
                                    UUID.randomUUID().toString(), before.revertClock,
                                    io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target(
                                        workspace, io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget.Acp(profile.id),
                                    ),
                                )
                                assertEquals(command.commandId, ports.turns.switchLlm(id, command).commandId)
                                ports.turns.observeHead(id).first { it.headIndex > before.headIndex }
                                assertEquals(workspace, ports.agent.getWorkspace(id))
                            }
                            switch(created, AgentCwd(a.value, sharedDir))
                            assertEquals(AgentCwd(b.value, childDir), ports.agent.getWorkspace(childId))
                            switch(childId, AgentCwd(a.value, childDir))
                            assertEquals(listOf(a.value to sharedDir), ports.global.listSessionGroupHeads().map { it.environmentId to it.cwd })
                        }
                    }
                }
            }
        }
    }

    test("PG identity, startup gate, role-scoped token constraints, and environment revocation cascade") {
        withTimeout(60.seconds) {
            withIsolatedCloudStorage(adminPool(), sharedRedis(), prefix = "stage404") { lease ->
                val database = lease.database
                val store = PostgresDeviceTokenStore(database)
                val firstId = store.getBackendInstanceId()
                ensureKodexPostgresSchema(database)
                assertEquals(firstId, store.getBackendInstanceId())

                // Enforce role-to-environmentId binding invariants: EnvironmentAgent requires boundEnvironmentId;
                // FrontendClient may bind 1:1 to an enrolled EnvironmentId or stay unbound (pure frontend).
                assertFailsWith<IllegalArgumentException> {
                    store.createToken(label = "bad-agent", role = TokenRole.EnvironmentAgent, boundEnvironmentId = null)
                }

                val envId = EnvironmentId("env-pg-unit")
                val frontendTok = store.createToken(label = "fe", role = TokenRole.FrontendClient)
                val pairedFrontendTok = store.createToken(
                    label = "env-client-unit",
                    role = TokenRole.FrontendClient,
                    boundEnvironmentId = envId,
                )
                assertEquals(envId, pairedFrontendTok.record.boundEnvironmentId)
                val agentTok = store.createToken(
                    label = "ag",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envId,
                )
                val replicaId = UUID.randomUUID().toString()
                val cliRegistry = AgentCliCredentialRegistry(lease.redis, lease.commandAdmissionNamespace, replicaId)
                val cliTok = cliRegistry.issue(
                    hostKey = AgentCliHostKey(
                        agentId = AgentId(77),
                        invocationId = "inv-77",
                        environmentId = envId,
                        connectionGeneration = ConnectionGeneration(1L),
                    ),
                    ttl = 15.minutes,
                )

                assertEquals(TokenRole.FrontendClient, frontendTok.record.role)
                assertNull(frontendTok.record.boundEnvironmentId)
                assertEquals(TokenRole.EnvironmentAgent, agentTok.record.role)
                assertEquals(envId, agentTok.record.boundEnvironmentId)
                assertEquals(envId, cliTok.hostKey.environmentId)
                assertNotNull(cliRegistry.verify(cliTok.plaintextToken))

                val agentCtx = store.verifyTokenContext(agentTok.plaintextToken)
                assertNotNull(agentCtx)
                assertEquals(TokenRole.EnvironmentAgent, agentCtx.role)
                assertEquals(envId, agentCtx.boundEnvironmentId)
                assertFalse(agentCtx.revoked)

                val persisted = store.upsertEnvironment(
                    environmentId = envId,
                    displayName = "Build Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "build-01",
                )
                assertEquals("Build Box", persisted.displayName)
                assertEquals(EnvironmentCapabilities(mcpStdio = true), persisted.capabilities)
                assertFalse(store.isEnvironmentRevoked(envId))

                // Revoking environment marks cloud_environments.revoked_at AND revokes all bound tokens!
                assertTrue(store.revokeEnvironment(envId))
                assertTrue(store.isEnvironmentRevoked(envId))

                val revokedAgentCtx = store.verifyTokenContext(agentTok.plaintextToken)
                assertNotNull(revokedAgentCtx)
                assertTrue(revokedAgentCtx.revoked)
                assertNull(store.verifyDeviceToken(agentTok.plaintextToken))
                assertNull(store.verifyDeviceToken(cliTok.plaintextToken))
                assertEquals(setOf(cliTok.credentialId), cliRegistry.revokeOwnedEphemeral(replicaId))
                assertNull(cliRegistry.verify(cliTok.plaintextToken))

                // Unrelated FrontendClient token remains unaffected.
                val stillValidFe = store.verifyTokenContext(frontendTok.plaintextToken)
                assertNotNull(stillValidFe)
                assertFalse(stillValidFe.revoked)
            }

            // A cloud-only legacy schema must not be mistaken for an empty database.
            withIsolatedPostgresSchema(adminPool(), schemaPrefix = "stage404_upgrade", enableReadOnlyPool = false) { db, _ ->
                db.transaction {
                    exec(
                        """
                        CREATE TABLE cloud_device_tokens (
                            token_id TEXT PRIMARY KEY,
                            label TEXT NOT NULL,
                            token_hash TEXT NOT NULL UNIQUE,
                            created_at TIMESTAMPTZ NOT NULL,
                            expires_at TIMESTAMPTZ,
                            revoked_at TIMESTAMPTZ,
                            last_used_at TIMESTAMPTZ
                        )
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO cloud_device_tokens (token_id, label, token_hash, created_at)
                        VALUES ('tok_legacy', 'legacy-client', ?, NOW())
                        """.trimIndent(),
                        listOf(VarCharColumnType() to sha256Hex("kdx_legacy_secret")),
                    )
                }
                val error = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
                assertTrue("schema_version" in error.message.orEmpty())
                db.transaction {
                    assertEquals(true, exec("SELECT to_regclass('schema_version') IS NULL") { rs ->
                        check(rs.next())
                        rs.getBoolean(1)
                    })
                }
            }
        }
    }

    test("Role & handshake security matrix enforces /agent/v1/connect, retired /rpc/v1 426, /api/v1/auth/login, and browser cookie SQL restriction") {
        withTimeout(90.seconds) {
            withLiveServer(enableReadOnlyPool = true) { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-sec-matrix")
                val frontendTok = tokenStore.createToken(label = "sec-fe", role = TokenRole.FrontendClient)
                val agentTok = tokenStore.createToken(
                    label = "sec-agent",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envId,
                )
                val cliRegistry = handle.environmentHub.agentCliRegistry
                val cliTok = cliRegistry.issue(
                    hostKey = AgentCliHostKey(
                        agentId = AgentId(1),
                        invocationId = "inv-1",
                        environmentId = envId,
                        connectionGeneration = ConnectionGeneration(1L),
                    ),
                )

                // 1. FrontendClient / AgentCli / missing / invalid token rejected on /agent/v1/connect
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath").status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer kdx_nonexistent")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer ${cliTok.plaintextToken}")
                    }.status,
                )

                // 2. Retired /rpc/v1 rejects both GET and WS upgrade with 426 Upgrade Required;
                //    EnvironmentAgent Bearer token rejected with 403 on /api/ and /api/v1/auth/login;
                //    AgentCli rejected with 403 on /api/v1/auth/session; deleted /api/v1/environments routes return 404.
                assertRpcV1Retired426(httpClient, baseHttp, baseWs) {
                    header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                }
                assertRpcV1Retired426(httpClient, baseHttp, baseWs) {
                    header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                }
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp/api/environments") {
                        testBusinessProtocol()
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                    }.status,
                )
                withTestBearerBusiness(baseHttp, agentTok.plaintextToken) { ports ->
                    val failure = assertFailsWith<BusinessCallException> {
                        ports.global.getEnvironments()
                    }
                    assertEquals(
                        BusinessErrorCode.FORBIDDEN,
                        assertIs<BusinessCallFailure.Reported>(failure.failure).error.code,
                    )
                }
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.post("$baseHttp/api/v1/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody(buildJsonObject { put("token", agentTok.plaintextToken) }.toString())
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp/api/v1/auth/session") {
                        header(HttpHeaders.Authorization, "Bearer ${cliTok.plaintextToken}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    httpClient.get("$baseHttp/api/v1/environments") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    httpClient.post("$baseHttp/api/v1/environments/${envId.value}/revoke") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                    }.status,
                )

                // 3. Browser cookie session rejects queryAgentSql & getAgentSqlSchema with SQL_REQUIRES_OPERATOR_BEARER
                val loginResp = httpClient.post("$baseHttp/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("token", frontendTok.plaintextToken) }.toString())
                }
                assertEquals(HttpStatusCode.OK, loginResp.status)
                val cookiePair = assertNotNull(loginResp.headers.getAll(HttpHeaders.SetCookie)).single().substringBefore(';')
                val sessionResp = httpClient.get("$baseHttp/api/v1/auth/session") {
                    header(HttpHeaders.Cookie, cookiePair)
                }
                assertEquals(HttpStatusCode.OK, sessionResp.status)
                val sessionInfo = Stage404Json.parseToJsonElement(sessionResp.bodyAsText()).jsonObject
                assertTrue(sessionInfo.getValue("authenticated").jsonPrimitive.boolean)
                assertFalse("working_directory" in sessionInfo)

                withTestCookieBusiness(baseHttp, cookiePair) { ports ->
                    assertTrue(ports.global.listTaskSessions().entries.isEmpty())
                    val queryFailure = assertFailsWith<BusinessCallException> {
                        ports.global.queryAgentSql("SELECT 1")
                    }
                    assertEquals(
                        BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                        assertIs<BusinessCallFailure.Reported>(queryFailure.failure).error.code,
                    )
                    val schemaFailure = assertFailsWith<BusinessCallException> {
                        ports.global.getAgentSqlSchema()
                    }
                    assertEquals(
                        BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                        assertIs<BusinessCallFailure.Reported>(schemaFailure.failure).error.code,
                    )
                }

                // 4. FrontendClient Bearer succeeds on queryAgentSql; AgentCli Bearer is default-denied on queryAgentSql
                withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                    val sqlRes = ports.global.queryAgentSql("SELECT COUNT(*) AS cnt FROM agents")
                    assertNull(sqlRes.error, "Expected SQL query to succeed for FrontendClient Bearer token: $sqlRes")
                    assertEquals("postgresql", sqlRes.engine)
                }
                // AgentCli credential whose bound Agent/invocation is not live is rejected before role checks.
                withTestBearerBusiness(baseHttp, cliTok.plaintextToken) { ports ->
                    val failure = assertFailsWith<BusinessCallException> {
                        ports.global.queryAgentSql("SELECT COUNT(*) AS cnt FROM agents")
                    }
                    assertEquals(
                        BusinessErrorCode.UNAUTHENTICATED,
                        assertIs<BusinessCallFailure.Reported>(failure.failure).error.code,
                    )
                }

                // 5. Handshake rejections on /agent/v1/connect -> HandshakeRejected + zero registration
                val baseHello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Sec Test Host",
                    osPlatform = OsPlatform.Linux,
                    hostname = "sec-host",
                )

                suspend fun assertHandshakeRejected(
                    hello: EnvironmentControlFrame.AgentHello,
                    expectedCode: HandshakeErrorCode,
                ) {
                    val ws = httpClient.webSocketSession(
                        urlString = "$baseWs$AgentConnectWebSocketPath",
                        block = { header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}") },
                    )
                    try {
                        ws.sendControlFrame(hello)
                        val reply = assertIs<EnvironmentControlFrame.HandshakeRejected>(ws.receiveControlFrame())
                        assertEquals(expectedCode, reply.code)
                        // Socket closes cleanly after rejection
                        assertNull(withTimeoutOrNull(3_000L) { ws.incoming.receiveCatching().getOrNull() })
                    } finally {
                        runCatching { ws.close() }
                    }
                }

                assertHandshakeRejected(
                    hello = baseHello.copy(expectedBackendInstanceId = BackendInstanceId("wrong-backend-id")),
                    expectedCode = HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
                )
                assertHandshakeRejected(
                    hello = baseHello.copy(environmentId = EnvironmentId("env-other-unowned")),
                    expectedCode = HandshakeErrorCode.ENVIRONMENT_MISMATCH,
                )
                assertHandshakeRejected(
                    hello = baseHello.copy(protocolVersion = "unsupported"),
                    expectedCode = HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
                )

                // Rejected handshakes do not register anything.
                assertTrue(handle.environmentHub.refreshEnvironments().isEmpty())
                assertNull(tokenStore.getEnvironment(envId))
            }
        }
    }

    test("cloud MCP config, push, tool call, reconnect and revoke round-trip over the environment socket") {
        withTimeout(45.seconds) {
            withLiveServer { _, tokenStore, services, handle, httpClient, baseHttp, baseWs ->
                val id = EnvironmentId("mcp-workstation")
                val global = services.global
                val operator = tokenStore.createToken("MCP operator", TokenRole.FrontendClient)
                val cli = TestCloudCliCommands(httpClient, baseHttp, operator.plaintextToken)
                val initial = global.getSettings()
                val stdio = McpServerConfiguration.Stdio("never-run-in-cloud", id.value)
                val configured = initial.copy(mcpServers = mapOf(
                    "remote" to stdio, "disabled" to stdio.copy(enabled = false),
                ))
                assertFailsWith<IllegalArgumentException> { global.compareAndSetSettings(initial, configured) }
                tokenStore.upsertEnvironment(id, "MCP Workstation", OsPlatform.Linux, "mcp-host")
                val agent = tokenStore.createToken("mcp-agent", TokenRole.EnvironmentAgent, id)
                assertTrue(global.compareAndSetSettings(initial, configured))

                suspend fun awaitState(expected: McpClientState) {
                    withTimeout(5.seconds) {
                        global.getMcpServersFlow().first { states ->
                            states.any { it.serverName == "remote" && it.connection == expected }
                        }
                    }
                }
                awaitState(StdioEnvironmentOffline)
                val (socket, welcome) = connectAgentAndWelcome(
                    httpClient,
                    baseWs,
                    agent.plaintextToken,
                    EnvironmentControlFrame.AgentHello(
                        TestBusinessProtocolVersion, handle.backendInstanceId, id,
                        "MCP Workstation", OsPlatform.Linux, "mcp-host", FixtureKodexHome,
                    ),
                    consumeInitialEmptyStdioSync = false,
                )
                try {
                    val sync = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(socket.receiveNextNonHeartbeatFrame())
                    assertEquals(welcome.connectionGeneration, sync.generation)
                    assertEquals(setOf("remote"), sync.servers.keys)
                    awaitState(McpClientState.Initializing)

                    val tool = McpCatalogTool("remote", toolName = "echo", inputSchema = ObjectPropertyDefinition())
                    val state = RemoteStdioMcpState(McpClientState.Healthy, 1, listOf(tool))
                    val push = EnvironmentControlFrame.McpStdioStatePush(sync.generation, sync.revision, mapOf("remote" to state))
                    socket.sendControlFrame(push)
                    awaitState(McpClientState.Healthy)
                    assertEquals(listOf(tool), cli.mcpStatus("remote").tools)

                    val described = configured.copy(
                        mcpServers = configured.mcpServers + ("remote" to stdio.copy(description = "Updated description")),
                    )
                    assertTrue(global.compareAndSetSettings(configured, described))
                    val summary = withTimeout(10.seconds) {
                        global.getMcpServersFlow().first { rows ->
                            rows.any { it.serverName == "remote" && it.description == "Updated description" }
                        }.single { it.serverName == "remote" }
                    }
                    assertEquals("Updated description", summary.description)
                    assertEquals(McpClientState.Healthy, summary.connection)

                    coroutineScope {
                        val arguments = buildJsonObject { put("value", "remote-result") }
                        val result = CallToolResult(content = emptyList(), structuredContent = arguments)
                        val call = async { cli.callMcpTool("remote", "echo", arguments) }
                        val frame = assertIs<EnvironmentControlFrame.DispatchCall>(socket.receiveNextNonHeartbeatFrame())
                        assertEquals(EnvironmentOperation.McpCallTool("remote", "echo", arguments), frame.operation)
                        socket.sendControlFrame(EnvironmentControlFrame.CallResult(
                            frame.callId, frame.generation,
                            EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.McpCallToolOutput(result)),
                        ))
                        assertEquals(result, call.await())

                        val reconnect = async { global.reconnectMcpServer("remote") }
                        val reconnectFrame = assertIs<EnvironmentControlFrame.DispatchCall>(socket.receiveNextNonHeartbeatFrame())
                        assertEquals(EnvironmentOperation.McpReconnect("remote"), reconnectFrame.operation)
                        socket.sendControlFrame(EnvironmentControlFrame.CallResult(
                            reconnectFrame.callId, reconnectFrame.generation,
                            EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.McpReconnectOutput),
                        ))
                        reconnect.await()
                    }

                    val edited = described.copy(mcpServers = described.mcpServers + ("remote" to stdio.copy(command = "new-command")))
                    assertTrue(global.compareAndSetSettings(described, edited))
                    val next = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(socket.receiveNextNonHeartbeatFrame())
                    assertEquals(sync.revision + 1, next.revision, "Only the command change should trigger sync")
                    assertEquals("new-command", next.servers.getValue("remote").command)
                    socket.sendControlFrame(push)
                    awaitState(McpClientState.Initializing)
                    socket.sendControlFrame(push.copy(revision = next.revision))
                    awaitState(McpClientState.Healthy)

                    assertTrue(global.revokeEnvironment(id))
                    awaitState(StdioEnvironmentOffline)
                    assertEquals(listOf(tool), cli.mcpStatus("remote").tools)
                    val offline = cli.run("remote", "echo")
                    assertEquals(1, offline.exitCode, offline.body)
                    assertTrue("offline" in offline.body.lowercase(), offline.body)
                    val afterRevoke = edited.copy(mcpServers = edited.mcpServers + ("remote" to stdio.copy(description = "retained")))
                    assertTrue(global.compareAndSetSettings(edited, afterRevoke))
                    assertFailsWith<IllegalArgumentException> {
                        global.compareAndSetSettings(afterRevoke, afterRevoke.copy(mcpServers = afterRevoke.mcpServers + ("new" to stdio)))
                    }
                } finally {
                    runCatching { socket.close() }
                }
            }
        }
    }

    test("Remote dispatch enforces offline immediate failure, >32 concurrent calls, AgentCliToken injection, and HTTP terminal report") {
        withTimeout(90.seconds) {
            withLiveServer(enableReadOnlyPool = true) { _, tokenStore, services, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-happy-path")
                val otherEnvId = EnvironmentId("env-other-forbidden")
                val frontendTok = tokenStore.createToken("happy-fe", TokenRole.FrontendClient)
                val agentTok = tokenStore.createToken("happy-agent", TokenRole.EnvironmentAgent, envId)
                val otherAgentTok = tokenStore.createToken("other-agent", TokenRole.EnvironmentAgent, otherEnvId)
                val settings = cloudResponsesSettings(envId.value, "/work",
                    providerId = checkNotNull(services.providerStore.defaultLlmProviderId()))
                val liveAgentId = services.sessionRepository.create(settings.cwd, settings.runner.providerConfig)
                val liveAgentOwner = checkNotNull(services.sessionRepository.openAgent(liveAgentId))
                val gateway = RemoteEnvironmentExecutionGateway(
                    hub = handle.environmentHub,
                    environmentId = envId,
                    agentId = liveAgentId,
                    invocationId = liveAgentOwner.runtime.invocationId,
                )

                // 1. Offline dispatch fails immediately with FAILED_NOT_DISPATCHED (zero queueing!)
                val offlineResult = gateway.spawnTerminal(
                    EnvironmentOperation.SpawnTerminal(
                        terminalId = EnvironmentTerminalRef.random(),
                        command = "echo offline",
                        workingDirectory = "/work",
                        shellSpec = Stage404TestShell,
                    ),
                )
                val offlineFailure = assertIs<RemoteExecutionResult.Failure>(offlineResult)
                val offlineState = assertIs<RemoteCallState.FailedNotDispatched>(offlineFailure.state)
                assertEquals(NotDispatchedReason.EnvironmentOffline, offlineState.reason)
                assertFalse(offlineFailure.sideEffectsPossible)
                assertTrue(offlineFailure.agentFacingMessage.contains("FAILED_NOT_DISPATCHED"))

                // 2. Connect Agent without capability negotiation
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Dev Workstation",
                    osPlatform = OsPlatform.Linux,
                    hostname = "dev-box",
                )
                val (agentWs, welcome) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(handle.backendInstanceId, welcome.backendInstanceId)
                    assertEquals(envId, welcome.environmentId)
                    assertEquals(ConnectionGeneration(1L), welcome.connectionGeneration)

                    // Earlier offline call was NOT queued and does NOT arrive upon connect!
                    val unexpectedQueued = agentWs.receiveNextNonHeartbeatFrameOrNull(250L)
                    assertNull(unexpectedQueued, "Offline call must never be queued or dispatched after connect")

                    // The successfully registered daemon is the entire environment inventory.
                    withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                        val daemon = ports.global.getEnvironments().single()
                        assertEquals(envId, daemon.environmentId)
                        assertEquals(EnvironmentStatus.Online, daemon.status)
                        assertEquals(ConnectionGeneration(1L), daemon.connectionGeneration)
                        assertEquals(EnvironmentCapabilities(mcpStdio = true), daemon.capabilities)
                    }

                    // 3. Happy path SpawnTerminal + injectedEnv
                    val termRef = EnvironmentTerminalRef.random()
                    val terminalStore = checkNotNull(handle.environmentHub.terminalStore)
                    terminalStore.createPendingRunning(
                        ref = termRef,
                        environmentId = envId,
                        agentId = liveAgentId,
                        name = "echo hello",
                        command = "echo hello",
                        cwd = "/repo",
                        shell = Stage404TestShell.name,
                        notifyOnExit = false,
                    )
                    val execDeferred = async {
                        gateway.spawnTerminal(
                            operation = EnvironmentOperation.SpawnTerminal(
                                terminalId = termRef,
                                command = "echo hello",
                                workingDirectory = "/repo",
                                shellSpec = Stage404TestShell,
                            ),
                        )
                    }

                    val dispatch = assertIs<EnvironmentControlFrame.DispatchCall>(
                        agentWs.receiveNextNonHeartbeatFrame(),
                    )
                    assertEquals(ConnectionGeneration(1L), dispatch.generation)
                    assertEquals(liveAgentId, dispatch.agentId)
                    assertEquals(baseHttp, dispatch.injectedEnv["KODEX_BACKEND_URL"])
                    assertEquals(handle.backendInstanceId.value, dispatch.injectedEnv["KODEX_BACKEND_ID"])
                    assertEquals(liveAgentId.value.toString(), dispatch.injectedEnv["KODEX_AGENT_ID"])
                    val injectedToken = dispatch.injectedEnv["KODEX_BACKEND_TOKEN"]
                    assertNotNull(injectedToken, "Expected KODEX_BACKEND_TOKEN to be injected into SpawnTerminal")

                    // The injected AgentCli Bearer represents the user, including read-only SQL.
                    val liveTurns = services.sessionRepository.turnStore
                    val liveLease = TurnLeaseId("dispatch-cli-fixture")
                    liveTurns.startTurn(liveAgentId, liveLease)
                    try {
                        withTestBearerBusiness(baseHttp, injectedToken) { ports ->
                            val schedules = TestCloudCliCommands(httpClient, baseHttp, injectedToken)
                                .run("schedule", "list", "--agent", liveAgentId.value.toString()).requireSuccess()
                            assertTrue(Stage404Json.parseToJsonElement(schedules).jsonArray.isEmpty())
                            val count = ports.global.queryAgentSql("SELECT COUNT(*) FROM agents")
                            assertNull(count.error)
                            assertEquals(listOf("count"), count.columns)
                        }
                    } finally {
                        withContext(NonCancellable) { liveTurns.releaseAndWake(liveAgentId, liveLease) }
                    }

                    // Send Succeeded outcome (SpawnTerminalStarted)
                    agentWs.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = dispatch.callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.SpawnTerminalStarted),
                        ),
                    )

                    assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.SpawnTerminalStarted>>(
                        execDeferred.await(),
                    )

                    // 4. More than 32 concurrent in-flight calls are all dispatched without rejection.
                    val concurrentCount = 36
                    val concurrentCalls = List(concurrentCount) { index ->
                        async { gateway.statFile(EnvironmentOperation.StatFile("/repo/concurrent-$index")) }
                    }
                    val concurrentDispatches = List(concurrentCount) {
                        assertIs<EnvironmentControlFrame.DispatchCall>(agentWs.receiveNextNonHeartbeatFrame())
                    }
                    for (req in concurrentDispatches) {
                        val statOp = assertIs<EnvironmentOperation.StatFile>(req.operation)
                        agentWs.sendControlFrame(
                            EnvironmentControlFrame.CallResult(
                                callId = req.callId,
                                generation = req.generation,
                                outcome = EnvironmentCallOutcome.Succeeded(fixtureDirectoryStat(statOp.path)),
                            ),
                        )
                    }
                    val concurrentResults = concurrentCalls.awaitAll()
                    assertEquals(concurrentCount, concurrentResults.size)
                    for (res in concurrentResults) {
                        assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.FileStat>>(res)
                    }

                    // 5. Happy path ApplyPatch, StatFile, ScanEnvironmentContext
                    val responder = launch {
                        repeat(3) {
                            val req = assertIs<EnvironmentControlFrame.DispatchCall>(
                                agentWs.receiveNextNonHeartbeatFrame(),
                            )
                            // Non-SpawnTerminal operations must NOT inject AgentCliToken
                            assertTrue(req.injectedEnv.isEmpty())
                            val res: EnvironmentOperationResult = when (req.operation) {
                                is EnvironmentOperation.ApplyPatch -> EnvironmentOperationResult.PatchApplied(
                                    summary = "Updated 1 file",
                                    affectedFiles = listOf("README.md"),
                                )
                                is EnvironmentOperation.StatFile -> fixtureDirectoryStat("/repo")
                                is EnvironmentOperation.ScanEnvironmentContext -> EnvironmentOperationResult.EnvironmentContextScanned(
                                    canonicalWorkingDirectory = "/repo",
                                    files = listOf(
                                        DiscoveredContextFile(
                                            path = "/repo/AGENTS.md",
                                            scope = "project",
                                            kind = "agents_md",
                                            content = "# Repo Guide",
                                        ),
                                    ),
                                )
                                else -> error("Unexpected op: ${req.operation}")
                            }
                            agentWs.sendControlFrame(
                                EnvironmentControlFrame.CallResult(
                                    callId = req.callId,
                                    generation = ConnectionGeneration(1L),
                                    outcome = EnvironmentCallOutcome.Succeeded(res),
                                ),
                            )
                        }
                    }

                    val patchRes = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.PatchApplied>>(
                        gateway.applyPatch(EnvironmentOperation.ApplyPatch("/repo", "*** Begin Patch\n*** End Patch")),
                    )
                    assertEquals(listOf("README.md"), patchRes.value.affectedFiles)

                    val dirRes = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.FileStat>>(
                        gateway.statFile(EnvironmentOperation.StatFile("/repo")),
                    )
                    assertTrue(dirRes.value.exists)
                    assertEquals("/repo", dirRes.value.canonicalPath)

                    val scanRes = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.EnvironmentContextScanned>>(
                        gateway.scanEnvironmentContext(EnvironmentOperation.ScanEnvironmentContext("/repo")),
                    )
                    assertEquals(1, scanRes.value.files.size)
                    assertEquals("/repo/AGENTS.md", scanRes.value.files.single().path)
                    responder.join()

                    // 6. Ordered HTTP terminal reporting (binary octet-stream + gzip + transitional JSON dual-read)
                    val reportUrl = "$baseHttp$AgentTerminalReportPathPrefix/${termRef.value}/report"
                    val firstBytes = "hello world\n".encodeToByteArray()
                    val forbiddenResp = httpClient.post(reportUrl) {
                        header(HttpHeaders.Authorization, "Bearer ${otherAgentTok.plaintextToken}")
                        header(TerminalReportOffsetHeader, "0")
                        setBody(ByteArrayContent(firstBytes, ContentType.Application.OctetStream))
                    }
                    assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)

                    val chunkResp = httpClient.post(reportUrl) {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        header(TerminalReportOffsetHeader, "0")
                        setBody(ByteArrayContent(firstBytes, ContentType.Application.OctetStream))
                    }
                    assertEquals(HttpStatusCode.OK, chunkResp.status)
                    val chunkAck = EnvironmentControlJson.decodeFromString(
                        TerminalReportResponse.serializer(),
                        chunkResp.bodyAsText(),
                    )
                    assertEquals(12uL, chunkAck.acceptedOffset)

                    // Gzip-compressed binary chunk advances offset by uncompressed length.
                    val gzipPlain = "compressed-line\n".repeat(40).encodeToByteArray()
                    val gzipBody = compressBlock(gzipPlain, ZlibFormat.Gzip)
                    val gzipResp = httpClient.post(reportUrl) {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        header(TerminalReportOffsetHeader, "12")
                        header(HttpHeaders.ContentEncoding, "gzip")
                        setBody(ByteArrayContent(gzipBody, ContentType.Application.OctetStream))
                    }
                    assertEquals(HttpStatusCode.OK, gzipResp.status)
                    val gzipAck = EnvironmentControlJson.decodeFromString(
                        TerminalReportResponse.serializer(),
                        gzipResp.bodyAsText(),
                    )
                    val afterGzipOffset = 12uL + gzipPlain.size.toULong()
                    assertEquals(afterGzipOffset, gzipAck.acceptedOffset)

                    val conflictResp = httpClient.post(reportUrl) {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        header(TerminalReportOffsetHeader, (afterGzipOffset + 99uL).toString())
                        setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                    }
                    assertEquals(HttpStatusCode.Conflict, conflictResp.status)
                    val conflictBody = EnvironmentControlJson.decodeFromString(
                        TerminalReportConflictResponse.serializer(),
                        conflictResp.bodyAsText(),
                    )
                    assertEquals(afterGzipOffset, conflictBody.expectedOffset)

                    // Transitional legacy JSON tail/exit dual-read still works during rolling upgrade.
                    val exitResp = httpClient.post(reportUrl) {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            EnvironmentControlJson.encodeToString(
                                TerminalReportRequest.serializer(),
                                TerminalReportRequest(offset = afterGzipOffset, exitCode = 0),
                            ),
                        )
                    }
                    assertEquals(HttpStatusCode.OK, exitResp.status)
                    val details = checkNotNull(terminalStore.getDetails(termRef))
                    assertEquals(TerminalLifecycle.Exited(0), details.lifecycle)
                    assertEquals(afterGzipOffset, details.totalByteCount)
                } finally {
                    runCatching { agentWs.close() }
                }
            }
        }
    }

    test("Socket drop, AgentDraining, and heartbeat timeout mid-call terminate with FAILED_DISCONNECTED_UNKNOWN_OUTCOME and zero replay") {
        withTimeout(90.seconds) {
            withLiveServer(
                hubConfig = EnvironmentHubConfig(
                    heartbeatIntervalMillis = 120L,
                    deadTimeoutMillis = 400L,
                ),
            ) { _, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-disconnect")
                val agentTok = tokenStore.createToken("disc-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Flaky Box",
                    osPlatform = OsPlatform.Macos,
                    hostname = "flaky-mac",
                )

                // A. Abrupt socket drop mid-call -> FailedDisconnectedUnknownOutcome(SocketClosed), zero replay on reconnect
                val (ws1, welcome1) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                assertEquals(ConnectionGeneration(1L), welcome1.connectionGeneration)
                val call1 = async {
                    handle.environmentHub.dispatchCall(
                        environmentId = envId,
                        operation = EnvironmentOperation.RunOneShotCommand("sleep", listOf("60"), "/work"),
                        callId = ExecutionCallId("call-socket-drop"),
                    )
                }
                val dispatched1 = assertIs<EnvironmentControlFrame.DispatchCall>(ws1.receiveNextNonHeartbeatFrame())
                assertEquals(ExecutionCallId("call-socket-drop"), dispatched1.callId)
                ws1.close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "network drop"))

                val state1 = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call1.await())
                assertEquals(ConnectionGeneration(1L), state1.generation)
                assertEquals(DisconnectReason.SocketClosed, state1.reason)
                assertTrue(state1.sideEffectsPossible)
                val agentMessage = formatRemoteCallFailureForAgent(envId, state1)
                assertTrue(agentMessage.startsWith("FAILED_DISCONNECTED_UNKNOWN_OUTCOME:"))
                assertTrue(agentMessage.contains("side effects may have occurred", ignoreCase = true))

                // B. Reconnect (G=2): verify call-socket-drop is NOT replayed, then test AgentDraining mid-call
                val (ws2, welcome2) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(ConnectionGeneration(2L), welcome2.connectionGeneration)
                    assertNull(
                        ws2.receiveNextNonHeartbeatFrameOrNull(200L),
                        "Disconnected call must never be replayed upon reconnect",
                    )

                    val call2 = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.RunOneShotCommand("npm", listOf("run", "build"), "/work"),
                            callId = ExecutionCallId("call-draining"),
                        )
                    }
                    assertIs<EnvironmentControlFrame.DispatchCall>(ws2.receiveNextNonHeartbeatFrame())
                    ws2.sendControlFrame(
                        EnvironmentControlFrame.AgentDraining(
                            generation = ConnectionGeneration(2L),
                            reason = "SIGTERM received",
                        ),
                    )
                    val state2 = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call2.await())
                    assertEquals(ConnectionGeneration(2L), state2.generation)
                    assertEquals(DisconnectReason.AgentDraining, state2.reason)
                    assertTrue(state2.sideEffectsPossible)
                } finally {
                    runCatching { ws2.close() }
                }

                suspend fun awaitOffline() = withTimeout(5.seconds) {
                    while (handle.environmentHub.activeGeneration(envId) != null) delay(10.milliseconds)
                    assertNull(handle.environmentHub.activeGeneration(envId))
                }
                awaitOffline()

                // C. Heartbeat timeout mid-call (deadTimeoutMillis = 400ms): Agent goes completely silent!
                val (ws3, welcome3) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(ConnectionGeneration(3L), welcome3.connectionGeneration)
                    val call3 = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.RunOneShotCommand("hang-forever", emptyList(), "/work"),
                            callId = ExecutionCallId("call-hb-timeout"),
                        )
                    }
                    assertIs<EnvironmentControlFrame.DispatchCall>(ws3.receiveNextNonHeartbeatFrame())
                    // Do NOT send any Heartbeat or CallResult -> watchdog fires after deadTimeoutMillis=400ms!
                    val state3 = withTimeout(5_000L) {
                        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call3.await())
                    }
                    assertEquals(ConnectionGeneration(3L), state3.generation)
                    assertEquals(DisconnectReason.HeartbeatTimeout, state3.reason)
                    assertTrue(state3.sideEffectsPossible)
                    // Pending calls complete before the hub releases the generation in Redis.
                    awaitOffline()
                } finally {
                    runCatching { ws3.close() }
                }
            }
        }
    }

    test("Generation preemption closes G=1, terminates G=1 calls with GenerationSuperseded, and drops forged/late G=1 frames") {
        withTimeout(60.seconds) {
            withLiveServer { _, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-preempt")
                val agentTok = tokenStore.createToken("preempt-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Preempt Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "preempt-host",
                )

                val (ws1, welcome1) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                val call1Id = ExecutionCallId("call-preempted-g1")
                val call1Deferred = async {
                    handle.environmentHub.dispatchCall(
                        environmentId = envId,
                        operation = EnvironmentOperation.RunOneShotCommand("slow-cmd", emptyList(), "/work"),
                        callId = call1Id,
                    )
                }
                assertEquals(ConnectionGeneration(1L), welcome1.connectionGeneration)
                assertIs<EnvironmentControlFrame.DispatchCall>(ws1.receiveNextNonHeartbeatFrame())

                // Connect generation G=2 for the same environmentId -> preempts G=1 immediately!
                val (ws2, welcome2) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(ConnectionGeneration(2L), welcome2.connectionGeneration)

                    // 1. In-flight call on G=1 terminates immediately with GenerationSuperseded
                    val failed1 = withTimeout(3_000L) {
                        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call1Deferred.await())
                    }
                    assertEquals(ConnectionGeneration(1L), failed1.generation)
                    assertEquals(DisconnectReason.GenerationSuperseded, failed1.reason)
                    assertTrue(failed1.sideEffectsPossible)

                    // 2. Old G=1 socket is closed by backend
                    val oldSocketClosed = withTimeoutOrNull(3_000L) {
                        while (true) {
                            if (ws1.incoming.receiveCatching().isClosed) return@withTimeoutOrNull true
                        }
                        @Suppress("UNREACHABLE_CODE")
                        false
                    }
                    assertEquals(true, oldSocketClosed, "Expected G=1 socket to be closed on preemption")

                    // 3. Inject forged/late CallResult carrying generation=1 over G=2 -> silently dropped!
                    ws2.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = call1Id,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.OneShotCommandOutput(
                                    exitCode = 0,
                                    output = "forged success",
                                    timedOut = false,
                                    outputTruncated = false,
                                ),
                            ),
                        ),
                    )

                    // 4. Subsequent legitimate call on G=2 succeeds cleanly, and call1Id state stays terminal!
                    val call2Deferred = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.RunOneShotCommand("echo", listOf("g2"), "/work"),
                            callId = ExecutionCallId("call-g2-ok"),
                        )
                    }
                    val req2 = assertIs<EnvironmentControlFrame.DispatchCall>(ws2.receiveNextNonHeartbeatFrame())
                    assertEquals(ConnectionGeneration(2L), req2.generation)
                    ws2.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = req2.callId,
                            generation = ConnectionGeneration(2L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.OneShotCommandOutput(
                                    exitCode = 0,
                                    output = "g2 ok",
                                    timedOut = false,
                                    outputTruncated = false,
                                ),
                            ),
                        ),
                    )
                    val ok2 = assertIs<RemoteCallState.Succeeded>(call2Deferred.await())
                    assertEquals("g2 ok", assertIs<EnvironmentOperationResult.OneShotCommandOutput>(ok2.result).output)
                } finally {
                    runCatching { ws1.close() }
                    runCatching { ws2.close() }
                }
            }
        }
    }

    test("Cancelling backend caller coroutine propagates CancelCall(callId, G) to connected Agent") {
        withTimeout(60.seconds) {
            withLiveServer { _, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-cancel")
                val agentTok = tokenStore.createToken("cancel-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Cancel Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "cancel-host",
                )
                val (ws, _) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    val callId = ExecutionCallId("call-to-cancel")
                    val callerJob = launch {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.RunOneShotCommand("sleep", listOf("300"), "/work"),
                            callId = callId,
                        )
                    }
                    val dispatch = assertIs<EnvironmentControlFrame.DispatchCall>(ws.receiveNextNonHeartbeatFrame())
                    assertEquals(callId, dispatch.callId)

                    // Cancel backend caller coroutine -> CancelCall must be sent to Agent!
                    callerJob.cancelAndJoin()
                    val cancelFrame = assertIs<EnvironmentControlFrame.CancelCall>(ws.receiveNextNonHeartbeatFrame())
                    assertEquals(callId, cancelFrame.callId)
                    assertEquals(ConnectionGeneration(1L), cancelFrame.generation)

                    // Agent acknowledges cancellation -> connection remains healthy for subsequent calls.
                    ws.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Cancelled("terminated process group"),
                        ),
                    )
                    val followUp = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.StatFile("/work"),
                            callId = ExecutionCallId("call-after-cancel"),
                        )
                    }
                    val followUpDispatch = assertIs<EnvironmentControlFrame.DispatchCall>(ws.receiveNextNonHeartbeatFrame())
                    assertEquals(ExecutionCallId("call-after-cancel"), followUpDispatch.callId)
                    ws.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = followUpDispatch.callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(fixtureDirectoryStat("/work")),
                        ),
                    )
                    assertIs<RemoteCallState.Succeeded>(followUp.await())
                } finally {
                    runCatching { ws.close() }
                }
            }
        }
    }

    test("GlobalBusiness revocation disconnects the active daemon, fails in-flight calls, and rejects reconnect") {
        withTimeout(60.seconds) {
            withLiveServer { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-revoke-live")
                val frontendTok = tokenStore.createToken("rev-fe", TokenRole.FrontendClient)
                val agentTok = tokenStore.createToken("rev-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Revoke Box",
                    osPlatform = OsPlatform.Windows,
                    hostname = "win-box",
                )
                val (ws, _) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    val inFlight = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.RunOneShotCommand("cmd", listOf("/c", "dir"), "C:\\work"),
                            callId = ExecutionCallId("call-revoked"),
                        )
                    }
                    assertIs<EnvironmentControlFrame.DispatchCall>(ws.receiveNextNonHeartbeatFrame())

                    // Revoke environment via authenticated GlobalBusiness.revokeEnvironment
                    withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                        assertTrue(ports.global.revokeEnvironment(envId))

                        // 1. In-flight call immediately fails with EnvironmentRevoked
                        val failed = withTimeout(3_000L) {
                            assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(inFlight.await())
                        }
                        assertEquals(DisconnectReason.EnvironmentRevoked, failed.reason)
                        assertTrue(failed.sideEffectsPossible)

                        // 2. Active Agent socket is closed immediately
                        val closed = withTimeoutOrNull(3_000L) {
                            while (true) {
                                if (ws.incoming.receiveCatching().isClosed) return@withTimeoutOrNull true
                            }
                            @Suppress("UNREACHABLE_CODE")
                            false
                        }
                        assertEquals(true, closed, "Expected revoked Agent socket to close immediately")

                        // 3. GlobalBusiness.getEnvironments shows Revoked status
                        val listed = ports.global.getEnvironments()
                        assertEquals(EnvironmentStatus.Revoked, listed.single { it.environmentId == envId }.status)
                    }

                    // 4. Reconnect with the old revoked token -> 401 Unauthorized
                    assertEquals(
                        HttpStatusCode.Unauthorized,
                        httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                            header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        }.status,
                    )

                    // 5. Even if a fresh EnvironmentAgent token is minted for the revoked envId -> HandshakeRejected(ENVIRONMENT_REVOKED)
                    val freshTok = tokenStore.createToken("rev-agent-2", TokenRole.EnvironmentAgent, envId)
                    val ws2 = httpClient.webSocketSession(
                        urlString = "$baseWs$AgentConnectWebSocketPath",
                        block = { header(HttpHeaders.Authorization, "Bearer ${freshTok.plaintextToken}") },
                    )
                    try {
                        ws2.sendControlFrame(hello)
                        val rejected = assertIs<EnvironmentControlFrame.HandshakeRejected>(ws2.receiveControlFrame())
                        assertEquals(HandshakeErrorCode.ENVIRONMENT_REVOKED, rejected.code)
                    } finally {
                        runCatching { ws2.close() }
                    }
                } finally {
                    runCatching { ws.close() }
                }
            }
        }
    }

    test("Frontend HTTP/SSE disconnect does not stop Agent or in-flight calls, and single-session routing never fails over to another environment") {
        withTimeout(60.seconds) {
            withLiveServer { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envA = EnvironmentId("env-session-a")
                val envB = EnvironmentId("env-session-b")
                val frontendTok = tokenStore.createToken("fe-indep", TokenRole.FrontendClient)
                val tokA = tokenStore.createToken("agent-a", TokenRole.EnvironmentAgent, envA)
                val tokB = tokenStore.createToken("agent-b", TokenRole.EnvironmentAgent, envB)

                val helloA = EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestBusinessProtocolVersion,
                    kodexHome = FixtureKodexHome,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envA,
                    displayName = "Env A",
                    osPlatform = OsPlatform.Linux,
                    hostname = "host-a",
                )
                val helloB = helloA.copy(
                    environmentId = envB,
                    displayName = "Env B",
                    hostname = "host-b",
                )

                val (wsA, _) = connectAgentAndWelcome(httpClient, baseWs, tokA.plaintextToken, helloA)
                val (wsB, _) = connectAgentAndWelcome(httpClient, baseWs, tokB.plaintextToken, helloB)
                val cwd = "/work/a"
                val sessionReady = CompletableDeferred<Pair<AgentId, EnvironmentId>>()
                val feJob = launch {
                    try {
                        withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                            withTimeout(5.seconds) {
                                ports.global.getEnvironmentsFlow().first { environments ->
                                    environments.any { it.environmentId == envA && it.status == EnvironmentStatus.Online }
                                }
                            }
                            val sessionId = wsA.withDirectoryValidation(
                                expectedPath = cwd,
                                result = fixtureDirectoryStat(cwd),
                            ) { ports.global.spawnTestSession(cwd, environmentId = envA.value) }
                            val boundEnvironment = EnvironmentId(ports.agent.getWorkspace(sessionId).environmentId)
                            assertEquals(envA, boundEnvironment)
                            val sseJob = launch {
                                ports.agent.getLatestIndexFlow(sessionId).collect {}
                            }
                            sessionReady.complete(sessionId to boundEnvironment)
                            try {
                                awaitCancellation()
                            } finally {
                                sseJob.cancel()
                            }
                        }
                    } catch (t: Throwable) {
                        sessionReady.completeExceptionally(t)
                        if (t is CancellationException) throw t
                    }
                }
                try {
                    val (sessionId, boundEnvironment) = sessionReady.await()

                    val gatewayA = RemoteEnvironmentExecutionGateway(handle.environmentHub, boundEnvironment, sessionId)
                    val inFlightA = async {
                        gatewayA.runOneShotCommand(EnvironmentOperation.RunOneShotCommand("echo", listOf("still-alive"), cwd))
                    }
                    val reqA = assertIs<EnvironmentControlFrame.DispatchCall>(wsA.receiveNextNonHeartbeatFrame())

                    // Abruptly cancel the Frontend BusinessHttpClient + SSE stream while env-A call is in flight!
                    feJob.cancelAndJoin()
                    delay(100.milliseconds)

                    // Agent env-A MUST remain connected and complete the in-flight call!
                    assertEquals(ConnectionGeneration(1L), handle.environmentHub.activeGeneration(envA))
                    wsA.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = reqA.callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.OneShotCommandOutput(
                                    exitCode = 0,
                                    output = "still-alive\n",
                                    timedOut = false,
                                    outputTruncated = false,
                                ),
                            ),
                        ),
                    )
                    val completedA = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.OneShotCommandOutput>>(
                        inFlightA.await(),
                    )
                    assertEquals("still-alive\n", completedA.value.output)

                    // Now disconnect env-A while env-B remains ONLINE!
                    wsA.close()
                    withTimeout(3_000L) {
                        while (handle.environmentHub.activeGeneration(envA) != null) {
                            delay(20.milliseconds)
                        }
                    }
                    assertEquals(ConnectionGeneration(1L), handle.environmentHub.activeGeneration(envB))
                    assertNotEquals(envA, envB)

                    // An offline binding must fail immediately, without routing to env-B.
                    val offlineDir = assertIs<RemoteExecutionResult.Failure>(
                        gatewayA.statFile(EnvironmentOperation.StatFile("/tmp")),
                    )
                    assertEquals(
                        NotDispatchedReason.EnvironmentOffline,
                        assertIs<RemoteCallState.FailedNotDispatched>(offlineDir.state).reason,
                    )
                    assertFalse(offlineDir.sideEffectsPossible)
                    assertNull(
                        wsB.receiveNextNonHeartbeatFrameOrNull(200L),
                        "Single-session routing must NEVER fail over from offline env-A to online env-B",
                    )
                } finally {
                    withContext(NonCancellable) {
                        feJob.cancelAndJoin()
                        runCatching { wsA.close() }
                        runCatching { wsB.close() }
                    }
                }
            }
        }
    }

    test("GlobalBusiness starts with no environments, routes to registered daemons, and isolates same-cwd session groups through revocation") {
        withTimeout(90.seconds) {
            withLiveServer { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                // The former reserved ID is now just another daemon ID, not a default or a fallback.
                val envMac = EnvironmentId("local")
                val envLinux = EnvironmentId("env-linuxbox")
                val sharedPath = "/workspace/shared"
                val frontendTok = tokenStore.createToken("multi-env-fe", TokenRole.FrontendClient)
                val tokMac = tokenStore.createToken("tok-mac", TokenRole.EnvironmentAgent, envMac)
                val tokLinux = tokenStore.createToken("tok-linux", TokenRole.EnvironmentAgent, envLinux)

                var wsMac: DefaultClientWebSocketSession? = null
                var wsLinux: DefaultClientWebSocketSession? = null
                try {
                    withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                        val global = ports.global

                    assertTrue(global.getEnvironments().isEmpty())
                    assertTrue(withTimeout(5.seconds) { global.getEnvironmentsFlow().first() }.isEmpty())
                    val directoryQuery = DirectoryQuery(path = sharedPath, launchBaseDirectory = "")
                    suspend fun assertDirectoryFailure(environmentId: String?, expected: DirectoryQueryFailure) {
                        val selected = directoryQuery.copy(environmentId = environmentId)
                        assertEquals(
                            DirectoryValidationResult.Failure(expected),
                            global.validateDirectory(selected),
                        )
                        assertEquals(
                            DirectoryListResult.Failure(expected),
                            global.listDirectories(selected),
                        )
                    }

                    assertDirectoryFailure(null, DirectoryQueryFailure.EnvironmentRequired)
                    assertDirectoryFailure(envMac.value, DirectoryQueryFailure.UnknownEnvironment)
                    assertEquals(
                        SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired),
                        global.spawnSession(SessionSpawnRequest()),
                    )
                    assertEquals(
                        SessionSpawnResult.Rejected(SessionSpawnRejection.UnknownEnvironment),
                        global.spawnSession(
                            SessionSpawnRequest(AgentCwd(envMac.value, sharedPath)),
                        ),
                    )
                    assertFalse(global.revokeEnvironment(EnvironmentId("never-registered-no-token")))
                    assertTrue(global.listSessionGroupHeads().isEmpty())

                    val (connectedMac, _) = connectAgentAndWelcome(
                        httpClient,
                        baseWs,
                        tokMac.plaintextToken,
                        EnvironmentControlFrame.AgentHello(
                            protocolVersion = TestBusinessProtocolVersion,
                            kodexHome = FixtureKodexHome,
                            expectedBackendInstanceId = handle.backendInstanceId,
                            environmentId = envMac,
                            displayName = "MacBook Pro",
                            osPlatform = OsPlatform.Macos,
                            hostname = "dev.mac",
                        ),
                    )
                    wsMac = connectedMac
                    val (connectedLinux, _) = connectAgentAndWelcome(
                        httpClient,
                        baseWs,
                        tokLinux.plaintextToken,
                        EnvironmentControlFrame.AgentHello(
                            protocolVersion = TestBusinessProtocolVersion,
                            kodexHome = FixtureKodexHome,
                            expectedBackendInstanceId = handle.backendInstanceId,
                            environmentId = envLinux,
                            displayName = "Linux Box",
                            osPlatform = OsPlatform.Linux,
                            hostname = "dev.linux",
                        ),
                    )
                    wsLinux = connectedLinux

                    withTimeout(10.seconds) {
                        global.getEnvironmentsFlow().first { environments ->
                            environments.associate { it.environmentId to it.status } == mapOf(
                                envMac to EnvironmentStatus.Online,
                                envLinux to EnvironmentStatus.Online,
                            )
                        }
                    }

                    // Create sessions at the same daemon path. Each validation must reach the selected socket.
                    val validDirectory = fixtureDirectoryStat(sharedPath)
                    val macRoot = connectedMac.withDirectoryValidation(sharedPath, validDirectory) {
                        global.spawnTestSession(sharedPath, environmentId = envMac.value)
                    }
                    val linuxRoot = connectedLinux.withDirectoryValidation(sharedPath, validDirectory) {
                        global.spawnTestSession(sharedPath, environmentId = envLinux.value)
                    }

                    assertEquals(envMac.value, ports.agent.getWorkspace(macRoot).environmentId)
                    assertEquals(envLinux.value, ports.agent.getWorkspace(linuxRoot).environmentId)

                    val missingPath = "$sharedPath/missing"
                    connectedMac.withDirectoryValidation(
                        expectedPath = missingPath,
                        result = fixtureMissingStat(missingPath, sharedPath),
                    ) {
                        assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidDirectory),
                            global.spawnSession(SessionSpawnRequest(AgentCwd(envMac.value, missingPath))))
                    }

                    // The (environmentId, cwd) key keeps the groups and their pages distinct.
                    val allGroups = global.listSessionGroupHeads().filter { it.cwd == sharedPath }
                    assertEquals(2, allGroups.size)
                    assertEquals(
                        setOf(envMac.value, envLinux.value),
                        allGroups.map { it.environmentId }.toSet(),
                    )

                    val macPage = global.listUnifiedSessionsInGroup(
                        UnifiedSessionGroupQuery(envMac.value, sharedPath, includeArchived = true, limit = 10),
                    )
                    val linuxPage = global.listUnifiedSessionsInGroup(
                        UnifiedSessionGroupQuery(envLinux.value, sharedPath, includeArchived = true, limit = 10),
                    )
                    assertEquals(envMac.value, macPage.environmentId)
                    assertEquals(listOf(macRoot), macPage.entries.map { it.rootAgentId })
                    assertEquals(envLinux.value, linuxPage.environmentId)
                    assertEquals(listOf(linuxRoot), linuxPage.entries.map { it.rootAgentId })

                    // Revoking this daemon must not affect the other daemon or rebind its sessions.
                    assertTrue(global.revokeEnvironment(envMac))
                    val postRevoke = withTimeout(10.seconds) {
                        global.getEnvironmentsFlow().first { list ->
                            list.any { it.environmentId == envMac && it.status == EnvironmentStatus.Revoked }
                        }
                    }
                    assertEquals(EnvironmentStatus.Online, postRevoke.single { it.environmentId == envLinux }.status)
                    assertDirectoryFailure(envMac.value, DirectoryQueryFailure.EnvironmentRevoked)
                    assertEquals(envMac.value, ports.agent.getWorkspace(macRoot).environmentId)
                    assertNull(connectedLinux.receiveNextNonHeartbeatFrameOrNull())

                    connectedLinux.close()
                    withTimeout(10.seconds) {
                        global.getEnvironmentsFlow().first { environments ->
                            environments.any { it.environmentId == envLinux && it.status == EnvironmentStatus.Offline }
                        }
                    }
                    assertDirectoryFailure(envLinux.value, DirectoryQueryFailure.EnvironmentOffline)
                    assertEquals(envLinux.value, ports.agent.getWorkspace(linuxRoot).environmentId)
                    }
                } finally {
                    withContext(NonCancellable) {
                        runCatching { wsMac?.close() }
                        runCatching { wsLinux?.close() }
                    }
                }
            }
        }
    }

    test("Ephemeral AgentCli tokens are excluded from listTokens, survive WS disconnect, and revoke on spawn failure or HTTP terminal exit") {
        withTimeout(90.seconds) {
            withLiveServer { database, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-ephemeral-cleanup")
                val agentTok = tokenStore.createToken(
                    label = "agent-daemon",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envId,
                )
                val feTok = tokenStore.createToken(label = "user-laptop", role = TokenRole.FrontendClient)

                var daemonWs: DefaultClientWebSocketSession? = null
                var responderJob: kotlinx.coroutines.Job? = null
                val observedFailedToken = CompletableDeferred<String>()
                val observedBgInjectedToken = CompletableDeferred<String>()
                val releaseFailedExec = CompletableDeferred<Unit>()

                try {
                    daemonWs = httpClient.webSocketSession("$baseWs$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                    }
                    daemonWs.sendControlFrame(
                        EnvironmentControlFrame.AgentHello(
                            protocolVersion = TestBusinessProtocolVersion,
                            kodexHome = FixtureKodexHome,
                            expectedBackendInstanceId = handle.backendInstanceId,
                            environmentId = envId,
                            displayName = "Cleanup Worker",
                            osPlatform = OsPlatform.Linux,
                            hostname = "worker-cleanup",
                        ),
                    )
                    assertIs<EnvironmentControlFrame.BackendWelcome>(daemonWs.receiveControlFrame())

                    responderJob = launch {
                        for (frame in daemonWs.incoming) {
                            if (frame !is Frame.Text) continue
                            val decoded = EnvironmentControlJson.decodeFromString(
                                EnvironmentControlFrame.serializer(),
                                frame.readText(),
                            )
                            if (decoded is EnvironmentControlFrame.DispatchCall) {
                                val op = decoded.operation as EnvironmentOperation.SpawnTerminal
                                if (op.command == "bg-daemon") {
                                    observedBgInjectedToken.complete(decoded.injectedEnv.getValue("KODEX_BACKEND_TOKEN"))
                                    daemonWs.sendControlFrame(
                                        EnvironmentControlFrame.CallResult(
                                            callId = decoded.callId,
                                            generation = decoded.generation,
                                            outcome = EnvironmentCallOutcome.Succeeded(
                                                EnvironmentOperationResult.SpawnTerminalStarted,
                                            ),
                                        ),
                                    )
                                } else {
                                    observedFailedToken.complete(decoded.injectedEnv.getValue("KODEX_BACKEND_TOKEN"))
                                    releaseFailedExec.await()
                                    daemonWs.sendControlFrame(
                                        EnvironmentControlFrame.CallResult(
                                            callId = decoded.callId,
                                            generation = decoded.generation,
                                            outcome = EnvironmentCallOutcome.ToolError(
                                                message = "ENOENT",
                                                code = "SPAWN_FAILED",
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    val failedRef = EnvironmentTerminalRef.random()
                    val dispatchDeferred = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.SpawnTerminal(
                                terminalId = failedRef,
                                command = "echo fail",
                                workingDirectory = "/tmp",
                                shellSpec = Stage404TestShell,
                            ),
                            agentId = AgentId(42),
                        )
                    }

                    val cliRegistry = handle.environmentHub.agentCliRegistry
                    val cliPlaintext = withTimeout(10.seconds) { observedFailedToken.await() }
                    // Active terminal credentials are stored in Redis and never create PG rows.
                    val activeCli = cliRegistry.verify(cliPlaintext)
                    assertNotNull(activeCli)
                    assertEquals(AgentId(42), activeCli.hostKey.agentId)
                    assertEquals(failedRef, activeCli.hostKey.terminalId)
                    assertNull(activeCli.hostKey.connectionGeneration)
                    assertNull(tokenStore.verifyTokenContext(cliPlaintext))
                    assertTrue(tokenStore.listTokens().none { it.role == TokenRole.AgentCli })
                    assertTrue(tokenStore.listTokens().any { it.tokenId == feTok.record.tokenId })

                    // Failed SpawnTerminal revokes the AgentCli credential immediately.
                    releaseFailedExec.complete(Unit)
                    assertIs<RemoteCallState.FailedToolError>(withTimeout(10.seconds) { dispatchDeferred.await() })
                    assertNull(cliRegistry.verify(cliPlaintext))

                    // Started terminal retains its terminal-bound AgentCli credential across WS disconnect until HTTP exit!
                    val bgRef = EnvironmentTerminalRef.random()
                    val terminalStore = checkNotNull(handle.environmentHub.terminalStore)
                    terminalStore.createPendingRunning(
                        ref = bgRef,
                        environmentId = envId,
                        agentId = AgentId(42),
                        name = "bg-daemon",
                        command = "bg-daemon",
                        cwd = "/tmp",
                        shell = Stage404TestShell.name,
                        notifyOnExit = false,
                    )
                    val bgState = handle.environmentHub.dispatchCall(
                        environmentId = envId,
                        operation = EnvironmentOperation.SpawnTerminal(
                            terminalId = bgRef,
                            command = "bg-daemon",
                            workingDirectory = "/tmp",
                            shellSpec = Stage404TestShell,
                        ),
                        agentId = AgentId(42),
                    )
                    assertIs<RemoteCallState.Succeeded>(bgState)
                    val bgPlaintext = withTimeout(10.seconds) { observedBgInjectedToken.await() }
                    assertNotNull(cliRegistry.verify(bgPlaintext))

                    // Short WS disconnect must NOT revoke a terminal-scoped AgentCli credential.
                    daemonWs.close()
                    withTimeout(5.seconds) {
                        while (handle.environmentHub.activeGeneration(envId) != null) {
                            delay(15.milliseconds)
                        }
                    }
                    assertNotNull(cliRegistry.verify(bgPlaintext))

                    // HTTP binary exit report terminates the terminal and immediately revokes its AgentCli credential.
                    val exitResp = httpClient.post("$baseHttp$AgentTerminalReportPathPrefix/${bgRef.value}/report") {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        header(TerminalReportOffsetHeader, "0")
                        header(TerminalReportExitCodeHeader, "0")
                        setBody(ByteArrayContent(ByteArray(0), ContentType.Application.OctetStream))
                    }
                    assertEquals(HttpStatusCode.OK, exitResp.status)
                    withTimeout(5.seconds) {
                        while (cliRegistry.verify(bgPlaintext) != null) {
                            delay(15.milliseconds)
                        }
                    }
                    assertNull(cliRegistry.verify(bgPlaintext))

                    // Verify token last_used_at & browser session last_seen_at write throttling + expired session pruning!
                    var currentInstant = kotlin.time.Instant.parse("2026-12-01T12:00:00Z")
                    val testClock = object : kotlin.time.Clock {
                        override fun now(): kotlin.time.Instant = currentInstant
                    }
                    val clockedStore = PostgresDeviceTokenStore(database, clock = testClock)
                    val throttledTok = clockedStore.createToken(label = "throttled-fe", role = TokenRole.FrontendClient)

                    // First verification writes last_used_at = 12:00:00Z
                    assertNotNull(clockedStore.verifyTokenContext(throttledTok.plaintextToken))
                    val firstDbLastUsed = clockedStore.listTokens().first { it.tokenId == throttledTok.record.tokenId }.lastUsedAt
                    assertEquals(currentInstant, firstDbLastUsed)

                    // 10s later (< 60s throttle window): verify succeeds as pure SELECT without updating DB last_used_at!
                    currentInstant += 10.seconds
                    assertNotNull(clockedStore.verifyTokenContext(throttledTok.plaintextToken))
                    val secondDbLastUsed = clockedStore.listTokens().first { it.tokenId == throttledTok.record.tokenId }.lastUsedAt
                    assertEquals(firstDbLastUsed, secondDbLastUsed)

                    // 65s after first write (>= 60s throttle window): DB last_used_at updates!
                    currentInstant += 55.seconds
                    assertNotNull(clockedStore.verifyTokenContext(throttledTok.plaintextToken))
                    val thirdDbLastUsed = clockedStore.listTokens().first { it.tokenId == throttledTok.record.tokenId }.lastUsedAt
                    assertEquals(currentInstant, thirdDbLastUsed)

                    // Create short-lived browser session, let it expire, and verify opportunistic pruning deletes it!
                    val shortSession = clockedStore.createBrowserSession(throttledTok.record.tokenId, ttlSeconds = 5L)
                    assertNotNull(clockedStore.verifyBrowserSession(shortSession))
                    currentInstant += 10.seconds
                    assertNull(clockedStore.verifyBrowserSession(shortSession))
                    val prunedCount = clockedStore.pruneExpiredBrowserSessions(currentInstant)
                    assertTrue(prunedCount >= 1)
                } finally {
                    withContext(NonCancellable) {
                        releaseFailedExec.complete(Unit)
                        responderJob?.cancelAndJoin()
                        runCatching { daemonWs?.close() }
                    }
                }
            }
        }
    }

    for (notifyOnExit in listOf(false, true)) {
        test("real built-in terminal self-switch separates accepted from applied and keeps same-env terminal running (notify_on_exit=$notifyOnExit)") {
            val workRoot = Files.createTempDirectory("kodex-r11-self-switch-").toFile().canonicalFile
            val workDir = File(workRoot, "work").apply { check(mkdir()) }
            val userDir = File(workRoot, "user").apply { check(mkdir()) }
            val envTmp = File(workDir, "cli_env.tmp")
            val envFile = File(workDir, "cli_env")
            val releaseFile = File(workDir, "release_script")
            val afterFile = File(workDir, "after_file")
            val script = "printf 'URL=%s\\nAGENT=%s\\nINVOCATION=%s\\nTOKEN=%s\\n' " +
                "\"\$KODEX_BACKEND_URL\" \"\$KODEX_AGENT_ID\" \"\$KODEX_INVOCATION_ID\" \"\$KODEX_BACKEND_TOKEN\" " +
                "> '${envTmp.path}' && mv '${envTmp.path}' '${envFile.path}' && " +
                "printf 'BEFORE_SWITCH\\n' && " +
                "while [ ! -f '${releaseFile.path}' ]; do sleep 0.02; done && " +
                "printf 'AFTER_SWITCH_DONE\\n' > '${afterFile.path}' && " +
                "printf 'AFTER_SWITCH_DONE\\n'"
            val callCounter = AtomicInteger()
            val llmRequests = Channel<ResponsesApiRequest>(Channel.UNLIMITED)
            try {
                withTimeout(75.seconds) {
                    withLiveServer(
                        enableTurnWakeups = true,
                        createClient = {
                            mockCloudTurnClient(dispatchModels) {
                                createResponse { request ->
                                    llmRequests.send(request)
                                    when (val index = callCounter.incrementAndGet()) {
                                        1 -> {
                                            val arguments = buildJsonObject {
                                                put("cmd", script)
                                                put("name", "self-switch-$notifyOnExit")
                                                put("timeout", 60)
                                                put("notify_on_exit", notifyOnExit)
                                            }.toString()
                                            flowOf(
                                                ResponsesStreamEvent.OutputItemDone(
                                                    0,
                                                    ResponseItem.FunctionCall(
                                                        id = ResponseItemId("fc-self-switch-$notifyOnExit"),
                                                        callId = "call-self-switch-$notifyOnExit",
                                                        name = "spawn_terminal",
                                                        arguments = arguments,
                                                    ),
                                                ),
                                                ResponsesStreamEvent.Completed(
                                                    Response(id = "resp-1-$notifyOnExit", endTurn = false),
                                                ),
                                            )
                                        }
                                        else -> {
                                            val msg = ResponseItem.Message(
                                                id = ResponseItemId("msg-$index-$notifyOnExit"),
                                                role = MessageRole.Assistant,
                                                content = listOf(ContentItem.OutputText("response-$index")),
                                            )
                                            flowOf(
                                                ResponsesStreamEvent.OutputItemAdded(0, msg.copy(content = emptyList())),
                                                ResponsesStreamEvent.OutputItemDone(0, msg),
                                                ResponsesStreamEvent.Completed(
                                                    Response(id = "resp-$index-$notifyOnExit", endTurn = true),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    ) { database, tokens, services, handle, http, baseHttp, _ ->
                        val envId = EnvironmentId("env-r11-$notifyOnExit")
                        val feToken = tokens.createToken("r11-fe-$notifyOnExit", TokenRole.FrontendClient)
                        val daemonToken = tokens.createToken("r11-daemon-$notifyOnExit", TokenRole.EnvironmentAgent, envId)
                        withTrackOneCloudTestDaemon(
                            backendUrl = baseHttp,
                            handle = handle,
                            daemonId = envId,
                            token = daemonToken.plaintextToken,
                            httpClient = http,
                            executorFactory = {
                                PipeShellFixtureExecutor(
                                    DefaultClientAgentExecutor(
                                        userContextRoots = listOf(Path(userDir.canonicalPath)),
                                        userHomeOverride = Path(userDir.canonicalPath),
                                        defaultWorkingDirectory = Path(workDir.canonicalPath),
                                    ),
                                )
                            },
                        ) {
                            try {
                                withTestBearerBusiness(baseHttp, feToken.plaintextToken) { ports ->
                                    val agentId = ports.global.spawnTestSession(
                                        workDir.canonicalPath, envId.value,
                                        AgentProviderSelection.Responses(model = OpenAiModelId("test-model")),
                                    )
                                    val storage = PostgresAgentStorage(database, agentId)
                                    ports.turns.submit(
                                        agentId,
                                        TurnControlRequests.Submit(
                                            UUID.randomUUID().toString(),
                                            listOf(ContentItem.InputText("Run long terminal and self-switch")),
                                        ),
                                    )
                                    val firstReq = withTimeout(15.seconds) { llmRequests.receive() }
                                    assertEquals(OpenAiModelId("test-model"), firstReq.model)

                                    withTimeout(15.seconds) {
                                        while (!envFile.isFile) delay(20.milliseconds)
                                    }
                                    ports.turns.observeTurnState(agentId).first { it == TurnState.NotActive }

                                    val parkedHead = storage.currentHead()
                                    val parkedPending = assertIs<PendingSpawnTerminalAwait>(
                                        storage.getUnstableAtOrNull(parkedHead.headIndex).orEmpty().single(),
                                    )
                                    val termRef = parkedPending.terminalId
                                    val terminalStore = checkNotNull(handle.environmentHub.terminalStore)
                                    ports.global.followEnvironmentTerminalOutput(termRef, 0uL).first {
                                        "BEFORE_SWITCH" in it.slice.renderedBytes().decodeToString()
                                    }

                                    val parkedAwaitId = assertNotNull(parkedPending.awaitId)
                                    fun hasTimeout(): Boolean = database.jdbcDataSource.connection.use { c ->
                                        c.prepareStatement(
                                            "select 1 from scheduled_jobs where kind = 'await.expire' and job_key = ?",
                                        ).use { statement ->
                                            statement.setString(1, parkedAwaitId.value.toString())
                                            statement.executeQuery().use { it.next() }
                                        }
                                    }
                                    assertTrue(hasTimeout())

                                    val injected = envFile.readText().lineSequence()
                                        .mapNotNull { line ->
                                            val idx = line.indexOf('=')
                                            if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1).trim()
                                        }
                                        .toMap()
                                    assertEquals(baseHttp, injected["URL"])
                                    assertEquals(agentId.value.toString(), injected["AGENT"])
                                    val injectedInvocationId = assertNotNull(injected["INVOCATION"])
                                    val injectedToken = assertNotNull(injected["TOKEN"])
                                    val source = SessionSpawnSource(agentId, injectedInvocationId)
                                    val cli = TestCloudCliCommands(http, baseHttp, injectedToken)

                                    // Accepted returns immediately without waiting for the long script or 60s timeout.
                                    val setReply = cli.run("agent", "config", "set", "--model", "switched-model", source = source)
                                    assertEquals(HttpStatusCode.Accepted, setReply.status, setReply.body)
                                    assertEquals(0, setReply.exitCode, setReply.body)
                                    val setEnvelope = Stage404Json.parseToJsonElement(setReply.body).jsonObject
                                    assertTrue(setEnvelope.getValue("ok").jsonPrimitive.boolean, setReply.body)
                                    assertTrue(
                                        setEnvelope.getValue("result").jsonObject.getValue("accepted").jsonPrimitive.boolean,
                                        setReply.body,
                                    )

                                    // An immediate follow-up `config get` succeeds without waiting and may read old or new model.
                                    val immediateGet = cli.run("agent", "config", "get", source = source)
                                    val immediateModel = Stage404Json.parseToJsonElement(immediateGet.requireSuccess())
                                        .jsonObject.getValue("responses").jsonObject.getValue("model").jsonPrimitive.content
                                    assertTrue(
                                        immediateModel == "test-model" || immediateModel == "switched-model",
                                        "Unexpected immediate config get model: $immediateModel",
                                    )

                                    // Switch applies and resumes on the new model while the same-env terminal stays Running.
                                    val resumedReq = withTimeout(15.seconds) { llmRequests.receive() }
                                    assertEquals(OpenAiModelId("switched-model"), resumedReq.model)
                                    ports.turns.observeTurnState(agentId).first { it == TurnState.NotActive }

                                    assertFalse(releaseFile.exists(), "Switch must not wait for the long script to exit")
                                    assertEquals(TerminalLifecycle.Running, terminalStore.get(termRef)?.lifecycle)
                                    assertFalse(hasTimeout(), "Switch must disarm await-timeout atomically")

                                    val switchedIndex = parkedHead.headIndex + 1
                                    val switchedGroup = storage.getFirstCommitsIn(
                                        switchedIndex..switchedIndex, AgentCommitType.All,
                                    ).map { it.commit }
                                    assertTrue(switchedGroup.filterIsInstance<UnstableSnapshot>().single().events.isEmpty())
                                    val settledTerminal = switchedGroup.filterIsInstance<StableSpawnTerminal>().single()
                                    assertEquals(parkedPending.callId, settledTerminal.callId)
                                    val output = assertIs<StableSpawnTerminalResult.Output>(settledTerminal.result).value
                                    assertEquals(termRef, output.terminalId)
                                    assertEquals(TerminalExecutionStatus.Running, output.status)
                                    assertFalse(output.timedOut)
                                    assertContains(output.output, "BEFORE_SWITCH")
                                    assertFalse("AFTER_SWITCH_DONE" in output.output)
                                    val switchedSettings = switchedGroup.filterIsInstance<KodexAgentSettings>().single()
                                    assertEquals(
                                        OpenAiModelId("switched-model"),
                                        assertIs<AgentRunnerSettings.Responses>(switchedSettings.runner).providerConfig.model,
                                    )
                                    assertEquals(
                                        OpenAiModelId("switched-model"),
                                        assertIs<AgentRunnerSettings.Responses>(
                                            storage.getSettingsAt(storage.latestIndex()).runner,
                                        ).providerConfig.model,
                                    )

                                    // The still-running same-env terminal credential remains valid and now observes the applied model.
                                    val appliedGet = cli.run("agent", "config", "get", source = source)
                                    val appliedModel = Stage404Json.parseToJsonElement(appliedGet.requireSuccess())
                                        .jsonObject.getValue("responses").jsonObject.getValue("model").jsonPrimitive.content
                                    assertEquals("switched-model", appliedModel)

                                    if (!notifyOnExit) {
                                        val target = ports.global.spawnTestSession(workDir.canonicalPath, envId.value)
                                        val targetId = target.value.toString()
                                        val targetStorage = PostgresAgentStorage(database, target)
                                        val sourceHead = storage.currentHead()
                                        val operator = TestCloudCliCommands(http, baseHttp, feToken.plaintextToken)
                                        val invalid = arrayOf("agent", "config", "set", "--agent", targetId, "--acp-config", "mode=fast")
                                        val rejected = cli.run(*invalid, source = source)
                                        assertEquals(1, rejected.exitCode, rejected.body)
                                        assertContains(rejected.body, "AcpEnvironmentMismatch")
                                        assertEquals(operator.run(*invalid), rejected)

                                        val accepted = cli.run("agent", "config", "set", "--agent", targetId, "--model", "peer-model", source = source)
                                        assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.body)
                                        assertEquals(0, accepted.exitCode, accepted.body)
                                        val result = Stage404Json.parseToJsonElement(accepted.body).jsonObject.getValue("result").jsonObject
                                        assertEquals(targetId, result.getValue("agent_id").jsonPrimitive.content)
                                        assertTrue(result.getValue("accepted").jsonPrimitive.boolean)
                                        assertTrue(result.getValue("command_id").jsonPrimitive.content.isNotBlank())
                                        withTimeout(15.seconds) {
                                            while (true) {
                                                val runner = targetStorage.getSettingsAt(targetStorage.latestIndex()).runner
                                                if (assertIs<AgentRunnerSettings.Responses>(runner).providerConfig.model == OpenAiModelId("peer-model")) break
                                                delay(20.milliseconds)
                                            }
                                        }
                                        val get = arrayOf("agent", "config", "get", "--agent", targetId)
                                        val current = cli.run(*get, source = source).requireSuccess()
                                        assertEquals(operator.run(*get).requireSuccess(), current)
                                        assertContains(current, "peer-model")

                                        val note = cli.run("agent", "commit", "--agent", targetId, "-m", "peer progress", source = source)
                                        val index = Stage404Json.parseToJsonElement(note.requireSuccess()).jsonObject
                                            .getValue("result").jsonObject.getValue("commit_index").jsonPrimitive.content.toInt()
                                        val commit = targetStorage.getFirstCommitsIn(index..index, AgentCommitType.All).single().commit
                                        assertEquals(StableMessageCommit("peer progress"), commit)
                                        assertEquals(sourceHead, storage.currentHead())
                                    }

                                    // Release the long follow-up command in the SAME terminal process and observe real exit semantics.
                                    releaseFile.writeText("go")
                                    val exitedSummary = withTimeout(15.seconds) {
                                        terminalStore.observe(termRef).first { it?.lifecycle is TerminalLifecycle.Exited }
                                    }
                                    assertEquals(TerminalLifecycle.Exited(0), exitedSummary?.lifecycle)
                                    assertTrue(afterFile.isFile)
                                    assertContains(afterFile.readText(), "AFTER_SWITCH_DONE")

                                    if (notifyOnExit) {
                                        val exitReq = withTimeout(15.seconds) { llmRequests.receive() }
                                        assertEquals(OpenAiModelId("switched-model"), exitReq.model)
                                        ports.turns.observeTurnState(agentId).first { it == TurnState.NotActive }
                                        val exitEvents = storage.getFirstCommitsIn(
                                            0..storage.latestIndex(), AgentCommitType.All,
                                        ).mapNotNull { it.commit as? StableTerminalExitedEvent }
                                        val exitEvent = exitEvents.single()
                                        assertEquals(termRef, exitEvent.terminalId)
                                        assertEquals(0, exitEvent.exitCode)
                                        assertEquals(3, callCounter.get())
                                    } else {
                                        delay(400.milliseconds)
                                        ports.turns.observeTurnState(agentId).first { it == TurnState.NotActive }
                                        assertTrue(
                                            llmRequests.tryReceive().isFailure,
                                            "notify_on_exit=false must not wake the new model on later exit",
                                        )
                                        val exitEvents = storage.getFirstCommitsIn(
                                            0..storage.latestIndex(), AgentCommitType.All,
                                        ).mapNotNull { it.commit as? StableTerminalExitedEvent }
                                        assertTrue(exitEvents.isEmpty(), "notify_on_exit=false must not commit terminal exit event")
                                        assertTrue(services.sessionRepository.turnStore.listControlsWithVersion(agentId).commands.isEmpty())
                                        assertEquals(2, callCounter.get())
                                    }

                                    val allCommits = storage.getFirstCommitsIn(
                                        0..storage.latestIndex(), AgentCommitType.All,
                                    ).map { it.commit }
                                    assertTrue(allCommits.none { it is StableTurnAborted })
                                }
                            } finally {
                                releaseFile.writeText("cleanup")
                            }
                        }
                    }
                }
            } finally {
                llmRequests.close()
                workRoot.deleteRecursively()
            }
        }
    }
}
